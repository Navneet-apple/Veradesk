package dev.veradesk.controlled

import android.content.Context
import android.content.Intent
import android.util.Log
import dev.veradesk.core.SessionLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Root integration for Magisk, KernelSU / KernelSU Next and APatch.
 *
 * Root managers keep `su` off the normal PATH on many devices (KernelSU and
 * APatch install it under `/data/adb`, Magisk under `/debug_ramdisk`), and may
 * only mount it into a granted app's namespace. libsu's `Shell.getShell()` runs
 * a plain `su`, which fails when the binary is not on PATH, so the binary is
 * located explicitly instead. Only allowlisted commands are executed; there is
 * no network shell.
 */
class RootManager(private val context: Context) {

    data class ManagerInfo(val packageName: String, val label: String)

    data class RootStatus(
        val granted: Boolean,
        val variant: String,
        val detail: String,
        val managerPackage: String? = null,
        val managerLabel: String? = null
    )

    data class ExecResult(val exitCode: Int, val output: String, val timedOut: Boolean)

    private val prefs = context.applicationContext
        .getSharedPreferences("veradesk.controlled", Context.MODE_PRIVATE)

    init {
        if (prefs.getBoolean(KEY_AUTHORIZED, false)) authorized = true
    }

    companion object {
        private const val TAG = "VeradeskRoot"
        private const val KEY_AUTHORIZED = "root_authorized"
        private const val MAX_OUTPUT = 512 * 1024

        @Volatile
        var authorized: Boolean = false
            private set

        /** Packages that are known to provide a root manager. */
        val KNOWN_MANAGERS = listOf(
            ManagerInfo("com.topjohnwu.magisk", "Magisk"),
            ManagerInfo("me.weishu.kernelsu", "KernelSU"),
            ManagerInfo("com.rifsxd.ksunext", "KernelSU Next"),
            ManagerInfo("me.bmax.apatch", "APatch")
        )
    }

    /** Detects an installed root manager without ever invoking `su`. */
    fun detectManager(): ManagerInfo? {
        val pm = context.packageManager
        return KNOWN_MANAGERS.firstOrNull { manager ->
            runCatching { pm.getPackageInfo(manager.packageName, 0) }.isSuccess
        }
    }

    /** Opens the detected root manager's UI so the user can grant access. */
    fun openManager(): Boolean {
        val manager = detectManager() ?: return false
        val launch = context.packageManager.getLaunchIntentForPackage(manager.packageName)
            ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(launch) }.isSuccess
    }

    /**
     * Locates the `su` binary without invoking it (apart from the harmless
     * `command -v su` lookup). If a root manager package is installed but the
     * binary is hidden until this UID is granted, fall back to PATH so the root
     * manager can show its prompt.
     */
    private fun suBinary(): String? {
        val candidates = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su"
        )
        candidates.firstOrNull { runCatching { File(it).exists() }.getOrDefault(false) }
            ?.let { return it }
        runCatching {
            val process = ProcessBuilder("sh", "-c", "command -v su")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText().trim()
            process.waitFor(3, TimeUnit.SECONDS)
            output.takeIf { it.isNotEmpty() && process.exitValue() == 0 }
        }.getOrNull()?.let { return it }
        if (detectManager() != null) return "su"
        return null
    }

    /**
     * Requests root and reports whether the UID is actually root. This call may
     * block while the root manager displays its prompt, so callers must invoke
     * it off the main thread and only in response to a user action.
     */
    fun probe(): RootStatus {
        val manager = detectManager()
        val binary = suBinary()
        if (binary == null) {
            authorized = false
            prefs.edit().putBoolean(KEY_AUTHORIZED, false).apply()
            return RootStatus(
                granted = false,
                variant = manager?.label ?: "None",
                detail = "No su binary found. Use Continue without root to grant standard access.",
                managerPackage = manager?.packageName,
                managerLabel = manager?.label
            )
        }

        val result = exec("id", 30_000)
        val granted = !result.timedOut && Regex("(?m)^uid=0\\b").containsMatchIn(result.output)
        authorized = granted
        prefs.edit().putBoolean(KEY_AUTHORIZED, granted).apply()

        if (granted) {
            val variant = detectVariant(manager, binary)
            SessionLog.log("root", "Root granted via $variant")
            return RootStatus(
                granted = true,
                variant = variant,
                detail = "Root access granted. Veradesk can provision everything silently.",
                managerPackage = manager?.packageName,
                managerLabel = manager?.label
            )
        }

        if (result.timedOut) {
            val label = manager?.label ?: "your root manager"
            return RootStatus(
                granted = false,
                variant = manager?.label ?: "Root",
                detail = "Root prompt timed out. Open $label, grant root to Veradesk Controlled, then tap Retry.",
                managerPackage = manager?.packageName,
                managerLabel = manager?.label
            )
        }

        if (manager != null) {
            return RootStatus(
                granted = false,
                variant = manager.label,
                detail = "Superuser not yet enabled for Veradesk Controlled. Open ${manager.label}, " +
                    "grant root to Veradesk Controlled, then tap Retry.",
                managerPackage = manager.packageName,
                managerLabel = manager.label
            )
        }
        return RootStatus(
            granted = false,
            variant = "Root",
            detail = "su detected but not authorized yet. Approve the root prompt, then tap Retry.",
            managerPackage = null,
            managerLabel = null
        )
    }

    private fun detectVariant(manager: ManagerInfo?, binary: String): String =
        manager?.label ?: when {
            binary.contains("ksu") -> "KernelSU / KernelSU Next"
            binary.contains("/ap/") -> "APatch"
            binary.contains("/debug_ramdisk/") -> "Magisk"
            else -> "Root"
        }

    /**
     * Starts a long-running script through `su -c` and returns its live process
     * so callers can stream stdout/stderr instead of buffering until exit.
     */
    fun startScript(script: String): Process? {
        val binary = suBinary() ?: return null
        return runCatching {
            ProcessBuilder(binary, "-c", script)
                .redirectErrorStream(true)
                .start()
        }.getOrNull()
    }

    /** Runs a single command through `su -c`. */
    fun exec(command: String, timeoutMs: Int = 15_000): ExecResult =
        execScript(command, timeoutMs)

    /** Compatibility overload: [maxOutputBytes] is capped internally. */
    fun exec(command: String, timeoutMs: Int, maxOutputBytes: Int): ExecResult =
        execScript(command, timeoutMs, maxOutputBytes)

    /** Runs a (possibly multi-line) script through `su -c`. */
    fun execScript(
        script: String,
        timeoutMs: Int = 60_000,
        maxOutputBytes: Int = MAX_OUTPUT
    ): ExecResult {
        val binary = suBinary()
            ?: return ExecResult(-1, "su binary not found", false)
        val process = runCatching {
            ProcessBuilder(binary, "-c", script)
                .redirectErrorStream(true)
                .start()
        }.getOrElse {
            Log.w(TAG, "Unable to start su", it)
            return ExecResult(-1, it.message ?: "Unable to start su", false)
        }

        val output = ByteArrayOutputStream()
        val limit = maxOutputBytes.coerceIn(1, MAX_OUTPUT)
        val reader = Thread {
            runCatching {
                val buffer = ByteArray(4096)
                while (true) {
                    val read = process.inputStream.read(buffer)
                    if (read < 0) break
                    synchronized(output) {
                        if (output.size() < limit) {
                            output.write(buffer, 0, minOf(read, limit - output.size()))
                        }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()

        val finished = runCatching { process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!finished) runCatching { process.destroyForcibly() }
        runCatching { reader.join(1500) }
        val text = synchronized(output) { output.toString(Charsets.UTF_8.name()) }
        val code = if (finished) runCatching { process.exitValue() }.getOrDefault(-1) else -1
        return ExecResult(code, text, !finished)
    }

    /** Convenience for commands whose stdout should be interpreted. */
    fun output(command: String, timeoutMs: Int = 10_000): String =
        exec(command, timeoutMs).output.trim()
}
