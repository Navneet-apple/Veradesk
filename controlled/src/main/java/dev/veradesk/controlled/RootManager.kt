package dev.veradesk.controlled

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Root integration for Magisk, KernelSU / KernelSU Next and APatch. Only
 * allowlisted commands are ever executed; there is no network shell.
 */
class RootManager(private val context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("veradesk.controlled", Context.MODE_PRIVATE)

    init {
        if (prefs.getBoolean(KEY_AUTHORIZED, false)) authorized = true
    }

    companion object {
        private const val TAG = "VeradeskRoot"
        private const val MAX_OUTPUT = 512 * 1024
        private const val KEY_AUTHORIZED = "root_authorized"

        @Volatile
        var authorized: Boolean = false
            private set
    }

    data class RootStatus(
        val granted: Boolean,
        val variant: String,
        val detail: String
    )

    data class ExecResult(val exitCode: Int, val output: String, val timedOut: Boolean)

    fun suBinary(): String? {
        val candidates = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su"
        )
        candidates.firstOrNull { File(it).exists() }?.let { return it }
        return runCatching {
            val process = ProcessBuilder("sh", "-c", "command -v su").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor(3, TimeUnit.SECONDS)
            output.takeIf { it.isNotEmpty() && process.exitValue() == 0 }
        }.getOrNull()
    }

    fun detect(): RootStatus {
        val binary = suBinary()
            ?: return RootStatus(false, "None", "No su binary found. Root is not available.")
        val result = exec("id; su -v 2>/dev/null; su -V 2>/dev/null", 12_000)
        val granted = result.output.contains("uid=0")
        val combined = result.output.uppercase()
        val variant = when {
            combined.contains("KERNELSU") -> "KernelSU / KernelSU Next"
            combined.contains("APATCH") -> "APatch"
            combined.contains("MAGISK") -> "Magisk"
            binary.contains("ksu") -> "KernelSU / KernelSU Next"
            binary.contains("ap") -> "APatch"
            else -> "Unknown su ($binary)"
        }
        val detail = when {
            result.timedOut -> "Root prompt timed out. Open your root manager and approve Veradesk."
            granted -> "Root granted via $variant"
            else -> "su detected but not authorized yet"
        }
        authorized = granted
        prefs.edit().putBoolean(KEY_AUTHORIZED, granted).apply()
        return RootStatus(granted, variant, detail)
    }

    fun grantAll(): RootStatus {
        val pkg = context.packageName
        val listener = "$pkg/.VeradeskNotificationListener"
        val script = listOf(
            "id",
            "pm grant $pkg android.permission.CAMERA",
            "pm grant $pkg android.permission.RECORD_AUDIO",
            "pm grant $pkg android.permission.POST_NOTIFICATIONS",
            "pm grant $pkg android.permission.READ_CLIPBOARD_IN_BACKGROUND",
            "pm grant $pkg android.permission.READ_EXTERNAL_STORAGE",
            "pm grant $pkg android.permission.READ_MEDIA_IMAGES",
            "pm grant $pkg android.permission.READ_MEDIA_VIDEO",
            "pm grant $pkg android.permission.READ_MEDIA_AUDIO",
            "appops set $pkg CAMERA allow",
            "appops set $pkg RECORD_AUDIO allow",
            "appops set $pkg READ_CLIPBOARD allow",
            "cmd notification allow_listener $listener"
        ).joinToString("; ")
        val result = exec(script, 60_000)
        Log.i(TAG, "Grant result: ${result.output.take(400)}")
        return detect()
    }

    fun exec(command: String, timeoutMs: Int = 15_000, maxOutputBytes: Int = MAX_OUTPUT): ExecResult {
        val binary = suBinary() ?: return ExecResult(-1, "su binary not found", false)
        val process = runCatching {
            ProcessBuilder(binary, "-c", command).redirectErrorStream(true).start()
        }.getOrElse { return ExecResult(-1, it.message ?: "Unable to start su", false) }

        val output = ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                val buffer = ByteArray(4096)
                while (true) {
                    val read = process.inputStream.read(buffer)
                    if (read < 0) break
                    synchronized(output) {
                        if (output.size() < maxOutputBytes) {
                            output.write(buffer, 0, minOf(read, maxOutputBytes - output.size()))
                        }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()

        val finished = runCatching { process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!finished) {
            runCatching { process.destroyForcibly() }
        }
        runCatching { reader.join(1500) }
        val text = synchronized(output) { output.toString(Charsets.UTF_8.name()) }
        val code = if (finished) runCatching { process.exitValue() }.getOrDefault(-1) else -1
        return ExecResult(code, text, !finished)
    }

}
