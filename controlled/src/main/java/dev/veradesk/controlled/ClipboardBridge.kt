package dev.veradesk.controlled

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import org.json.JSONObject

/**
 * Clipboard access is heavily restricted by Android. This tries the normal
 * clipboard API (works when granted READ_CLIPBOARD_IN_BACKGROUND or when the
 * app is focused) and then an allowlisted root fallback.
 */
class ClipboardBridge(
    private val context: Context,
    private val rootManager: RootManager
) {

    fun read(): JSONObject {
        val direct = runCatching {
            val manager = context.getSystemService(ClipboardManager::class.java)
            val clip = manager.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(context).toString()
            } else {
                ""
            }
        }.getOrDefault("")
        if (direct.isNotEmpty()) return JSONObject().put("text", direct)
        if (!RootManager.authorized) {
            return JSONObject()
                .put("text", "")
                .put("message", "Clipboard read is blocked. Grant root and clipboard access on the controlled device.")
        }

        val root = rootManager.exec("cmd clipboard get 2>/dev/null", 5000)
        val text = root.output.trim()
        if (root.exitCode == 0 && text.isNotEmpty() && !text.contains("Unknown command", true)) {
            return JSONObject().put("text", text)
        }
        return JSONObject()
            .put("text", "")
            .put("message", "Clipboard read is blocked by Android on this build. Grant clipboard access or use text input instead.")
    }

    fun write(value: String): JSONObject {
        val direct = runCatching {
            val manager = context.getSystemService(ClipboardManager::class.java)
            manager.setPrimaryClip(ClipData.newPlainText("Veradesk", value))
            true
        }.getOrDefault(false)
        if (direct) return JSONObject().put("text", value).put("ok", true)
        if (!RootManager.authorized) {
            return JSONObject()
                .put("text", "")
                .put("message", "Clipboard write is blocked. Grant root on the controlled device.")
        }

        val escaped = Shell.quote(value)
        val root = rootManager.exec("cmd clipboard set $escaped 2>/dev/null", 5000)
        if (root.exitCode == 0) {
            return JSONObject().put("text", value).put("ok", true)
        }
        return JSONObject()
            .put("text", "")
            .put("message", "Clipboard write is blocked by Android on this build")
    }
}
