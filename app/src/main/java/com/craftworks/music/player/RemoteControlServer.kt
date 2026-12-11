package com.craftworks.music.player

/*
 * Servidor de control remoto LAN para Chora (Apache-2.0) con emparejamiento.
 *
 * Protocolo:
 *   <- {"type":"hello","data":"{\"name\":\"Chora M21\",\"pairing\":true,\"paired\":0}"}
 *   -> {"type":"pair","data":"{\"pin\":\"123456\",\"name\":\"PC-Alex\"}"}
 *   <- {"type":"pair","status":"ok","data":"{\"token\":\"...\"}"}
 *   -> {"type":"auth","data":"{\"token\":\"...\"}"}
 *   -> {"type":"command","token":"...","data":"{\"command\":\"next\",\"data\":\"\"}"}
 *   -> {"type":"unpair","token":"..."}
 *
 * Descubrimiento: mDNS `_chora-remote._tcp` + broadcast UDP :30002.
 * Dependencia: implementation("org.java-websocket:Java-WebSocket:1.6.0")
 */

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.craftworks.music.data.model.MediaQuery
import com.craftworks.music.data.model.AlbumListSort
import com.craftworks.music.data.model.PlaylistListSort
import com.craftworks.music.data.model.SongListSort
import com.craftworks.music.data.model.SortOrder
import com.craftworks.music.data.repository.AlbumRepository
import com.craftworks.music.data.repository.PlaylistRepository
import com.craftworks.music.data.repository.SongRepository
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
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
    private var registration: NsdManager.RegistrationListener? = null
    private var udpSocket: DatagramSocket? = null

    private val deviceName: String = "kiku " + (Build.MODEL ?: "DAP")
    private val listenPort: Int = port

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = safeBroadcast()
        override fun onIsPlayingChanged(isPlaying: Boolean) = safeBroadcast()
    }

    init {
        // Sin esto, reiniciar la app deja el puerto en TIME_WAIT y el bind falla.
        setReuseAddr(true)
        player.addListener(playerListener)
    }

    // ---------- ciclo de vida ----------

    override fun onStart() {
        connectionLostTimeout = 0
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
        try {
            val root = JSONObject(message)
            when (root.optString("type")) {
                "pair" -> handlePair(conn, JSONObject(root.optString("data", "{}")))
                "auth" -> handleAuth(conn, JSONObject(root.optString("data", "{}")))
                "unpair" -> handleUnpair(conn, root)
                "command" -> {
                    if (!authorized.contains(conn)) {
                        conn.send(err("no autorizado: empareja primero"))
                        conn.close(1008, "unauthorized")
                        return
                    }
                    val inner = JSONObject(root.optString("data", "{}"))
                    dispatch(conn, inner.optString("command"), inner.optString("data", ""))
                }
                else -> conn.send(err("tipo desconocido"))
            }
        } catch (e: Exception) {
            conn.send(err(e.message ?: "mensaje malformado"))
        }
    }

    // ---------- emparejamiento ----------

    private fun handlePair(conn: WebSocket, data: JSONObject) {
        if (!pairing.verifyPin(data.optString("pin"))) {
            conn.send(err("PIN incorrecto o caducado"))
            return
        }
        val token = pairing.issueToken(data.optString("name", "PC"))
        authorized.add(conn)
        conn.send(
            JSONObject().put("type", "pair").put("status", "ok")
                .put("data", JSONObject().put("token", token).put("name", deviceName).toString())
                .toString()
        )
        Log.i("RemoteControl", "PC emparejado: ${data.optString("name")}")
        onPinAvailable?.invoke(pairing.currentPin())
        safeBroadcast()
    }

    private fun handleAuth(conn: WebSocket, data: JSONObject) {
        if (pairing.isValid(data.optString("token"))) {
            authorized.add(conn)
            conn.send(JSONObject().put("type", "auth").put("status", "ok").toString())
            safeBroadcast()
        } else {
            conn.send(err("token no válido"))
            conn.close(1008, "unauthorized")
        }
    }

    private fun handleUnpair(conn: WebSocket, root: JSONObject) {
        val token = root.optString("token")
        if (!pairing.isValid(token)) {
            conn.send(err("token no válido"))
            return
        }
        pairing.revoke(token)
        authorized.remove(conn)
        conn.send(JSONObject().put("type", "unpair").put("status", "ok").toString())
        onPinAvailable?.invoke(pairing.currentPin())
    }

    // ---------- comandos ----------

    private fun dispatch(conn: WebSocket, name: String, data: String) {
        when (name) {
            "play" -> onMain { player.play() }
            "pause" -> onMain { player.pause() }
            "next" -> onMain { player.seekToNextMediaItem() }
            "prev" -> onMain { player.seekToPreviousMediaItem() }
            "seek" -> {
                val sec = data.toFloatOrNull()
                    ?: return conn.send(err("seek necesita segundos"))
                onMain { player.seekTo((sec * 1000).toLong()) }
            }
            "skipTo" -> {
                val index = data.toIntOrNull()
                    ?: return conn.send(err("skipTo necesita un índice"))
                onMain { player.seekToDefaultPosition(index) }
            }
            "shufflePlaylist" -> onMain { player.shuffleModeEnabled = !player.shuffleModeEnabled }
            "playPlaylist" -> {
                val id = data.substringBefore('|')
                if (id.isBlank()) return conn.send(err("id vacío"))
                scope.launch {
                    val items = playlistRepository.getPlaylistSongs(id)
                    playAll(items, data.substringAfter('|', "0").toIntOrNull() ?: 0, conn)
                }
            }
            "playAlbum" -> {
                val id = data.substringBefore('|')
                if (id.isBlank()) return conn.send(err("id vacío"))
                scope.launch {
                    // getAlbum devuelve [álbum] + pistas: el primero no es reproducible.
                    val all = albumRepository.getAlbum(id) ?: emptyList()
                    val items = if (all.size > 1) all.drop(1) else all
                    playAll(items, data.substringAfter('|', "0").toIntOrNull() ?: 0, conn)
                }
            }
            "getAlbums" -> scope.launch {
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
                    arr.put(
                        JSONObject()
                            .put("id", item.mediaId)
                            .put("name", item.mediaMetadata.title?.toString() ?: "")
                            .put("artist", item.mediaMetadata.artist?.toString() ?: "")
                    )
                }
                conn.send(notification(JSONObject().put("albums", arr)))
            }
            "getSongs" -> scope.launch {
                val songs = songRepository.getSongs(
                    MediaQuery.SongListQuery(
                        sortBy = SongListSort.NAME,
                        sortOrder = SortOrder.ASC,
                        startIndex = 0,
                        limit = 500,
                    )
                )
                val arr = JSONArray()
                songs.forEach { item ->
                    arr.put(
                        JSONObject()
                            .put("id", item.mediaId)
                            .put("title", item.mediaMetadata.title?.toString() ?: "")
                            .put("artist", item.mediaMetadata.artist?.toString() ?: "")
                            .put("album", item.mediaMetadata.albumTitle?.toString() ?: "")
                    )
                }
                conn.send(notification(JSONObject().put("songs", arr)))
            }
            "playSong" -> scope.launch {
                val songs = songRepository.getSongs(
                    MediaQuery.SongListQuery(
                        sortBy = SongListSort.NAME,
                        sortOrder = SortOrder.ASC,
                        startIndex = 0,
                    )
                )
                val index = songs.indexOfFirst { it.mediaId == data }
                if (index >= 0) playAll(songs, index, conn) else conn.send(err("canción no encontrada"))
            }
            "getPlaylists" -> scope.launch {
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
                conn.send(notification(JSONObject().put("playlists", arr)))
            }
            "playAll", "playLibrary" -> scope.launch {
                val songs = songRepository.getSongs(
                    MediaQuery.SongListQuery(
                        sortBy = if (name == "playAll") SongListSort.RANDOM else SongListSort.NAME,
                        sortOrder = SortOrder.ASC,
                        startIndex = 0,
                    )
                )
                Log.i("RemoteControl", "playAll: ${songs.size} canciones")
                conn.send(notification(JSONObject().put("libraryCount", songs.size)))
                playAll(songs, 0, conn)
            }
            "getQueue" -> onMain {
                val arr = JSONArray()
                for (i in 0 until player.mediaItemCount) {
                    val md = player.getMediaItemAt(i).mediaMetadata
                    arr.put(
                        JSONObject()
                            .put("index", i)
                            .put("id", player.getMediaItemAt(i).mediaId)
                            .put("title", md.title?.toString() ?: "")
                            .put("artist", md.artist?.toString() ?: "")
                    )
                }
                conn.send(
                    notification(
                        JSONObject().put("queue", arr).put("index", player.currentMediaItemIndex)
                    )
                )
            }
            "state" -> onMain {
                conn.send(notification(JSONObject().put("currentTrack", trackJson())))
            }
            else -> conn.send(err("comando no soportado: $name"))
        }
    }

    private fun playAll(items: List<MediaItem>, startIndex: Int, conn: WebSocket) {
        if (items.isEmpty()) {
            conn.send(err("la lista está vacía"))
            return
        }
        onMain {
            player.setMediaItems(items, startIndex.coerceIn(0, items.lastIndex), 0L)
            player.prepare()
            player.play()
        }
    }

    private fun onMain(block: () -> Unit) = main.post { block() }

    // ---------- notificaciones ----------

    private fun trackJson(): JSONObject {
        val md = player.currentMediaItem?.mediaMetadata
        return JSONObject()
            .put("title", md?.title?.toString() ?: "")
            .put("artist", md?.artist?.toString() ?: "")
            .put("album", md?.albumTitle?.toString() ?: "")
            .put("playing", player.isPlaying)
            .put("positionMs", player.currentPosition)
            .put("durationMs", if (player.duration > 0) player.duration else 0)
            .put("index", player.currentMediaItemIndex)
            .put("items", player.mediaItemCount)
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
        authorized.forEach { it.send(payload) }
    }

    private fun notification(body: JSONObject): String = JSONObject()
        .put("type", "notification")
        .put("status", "ok")
        .put("data", body.toString())
        .toString()

    private fun err(msg: String): String = JSONObject()
        .put("type", "message")
        .put("status", "error")
        .put("data", msg)
        .toString()

    // ---------- descubrimiento ----------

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
            registration = listener
        } catch (e: Exception) {
            Log.w("RemoteControl", "NSD no disponible", e)
        }
    }

    /** Responde al broadcast para redes donde el multicast no pasa. */
    private fun startUdpResponder() {
        thread(name = "chora-udp-discovery", isDaemon = true) {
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
                            .put("port", port)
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

    private fun localIp(): String = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { !it.isLoopbackAddress && it is Inet4Address }
            ?.hostAddress ?: "127.0.0.1"
    } catch (e: Exception) {
        "127.0.0.1"
    }

    fun dispose() {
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
        try {
            registration?.let { nsdManager?.unregisterService(it) }
        } catch (e: Exception) {
            Log.w("RemoteControl", "NSD unregister", e)
        }
        try {
            udpSocket?.close()
        } catch (e: Exception) {
            Log.w("RemoteControl", "UDP close", e)
        }
    }

    companion object {
        const val PORT = 30001
        const val DISCOVERY_PORT = 30002
        const val SERVICE_TYPE = "_kiku._tcp"
        const val LEGACY_SERVICE_TYPE = "_chora-remote._tcp"
        const val MAGIC = "KIKU_DISCOVER"
        const val LEGACY_MAGIC = "CHORA_REMOTE_DISCOVER"
    }
}
