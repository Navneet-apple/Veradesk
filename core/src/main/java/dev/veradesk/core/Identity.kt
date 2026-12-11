package dev.veradesk.core

import android.content.Context
import java.security.KeyPair
import java.util.UUID

/**
 * Long-term device identity. The key pair is generated on first launch and
 * used only to pin peers (it is not used to encrypt traffic; sessions use
 * ephemeral ECDH keys). The device id is a random UUID.
 */
class Identity private constructor(
    val keyPair: KeyPair,
    val deviceId: String
) {
    val publicBytes: ByteArray get() = keyPair.public.encoded
    val fingerprint: ByteArray get() = Crypto.sha256(publicBytes)

    fun fingerprintHex(): String = fingerprint.joinToString("") { "%02x".format(it) }

    companion object {
        private const val PREFS = "veradesk.identity"

        fun loadOrCreate(context: Context): Identity {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val privateB64 = prefs.getString("private", null)
            val publicB64 = prefs.getString("public", null)
            val deviceId = prefs.getString("device_id", null)
                ?: UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() }

            if (privateB64 != null && publicB64 != null) {
                runCatching {
                    val privateKey = Crypto.privateKey(Crypto.unb64(privateB64))
                    val publicKey = Crypto.publicKey(Crypto.unb64(publicB64))
                    return Identity(KeyPair(publicKey, privateKey), deviceId)
                }
            }

            val pair = Crypto.generateEcKeyPair()
            prefs.edit()
                .putString("private", Crypto.b64(pair.private.encoded))
                .putString("public", Crypto.b64(pair.public.encoded))
                .apply()
            return Identity(pair, deviceId)
        }
    }
}
