package dev.veradesk.core

import android.content.Context
import java.security.SecureRandom

/**
 * Persistent pairing material.
 *
 * The pairing code is a shared secret displayed on the controlled device and
 * typed on the host. The peer identity fingerprint is pinned on first
 * successful authenticated connection (trust-on-first-use, bound to the code).
 */
class PairingStore(context: Context, private val role: Role) : PinStore {

    private val prefs = context.applicationContext
        .getSharedPreferences("veradesk.pairing.${role.name.lowercase()}", Context.MODE_PRIVATE)

    var pairingCode: String
        get() {
            val existing = prefs.getString(KEY_CODE, null)
            if (existing != null) return existing
            val generated = newCode()
            prefs.edit().putString(KEY_CODE, generated).apply()
            return generated
        }
        set(value) {
            val normalized = value.filterNot { it.isWhitespace() }.uppercase()
            prefs.edit().putString(KEY_CODE, normalized).apply()
        }

    var relayRoom: String
        get() {
            val existing = prefs.getString(KEY_ROOM, null)
            if (existing != null) return existing
            val generated = newCode(8)
            prefs.edit().putString(KEY_ROOM, generated).apply()
            return generated
        }
        set(value) {
            prefs.edit().putString(KEY_ROOM, value).apply()
        }

    private val pinKey: String
        get() = if (role == Role.HOST) KEY_HOST_PIN else KEY_CONTROLLED_PIN

    override fun expectedPin(): ByteArray? {
        val value = prefs.getString(pinKey, null) ?: return null
        return runCatching { Crypto.unb64(value) }.getOrNull()
    }

    override fun rememberPin(fingerprint: ByteArray) {
        val expected = expectedPin()
        if (expected != null) {
            if (!Crypto.constantTimeEquals(expected, fingerprint)) {
                throw SecurityException("Pinned device identity changed")
            }
            return
        }
        prefs.edit().putString(pinKey, Crypto.b64(fingerprint)).apply()
    }

    fun hasPin(): Boolean = expectedPin() != null

    fun regenerateCode() {
        pairingCode = newCode()
    }

    fun resetPairings() {
        prefs.edit()
            .remove(KEY_HOST_PIN)
            .remove(KEY_CONTROLLED_PIN)
            .remove(KEY_CODE)
            .remove(KEY_ROOM)
            .apply()
    }

    fun clearPeerPin() {
        prefs.edit().remove(pinKey).apply()
    }

    companion object {
        private const val KEY_CODE = "pairing_code"
        private const val KEY_ROOM = "relay_room"
        private const val KEY_HOST_PIN = "host_pin"
        private const val KEY_CONTROLLED_PIN = "controlled_pin"
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val random = SecureRandom()

        fun newCode(length: Int = 16): String {
            val sb = StringBuilder(length)
            repeat(length) { sb.append(ALPHABET[random.nextInt(ALPHABET.length)]) }
            return sb.toString()
        }

        fun relayToken(room: String, code: String): String {
            val normalizedCode = code.filterNot { it.isWhitespace() }.uppercase()
            val digest = Crypto.sha256("veradesk-relay|${room.uppercase()}|$normalizedCode".toByteArray(Charsets.UTF_8))
            return digest.take(16).joinToString("") { "%02x".format(it) }
        }
    }
}

enum class Role {
    HOST,
    CONTROLLED
}

interface PinStore {
    fun expectedPin(): ByteArray?
    fun rememberPin(fingerprint: ByteArray)
}
