package dev.veradesk.core

import org.json.JSONObject
import java.util.Base64

/**
 * A self-contained connection ticket shared by the controlled device and pasted
 * on the host. It carries everything needed for a manual or relay connection so
 * the host never has to copy several separate values by hand.
 */
data class PairingInviteData(
    val host: String,
    val port: Int,
    val code: String,
    val relay: Boolean,
    val relayHost: String,
    val relayPort: Int,
    val room: String
)

object PairingInvite {

    private const val PREFIX = "VD1:"
    const val DEFAULT_PORT = 45871
    const val DEFAULT_RELAY_PORT = 45870

    fun encode(
        host: String,
        port: Int = DEFAULT_PORT,
        code: String,
        relay: Boolean = false,
        relayHost: String = "",
        relayPort: Int = DEFAULT_RELAY_PORT,
        room: String = ""
    ): String {
        val json = JSONObject()
            .put("host", host)
            .put("port", port)
            .put("code", normalizeCode(code))
            .put("relay", relay)
            .put("relayHost", relayHost)
            .put("relayPort", relayPort)
            .put("room", room.uppercase())
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toString().toByteArray(Charsets.UTF_8))
        return PREFIX + encoded
    }

    /**
     * Accepts a full `VD1:` invite or a bare pairing code. Returns null when the
     * text does not contain enough information to connect.
     */
    fun decode(raw: String): PairingInviteData? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        if (text.startsWith(PREFIX, ignoreCase = true)) {
            val payload = text.substring(PREFIX.length)
            return runCatching {
                val bytes = Base64.getUrlDecoder().decode(payload)
                val json = JSONObject(String(bytes, Charsets.UTF_8))
                val code = normalizeCode(json.optString("code"))
                if (code.length < 8) return null
                PairingInviteData(
                    host = json.optString("host").trim(),
                    port = json.optInt("port", DEFAULT_PORT),
                    code = code,
                    relay = json.optBoolean("relay", false),
                    relayHost = json.optString("relayHost").trim(),
                    relayPort = json.optInt("relayPort", DEFAULT_RELAY_PORT),
                    room = json.optString("room").trim().uppercase()
                )
            }.getOrNull()
        }

        val code = normalizeCode(text)
        if (code.length >= 8) {
            return PairingInviteData("", DEFAULT_PORT, code, false, "", DEFAULT_RELAY_PORT, "")
        }
        return null
    }

    fun normalizeCode(code: String): String =
        code.filterNot { it.isWhitespace() }.uppercase()
}
