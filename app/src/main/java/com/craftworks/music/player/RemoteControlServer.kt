package com.craftworks.music.player

/*
 * Servidor de control remoto LAN para kiku (Apache-2.0) con emparejamiento.
 *
 * Protocolo v1.1 (compatible con v1):
 *   <- {"type":"hello","status":"ok","data":"{\"name\":\"kiku M21\",\"pairing\":true,\"paired\":0,\"supportsPlaylists\":true}"}
 *   -> {"type":"pair","data":"{\"pin\":\"123456\",\"name\":\"PC-Alex\"}"}
 *   <- {"type":"pair","status":"ok","data":"{\"token\":\"...\",\"name\":\"kiku M21\"}"}
 *   -> {"type":"auth","data":"{\"token\":\"...\"}"}
 *   -> {"type":"command","token":"...","reqId":"...","data":"{\"command\":\"next\",\"data\":\"\"}"}
 *   -> {"type":"unpair","token":"..."}
 *
 * Descubrimiento: mDNS `_kiku._tcp` (+ legacy `_chora-remote._tcp`) + broadcast UDP :30002.
 */

import android.content.Context
import android.media.AudioManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.craftworks.music.data.model.AlbumListSort
import com.craftworks.music.data.model.MediaQuery
import com.craftworks.music.data.model.PlaylistListSort
import com.craftworks.music.data.model.ProviderFeature
import com.craftworks.music.data.model.SongListSort
import com.craftworks.music.data.model.SortOrder
import com.craftworks.music.data.repository.AlbumRepository
import com.craftworks.music.data.repository.PlaylistRepository
import com.craftworks.music.data.repository.SongRepository
import com.craftworks.music.managers.MediaProviderManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONArray
import org.json.JSONObject

class RemoteControlServer(
    private val context: Context,
    port: Int = PORT,
    private val player: Player,
    private val playlistRepository: PlaylistRepository,
    private val albumRepository: AlbumRepository,
    private val songRepository: SongRepository,
    private val pairing: PairingStore,
) : WebSocketServer(InetSocketAddress(port)) {

    var onPinAvailable: ((String) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val authorized: MutableSet<WebSocket> =
        Collections.newSetFromMap(ConcurrentHashMap<WebSocket, Boolean>())

    private var nsdManager: NsdManager? = null
    private val nsdRegistrations: MutableList<NsdManager.RegistrationListener> =
        Collections.synchronizedList(mutableListOf())
    private var multicastLock: WifiManager.MulticastLock? = null
    private var udpSocket: DatagramSocket? = null

    private val deviceName: String = "kiku " + (Build.MODEL ?: "DAP")
    private val listenPort: Int = port

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = safeBroadcast()
        override fun onIsPlayingChanged(isPlaying: Boolean) = safeBroadcast()
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = safeBroadcast()
        override fun onRepeatModeChanged(repeatMode: Int) = safeBroadcast()
        override fun onTimelineChanged(timeline: Timeline, reason: Int) = safeBroadcast()
    }

    init {
        // Sin esto, reiniciar la app deja el puerto en TIME_WAIT y el bind falla.
        setReuseAddr(true)
        player.addListener(playerListener)
    }

    // ---------- ciclo de vida ----------

    override fun onStart() {
        activeInstance = this
        connectionLostTimeout = 0
        acquireMulticastLock()
        registerNsd()
        startUdpResponder()
        onPinAvailable?.invoke(pairing.currentPin())
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        conn.send(
            JSONObject().put("type", "hello").put("status", "ok")
                .put(
                    "data",
                    JSONObject()
                        .put("name", deviceName)
                        .put("pairing", true)
                        .put("paired", pairing.deviceCount())
                        .put("protocol", "1.1")
                        .put("supportsPlaylists", supportsPlaylists())
                        .toString()
                ).toString()
        )
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        authorized.remove(conn)
    }

    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w("RemoteControl", "WS error", ex)
    }

    override fun onMessage(conn: WebSocket, message: java.nio.ByteBuffer) {}

    override fun onMessage(conn: WebSocket, message: String) {
        var reqId = ""
        try {
            val root = JSONObject(message)
            reqId = root.optString("reqId", "")
            when (root.optString("type")) {
                "pair" -> handlePair(conn, JSONObject(root.optString("data", "{}")), reqId)
                "auth" -> handleAuth(conn, JSONObject(root.optString("data", "{}")), reqId)
                "unpair" -> handleUnpair(conn, root, reqId)
                "command" -> {
                    if (!authorized.contains(conn)) {
                        conn.send(err("no autorizado: empareja primero", reqId))
                        conn.close(1008, "unauthorized")
                        return
                    }
                    val inner = JSONObject(root.optString("data", "{}"))
                    dispatch(conn, inner.optString("command"), inner.optString("data", ""), reqId)
                }
                else -> conn.send(err("tipo desconocido", reqId))
            }
        } catch (e: Exception) {
            conn.send(err(e.message ?: "mensaje malformado", reqId))
        }
    }

    /** Revoca todos los tokens y expulsa inmediatamente a todos los clientes conectados. */
    fun revokeAllSessions() {
        pairing.revokeAll()
        val conns = authorized.toList()
        authorized.clear()
        conns.forEach { ws ->
            try {
                ws.send(err("token revocado desde el dispositivo"))
                ws.close(1008, "revoked")
            } catch (_: Exception) {
            }
        }
        onPinAvailable?.invoke(pairing.currentPin())
    }

    // ---------- emparejamiento ----------

    private fun handlePair(conn: WebSocket, data: JSONObject, reqId: String) {
        if (!pairing.verifyPin(data.optString("pin"))) {
            conn.send(err("PIN incorrecto o caducado", reqId))
            return
        }
        val token = pairing.issueToken(data.optString("name", "PC"))
        authorized.add(conn)
        conn.send(
            withReqId(
                JSONObject().put("type", "pair").put("status", "ok")
                    .put("data", JSONObject().put("token", token).put("name", deviceName).toString()),
                reqId
            ).toString()
        )
        Log.i("RemoteControl", "PC emparejado: ${data.optString("name")}")
        onPinAvailable?.invoke(pairing.currentPin())
        safeBroadcast()
    }

    private fun handleAuth(conn: WebSocket, data: JSONObject, reqId: String) {
        if (pairing.isValid(data.optString("token"))) {
            authorized.add(conn)
            conn.send(
                withReqId(JSONObject().put("type", "auth").put("status", "ok"), reqId).toString()
            )
            safeBroadcast()
        } else {
            conn.send(err("token no válido", reqId))
            conn.close(1008, "unauthorized")
        }
    }

    private fun handleUnpair(conn: WebSocket, root: JSONObject, reqId: String) {
        val token = root.optString("token")
        if (!pairing.isValid(token)) {
            conn.send(err("token no válido", reqId))
            return
        }
        pairing.revoke(token)
        authorized.remove(conn)
        conn.send(
            withReqId(JSONObject().put("type", "unpair").put("status", "ok"), reqId).toString()
        )
        onPinAvailable?.invoke(pairing.currentPin())
    }

    // ---------- comandos ----------

    private fun dispatch(conn: WebSocket, name: String, data: String, reqId: String) {
        when (name) {
            "play" -> onMain { player.play() }
            "pause" -> onMain { player.pause() }
            "next" -> onMain { player.seekToNextMediaItem() }
            "prev" -> onMain { player.seekToPreviousMediaItem() }
            "seek" -> {
                val sec = data.toFloatOrNull()
                    ?: return conn.send(err("seek necesita segundos", reqId))
                onMain {
                    player.seekTo((sec * 1000).toLong().coerceAtLeast(0L))
                    broadcastTrack()
                }
            }
            "skipTo" -> {
                val index = data.toIntOrNull()
                    ?: return conn.send(err("skipTo necesita un índice", reqId))
                onMain {
                    if (index in 0 until player.mediaItemCount) {
                        player.seekToDefaultPosition(index)
                        player.play()
                    }
                }
            }
            "shufflePlaylist" -> onMain {
                player.shuffleModeEnabled = !player.shuffleModeEnabled
                broadcastTrack()
            }
            "repeatMode" -> onMain {
                player.repeatMode = when (data.trim().lowercase()) {
                    "off" -> Player.REPEAT_MODE_OFF
                    "all" -> Player.REPEAT_MODE_ALL
                    "one" -> Player.REPEAT_MODE_ONE
                    else -> when (player.repeatMode) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                }
                broadcastTrack()
            }
            "volume" -> onMain {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am == null) {
                    conn.send(err("audio no disponible", reqId))
                    return@onMain
                }
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val target = when (data.trim()) {
                    "+" -> (current + 1).coerceAtMost(max)
                    "-" -> (current - 1).coerceAtLeast(0)
                    else -> {
                        val pct = data.trim().toIntOrNull()
                            ?: return@onMain conn.send(err("volume necesita 0..100, + o -", reqId))
                        ((pct.coerceIn(0, 100) / 100.0) * max).roundToInt()
                    }
                }
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                conn.send(notification(JSONObject().put("currentTrack", trackJson()), reqId))
                broadcastTrack()
            }

            // ---------- playlists ----------

            "getPlaylists" -> launchSafe(conn, reqId) {
                val lists = playlistRepository.getPlaylists(
                    MediaQuery.PlaylistListQuery(
                        sortBy = PlaylistListSort.NAME,
                        sortOrder = SortOrder.ASC,
                        startIndex = 0,
                    )
                )
                val arr = JSONArray()
                lists.forEach { item ->
                    arr.put(
                        JSONObject()
                            .put("id", item.mediaId)
                            .put("name", item.mediaMetadata.title?.toString() ?: "")
                    )
                }
                conn.send(
                    notification(
                        JSONObject()
                            .put("playlists", arr)
                            .put("supportsPlaylists", supportsPlaylists()),
                        reqId
                    )
                )
            }
            "getPlaylistSongs" -> {
                val id = data.trim()
                if (id.isBlank()) return conn.send(err("id de playlist vacío", reqId))
                launchSafe(conn, reqId) {
                    val items = playlistRepository.getPlaylistSongs(id)
                    conn.send(
                        notification(
                            JSONObject()
                                .put("playlistId", id)
                                .put("songs", mediaItemsToJson(items)),
                            reqId
                        )
                    )
                }
            }
            "playPlaylist" -> {
                val id = data.substringBefore('|').trim()
                if (id.isBlank()) return conn.send(err("id vacío", reqId))
                val trackIndex = data.substringAfter('|', "0").toIntOrNull() ?: 0
                launchSafe(conn, reqId) {
                    val items = playlistRepository.getPlaylistSongs(id)
                    playAll(items, trackIndex, conn, reqId)
                }
            }
            "createPlaylist" -> {
                if (!supportsPlaylists()) {
                    return conn.send(err("el proveedor actual no soporta edición de playlists", reqId))
                }
                val parsed = parseJsonOrNull(data)
                val playlistName = (parsed?.optString("name") ?: data).trim()
                if (playlistName.isBlank()) {
                    return conn.send(err("nombre de playlist vacío", reqId))
                }
                val songIds = parsed?.optJSONArray("songIds").toStringList()
                val isPublic = parsed?.optBoolean("public", false) ?: false
                launchSafe(conn, reqId) {
                    playlistRepository.createPlaylist(
                        name = playlistName,
                        songsToAdd = songIds,
                        public = isPublic
                    )
                    val lists = playlistRepository.getPlaylists(
                        MediaQuery.PlaylistListQuery(
                            sortBy = PlaylistListSort.NAME,
                            sortOrder = SortOrder.ASC,
                            startIndex = 0,
                        )
                    )
                    val arr = JSONArray()
                    lists.forEach { item ->
                        arr.put(
                            JSONObject()
                                .put("id", item.mediaId)
                                .put("name", item.mediaMetadata.title?.toString() ?: "")
                        )
                    }
                    conn.send(
                        notification(
                            JSONObject().put("created", true).put("playlists", arr),
                            reqId
                        )
                    )
                }
            }
            "addToPlaylist" -> {
                if (!supportsPlaylists()) {
                    return conn.send(err("el proveedor actual no soporta edición de playlists", reqId))
                }
                val parsed = parseJsonOrNull(data)
                val playlistId = (parsed?.optString("playlistId") ?: data.substringBefore('|')).trim()
                val songIds = if (parsed != null) {
                    parsed.optJSONArray("songIds").toStringList().ifEmpty {
                        listOfNotNull(parsed.optString("songId").takeIf { it.isNotBlank() })
                    }
                } else {
                    data.substringAfter('|', "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                }
                if (playlistId.isBlank() || songIds.isEmpty()) {
                    return conn.send(err("addToPlaylist requiere playlistId y songIds", reqId))
                }
                launchSafe(conn, reqId) {
                    playlistRepository.addSongsToPlaylist(playlistId, songIds)
                    conn.send(
                        notification(
                            JSONObject().put("updated", true).put("playlistId", playlistId),
                            reqId
                        )
                    )
                }
            }
            "removeFromPlaylist" -> {
                if (!supportsPlaylists()) {
                    return conn.send(err("el proveedor actual no soporta edición de playlists", reqId))
                }
                val parsed = parseJsonOrNull(data)
                val playlistId = (parsed?.optString("playlistId") ?: data.substringBefore('|')).trim()
                val songIds = if (parsed != null) {
                    parsed.optJSONArray("songIds").toStringList().ifEmpty {
                        listOfNotNull(parsed.optString("songId").takeIf { it.isNotBlank() })
                    }
                } else {
                    data.substringAfter('|', "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                }
                if (playlistId.isBlank() || songIds.isEmpty()) {
                    return conn.send(err("removeFromPlaylist requiere playlistId y songIds", reqId))
                }
                launchSafe(conn, reqId) {
                    playlistRepository.removeSongsFromPlaylist(playlistId, songIds)
                    conn.send(
                        notification(
                            JSONObject().put("updated", true).put("playlistId", playlistId),
                            reqId
                        )
                    )
                }
            }
            "deletePlaylist" -> {
                if (!supportsPlaylists()) {
                    return conn.send(err("el proveedor actual no soporta edición de playlists", reqId))
                }
                val playlistId = data.trim()
                if (playlistId.isBlank()) return conn.send(err("id de playlist vacío", reqId))
                launchSafe(conn, reqId) {
                    playlistRepository.deletePlaylist(playlistId)
                    conn.send(
                        notification(
                            JSONObject().put("deleted", true).put("playlistId", playlistId),
                            reqId
                        )
                    )
                }
            }

            // ---------- álbumes, canciones y búsqueda ----------

            "getAlbums" -> launchSafe(conn, reqId) {
                val albums = albumRepository.getAlbums(
                    MediaQuery.AlbumListQuery(
                        sortBy = AlbumListSort.NAME,
                        sortOrder = SortOrder.ASC,
                        startIndex = 0,
                        limit = 500,
                    )
                )
                val arr = JSONArray()
                albums.forEach { item ->
                    val md = item.mediaMetadata
                    arr.put(
                        JSONObject()
                            .put("id", item.mediaId)
                            .put("name", md.title?.toString() ?: "")
                            .put("artist", md.artist?.toString() ?: "")
                    )
                }
                conn.send(notification(JSONObject().put("albums", arr), reqId))
            }
            "getAlbumSongs" -> {
                val id = data.trim()
                if (id.isBlank()) return conn.send(err("id de álbum vacío", reqId))
                launchSafe(conn, reqId) {
                    val all = albumRepository.getAlbum(id) ?: emptyList()
                    val items = if (all.size > 1) all.drop(1) else all
                    conn.send(
                        notification(
                            JSONObject()
                                .put("albumId", id)
                                .put("songs", mediaItemsToJson(items)),
                            reqId
                        )
                    )
                }
            }
            "playAlbum" -> {
                val id = data.substringBefore('|').trim()
                if (id.isBlank()) return conn.send(err("id vacío", reqId))
                val trackIndex = data.substringAfter('|', "0").toIntOrNull() ?: 0
                launchSafe(conn, reqId) {
                    // getAlbum devuelve [álbum] + pistas: el primero no es reproducible.
                    val all = albumRepository.getAlbum(id) ?: emptyList()
                    val items = if (all.size > 1) all.drop(1) else all
                    playAll(items, trackIndex, conn, reqId)
                }
            }
            "getSongs" -> launchSafe(conn, reqId) {
                val songs = songRepository.getSongs(
                    MediaQuery.SongListQuery(
                        sortBy = SongListSort.NAME,
                        sortOrder = SortOrder.ASC,
                        startIndex = 0,
                        limit = 500,
                    )
                )
                conn.send(notification(JSONObject().put("songs", mediaItemsToJson(songs)), reqId))
            }
            "search" -> {
                val query = data.trim()
                if (query.isBlank()) return conn.send(err("búsqueda vacía", reqId))
                launchSafe(conn, reqId) {
                    val provider = MediaProviderManager.currentProvider.value
                    if (provider == null) {
                        conn.send(err("sin proveedor activo", reqId))
                        return@launchSafe
                    }
                    val result = provider.search(
                        MediaQuery.SearchQuery(
                            query = query,
                            songLimit = 100,
                            albumLimit = 50,
                            albumArtistLimit = 20,
                        )
                    )
                    val songsArr = mediaItemsToJson(result.songs.map { it.toMediaItem() })
                    val albumsArr = JSONArray()
                    result.albums.map { it.toMediaItem() }.forEach { item ->
                        val md = item.mediaMetadata
                        albumsArr.put(
                            JSONObject()
                                .put("id", item.mediaId)
                                .put("name", md.title?.toString() ?: "")
                                .put("artist", md.artist?.toString() ?: "")
                        )
                    }
                    conn.send(
                        notification(
                            JSONObject()
                                .put("query", query)
                                .put("songs", songsArr)
                                .put("albums", albumsArr),
                            reqId
                        )
                    )
                }
            }
            "playSong" -> launchSafe(conn, reqId) {
                val songId = data.trim()
                val single = songRepository.getSong(songId)
                if (single != null) {
                    val songs = songRepository.getSongs(
                        MediaQuery.SongListQuery(
                            sortBy = SongListSort.NAME,
                            sortOrder = SortOrder.ASC,
                            startIndex = 0,
                        )
                    )
                    val index = songs.indexOfFirst { it.mediaId == songId }
                    if (index >= 0) {
                        playAll(songs, index, conn, reqId)
                    } else {
                        playAll(listOf(single), 0, conn, reqId)
                    }
                } else {
                    conn.send(err("canción no encontrada", reqId))
                }
            }
            "playAll", "playLibrary" -> launchSafe(conn, reqId) {
                val songs = songRepository.getSongs(
                    MediaQuery.SongListQuery(
                        sortBy = if (name == "playAll") SongListSort.RANDOM else SongListSort.NAME,
                        sortOrder = SortOrder.ASC,
                        startIndex = 0,
                    )
                )
                Log.i("RemoteControl", "$name: ${songs.size} canciones")
                conn.send(notification(JSONObject().put("libraryCount", songs.size), reqId))
                playAll(songs, 0, conn, reqId)
            }

            // ---------- cola ----------

            "getQueue" -> onMain {
                conn.send(notification(queueJson(), reqId))
            }
            "addToQueue", "playNext" -> {
                val songId = data.trim()
                if (songId.isBlank()) return conn.send(err("id de canción vacío", reqId))
                launchSafe(conn, reqId) {
                    val song = songRepository.getSong(songId)
                    if (song == null) {
                        conn.send(err("canción no encontrada", reqId))
                        return@launchSafe
                    }
                    onMain {
                        if (name == "playNext" && player.mediaItemCount > 0) {
                            val insertAt = (player.currentMediaItemIndex + 1)
                                .coerceIn(0, player.mediaItemCount)
                            player.addMediaItem(insertAt, song)
                        } else {
                            player.addMediaItem(song)
                        }
                        if (player.playbackState == Player.STATE_IDLE) {
                            player.prepare()
                        }
                        conn.send(notification(queueJson(), reqId))
                        broadcastTrack()
                    }
                }
            }
            "removeFromQueue" -> {
                val index = data.trim().toIntOrNull()
                    ?: return conn.send(err("removeFromQueue necesita un índice", reqId))
                onMain {
                    if (index in 0 until player.mediaItemCount) {
                        player.removeMediaItem(index)
                        conn.send(notification(queueJson(), reqId))
                        broadcastTrack()
                    } else {
                        conn.send(err("índice fuera de rango", reqId))
                    }
                }
            }
            "moveQueueItem" -> {
                val from = data.substringBefore('|').trim().toIntOrNull()
                val to = data.substringAfter('|', "").trim().toIntOrNull()
                if (from == null || to == null) {
                    return conn.send(err("moveQueueItem necesita from|to", reqId))
                }
                onMain {
                    if (from in 0 until player.mediaItemCount && to in 0 until player.mediaItemCount) {
                        player.moveMediaItem(from, to)
                        conn.send(notification(queueJson(), reqId))
                        broadcastTrack()
                    } else {
                        conn.send(err("índices fuera de rango", reqId))
                    }
                }
            }
            "clearQueue" -> onMain {
                player.clearMediaItems()
                conn.send(notification(queueJson(), reqId))
                broadcastTrack()
            }

            // ---------- estado ----------

            "state" -> onMain {
                conn.send(notification(JSONObject().put("currentTrack", trackJson()), reqId))
            }
            else -> conn.send(err("comando no soportado: $name", reqId))
        }
    }

    private fun launchSafe(conn: WebSocket, reqId: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.w("RemoteControl", "Error ejecutando comando remoto", e)
                conn.send(err(e.message ?: "error interno", reqId))
            }
        }
    }

    private fun supportsPlaylists(): Boolean =
        MediaProviderManager.currentProvider.value?.featureFlags?.contains(ProviderFeature.PLAYLISTS) == true

    private fun mediaItemsToJson(items: List<MediaItem>): JSONArray {
        val arr = JSONArray()
        items.forEach { item ->
            val md = item.mediaMetadata
            arr.put(
                JSONObject()
                    .put("id", item.mediaId)
                    .put("title", md.title?.toString() ?: "")
                    .put("artist", md.artist?.toString() ?: "")
                    .put("album", md.albumTitle?.toString() ?: "")
            )
        }
        return arr
    }

    private fun queueJson(): JSONObject {
        val arr = JSONArray()
        for (i in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(i)
            val md = item.mediaMetadata
            arr.put(
                JSONObject()
                    .put("index", i)
                    .put("id", item.mediaId)
                    .put("title", md.title?.toString() ?: "")
                    .put("artist", md.artist?.toString() ?: "")
                    .put("album", md.albumTitle?.toString() ?: "")
            )
        }
        return JSONObject()
            .put("queue", arr)
            .put("index", player.currentMediaItemIndex)
    }

    private fun playAll(items: List<MediaItem>, startIndex: Int, conn: WebSocket, reqId: String = "") {
        if (items.isEmpty()) {
            conn.send(err("la lista está vacía", reqId))
            return
        }
        onMain {
            player.setMediaItems(items, startIndex.coerceIn(0, items.lastIndex), 0L)
            player.prepare()
            player.play()
        }
    }

    private fun onMain(block: () -> Unit) = main.post { block() }

    private fun parseJsonOrNull(raw: String): JSONObject? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            null
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until length()) {
            val v = optString(i).trim()
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }

    // ---------- notificaciones ----------

    private fun trackJson(): JSONObject {
        val md = player.currentMediaItem?.mediaMetadata
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val maxVol = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 100
        val curVol = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 0
        val volPct = ((curVol.toDouble() / maxVol.toDouble()) * 100.0).roundToInt()
        val repeatStr = when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> "all"
            Player.REPEAT_MODE_ONE -> "one"
            else -> "off"
        }
        return JSONObject()
            .put("id", player.currentMediaItem?.mediaId ?: "")
            .put("title", md?.title?.toString() ?: "")
            .put("artist", md?.artist?.toString() ?: "")
            .put("album", md?.albumTitle?.toString() ?: "")
            .put("playing", player.isPlaying)
            .put("positionMs", player.currentPosition)
            .put("durationMs", if (player.duration > 0) player.duration else 0)
            .put("index", player.currentMediaItemIndex)
            .put("items", player.mediaItemCount)
            .put("shuffle", player.shuffleModeEnabled)
            .put("repeat", repeatStr)
            .put("volume", volPct)
            .put("supportsPlaylists", supportsPlaylists())
    }

    /** Encola en el hilo principal y nunca deja escapar la excepción. */
    private fun safeBroadcast() {
        main.post {
            try {
                broadcastTrack()
            } catch (e: Exception) {
                Log.w("RemoteControl", "no se pudo notificar el estado", e)
            }
        }
    }

    private fun broadcastTrack() {
        val payload = notification(JSONObject().put("currentTrack", trackJson()))
        authorized.forEach { ws ->
            try {
                if (ws.isOpen) ws.send(payload)
            } catch (_: Exception) {
            }
        }
    }

    private fun withReqId(obj: JSONObject, reqId: String): JSONObject {
        if (reqId.isNotEmpty()) obj.put("reqId", reqId)
        return obj
    }

    private fun notification(body: JSONObject, reqId: String = ""): String =
        withReqId(
            JSONObject()
                .put("type", "notification")
                .put("status", "ok")
                .put("data", body.toString()),
            reqId
        ).toString()

    private fun err(msg: String, reqId: String = ""): String =
        withReqId(
            JSONObject()
                .put("type", "message")
                .put("status", "error")
                .put("data", msg),
            reqId
        ).toString()

    // ---------- descubrimiento ----------

    private fun acquireMulticastLock() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wm?.createMulticastLock("kiku-mdns")
            lock?.setReferenceCounted(false)
            lock?.acquire()
            multicastLock = lock
        } catch (e: Exception) {
            Log.w("RemoteControl", "MulticastLock no disponible", e)
        }
    }

    private fun registerNsd() {
        registerOne(SERVICE_TYPE)
        // compatibilidad con clientes de la version anterior
        registerOne(LEGACY_SERVICE_TYPE)
    }

    private fun registerOne(type: String) {
        try {
            val manager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
            val info = NsdServiceInfo().apply {
                serviceName = deviceName
                serviceType = type
                setPort(listenPort)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) {
                    Log.i("RemoteControl", "NSD registrado: ${i.serviceName} (${i.serviceType})")
                }

                override fun onRegistrationFailed(i: NsdServiceInfo, err: Int) {
                    Log.w("RemoteControl", "NSD falló para $type: $err")
                }

                override fun onServiceUnregistered(i: NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo, err: Int) {}
            }
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = manager
            nsdRegistrations.add(listener)
        } catch (e: Exception) {
            Log.w("RemoteControl", "NSD no disponible", e)
        }
    }

    /** Responde al broadcast para redes donde el multicast no pasa. */
    private fun startUdpResponder() {
        thread(name = "kiku-udp-discovery", isDaemon = true) {
            try {
                val socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DISCOVERY_PORT))
                }
                udpSocket = socket
                val buffer = ByteArray(256)
                while (!socket.isClosed) {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length).trim()
                    if (text.startsWith(MAGIC) || text.startsWith(LEGACY_MAGIC)) {
                        val reply = JSONObject()
                            .put("ip", localIp())
                            .put("port", listenPort)
                            .put("name", deviceName)
                            .toString().toByteArray()
                        socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                    }
                }
            } catch (e: Exception) {
                if (udpSocket?.isClosed != true) Log.w("RemoteControl", "UDP discovery", e)
            }
        }
    }

    /** Prioriza interfaces Wi-Fi/Ethernet activas sobre túneles VPN o datos móviles. */
    private fun localIp(): String = try {
        val candidates = NetworkInterface.getNetworkInterfaces().toList()
            .filter { iface ->
                try {
                    iface.isUp && !iface.isLoopback && !iface.isVirtual
                } catch (_: Exception) {
                    false
                }
            }
            .flatMap { iface ->
                iface.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    .map { iface.name.lowercase() to it }
            }

        val preferred = candidates.firstOrNull { (name, addr) ->
            (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("en")) &&
                addr.isSiteLocalAddress
        } ?: candidates.firstOrNull { (name, addr) ->
            !name.startsWith("tun") && !name.startsWith("rmnet") && !name.startsWith("ccmni") &&
                !name.startsWith("docker") && addr.isSiteLocalAddress
        } ?: candidates.firstOrNull()

        preferred?.second?.hostAddress ?: "127.0.0.1"
    } catch (e: Exception) {
        "127.0.0.1"
    }

    fun dispose() {
        if (activeInstance === this) {
            activeInstance = null
        }
        try {
            player.removeListener(playerListener)
        } catch (e: Exception) {
            Log.w("RemoteControl", "removeListener", e)
        }
        try {
            scope.coroutineContext[Job]?.cancel()
        } catch (e: Exception) {
            Log.w("RemoteControl", "scope cancel", e)
        }
        synchronized(nsdRegistrations) {
            nsdRegistrations.forEach { listener ->
                try {
                    nsdManager?.unregisterService(listener)
                } catch (e: Exception) {
                    Log.w("RemoteControl", "NSD unregister", e)
                }
            }
            nsdRegistrations.clear()
        }
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (e: Exception) {
            Log.w("RemoteControl", "MulticastLock release", e)
        }
        multicastLock = null
        try {
            udpSocket?.close()
        } catch (e: Exception) {
            Log.w("RemoteControl", "UDP close", e)
        }
    }

    companion object {
        @Volatile
        var activeInstance: RemoteControlServer? = null
            private set

        const val PORT = 30001
        const val DISCOVERY_PORT = 30002
        const val SERVICE_TYPE = "_kiku._tcp"
        const val LEGACY_SERVICE_TYPE = "_chora-remote._tcp"
        const val MAGIC = "KIKU_DISCOVER"
        const val LEGACY_MAGIC = "CHORA_REMOTE_DISCOVER"
    }
}
