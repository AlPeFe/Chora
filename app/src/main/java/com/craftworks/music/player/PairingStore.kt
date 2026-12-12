package com.craftworks.music.player

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONObject

/**
 * Emparejamiento de PCs con la app.
 *
 * - PIN de 6 dígitos (se regenera tras cada emparejamiento o reinicio del servicio).
 * - Al emparejar se emite un token de 32 bytes; la app guarda solo su SHA-256.
 * - La desvinculación borra el hash: el PC deja de poder mandar comandos.
 */
class PairingStore(context: Context) {

    private val prefs = context.getSharedPreferences("chora_remote_pairing", Context.MODE_PRIVATE)
    private val rng = SecureRandom()
    private var pin: String? = null

    /**
     * El PIN vive mientras el servicio está en marcha y no se haya usado.
     * No caduca por tiempo: la notificación no se refresca sola, así que un PIN
     * que caduca a los 5 minutos acaba mostrando un valor inválido.
     */
    @Synchronized
    fun currentPin(): String {
        if (pin == null) {
            pin = String.format("%06d", rng.nextInt(1_000_000))
        }
        return pin!!
    }

    @Synchronized
    fun verifyPin(candidate: String): Boolean {
        val current = pin ?: return false
        val ok = candidate.trim() == current
        if (ok) invalidatePin()
        return ok
    }

    @Synchronized
    fun invalidatePin() {
        pin = null
    }

    @Synchronized
    fun issueToken(pcName: String): String {
        val token = ByteArray(32).also { rng.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val map = tokens()
        map.put(hash(token), JSONObject().put("name", pcName.ifBlank { "PC" })
            .put("addedAt", System.currentTimeMillis()).toString())
        prefs.edit().putString(KEY_TOKENS, map.toString()).apply()
        return token
    }

    @Synchronized
    fun isValid(token: String?): Boolean {
        if (token.isNullOrBlank()) return false
        return tokens().has(hash(token))
    }

    @Synchronized
    fun devices(): List<Pair<String, String>> =
        tokens().keys().asSequence().map { key ->
            val obj = JSONObject(tokens().getString(key))
            key.take(8) to obj.optString("name", "PC")
        }.toList()

    @Synchronized
    fun revoke(token: String) {
        val map = tokens()
        map.remove(hash(token))
        prefs.edit().putString(KEY_TOKENS, map.toString()).apply()
    }

    @Synchronized
    fun revokeAll() {
        prefs.edit().remove(KEY_TOKENS).apply()
    }

    fun deviceCount(): Int = tokens().length()

    private fun tokens(): JSONObject {
        val raw = prefs.getString(KEY_TOKENS, null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (e: Exception) {
            JSONObject()
        }
    }

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray())
            .joinToString("") { "%02x".format(it) }

    private companion object {
        const val KEY_TOKENS = "paired_tokens"
    }
}
