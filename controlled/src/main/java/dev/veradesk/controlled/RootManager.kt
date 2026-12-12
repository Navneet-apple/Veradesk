package dev.veradesk.controlled

import android.content.Context
import android.content.Intent
import android.util.Log
import com.topjohnwu.superuser.Shell
import dev.veradesk.core.SessionLog
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Root integration built on libsu.
 *
 * Root managers on modern Android (Magisk, KernelSU, KernelSU Next, APatch)
 * intentionally hide the `su` binary from the app namespace until the UID has
 * been granted root. Existence checks such as `File("/system/bin/su").exists()`
 * therefore produce false negatives, so this class never inspects the
 * filesystem. Instead it:
 *
 *   1. detects which root manager package is installed (safe, no prompt), and
 *   2. asks libsu to open a root shell, letting the root manager show its own
 *      grant prompt exactly once.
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
        runCatching { Shell.enableVerboseLogging = false }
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
     * Opens a root shell via libsu and reports whether the UID is actually root.
     * This call may block while the root manager displays its prompt, so callers
     * must invoke it off the main thread and only in response to a user action.
     */
    fun probe(): RootStatus {
        val manager = detectManager()
        val shell = runCatching { Shell.getShell() }.getOrNull()
        val isRoot = shell?.isRoot == true && runCatching {
            val result = shell.newJob().add("id -u").exec()
            result.code == 0 && result.out.any { line -> line.trim() == "0" }
        }.getOrDefault(false)

        authorized = isRoot
        prefs.edit().putBoolean(KEY_AUTHORIZED, isRoot).apply()

        if (isRoot) {
            val variant = detectVariant(manager, shell)
            SessionLog.log("root", "Root granted via $variant")
            return RootStatus(
                granted = true,
                variant = variant,
                detail = "Root access granted. Veradesk can provision everything silently.",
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
            variant = "None",
            detail = "No root manager detected. Use Continue without root to grant standard access.",
            managerPackage = null,
            managerLabel = null
        )
    }

    private fun detectVariant(manager: ManagerInfo?, shell: Shell?): String {
        if (manager != null) return manager.label
        val version = runCatching {
            shell?.let {
                val result = it.newJob().add("su -v 2>/dev/null; su -V 2>/dev/null").exec()
                result.out.joinToString(" ").uppercase()
            }.orEmpty()
        }.getOrDefault("")
        return when {
            version.contains("KERNELSU") -> "KernelSU / KernelSU Next"
            version.contains("APATCH") -> "APatch"
            version.contains("MAGISK") -> "Magisk"
            else -> "Root"
        }
    }

    /** Runs a single command through the cached root shell. */
    fun exec(command: String, timeoutMs: Int = 15_000): ExecResult =
        execScript(command, timeoutMs)

    /** Compatibility overload: [maxOutputBytes] is capped internally. */
    fun exec(command: String, timeoutMs: Int, @Suppress("UNUSED_PARAMETER") maxOutputBytes: Int): ExecResult =
        execScript(command, timeoutMs)

    /** Runs a (possibly multi-line) script through the cached root shell. */
    fun execScript(script: String, timeoutMs: Int = 60_000): ExecResult {
        val shell = runCatching { Shell.getShell() }.getOrNull()
            ?: return ExecResult(-1, "Root shell unavailable", false)
        if (!shell.isRoot) {
            authorized = false
            return ExecResult(-1, "Root not granted", false)
        }
        val future = runCatching { shell.newJob().add(script).enqueue() }.getOrElse {
            return ExecResult(-1, it.message ?: "Unable to start root command", false)
        }
        return try {
            val result = future.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            val output = (result.out + result.err).joinToString("\n").take(MAX_OUTPUT)
            ExecResult(result.code, output, false)
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            ExecResult(-1, "Command timed out", true)
        } catch (error: Exception) {
            Log.w(TAG, "Root command failed", error)
            ExecResult(-1, error.message ?: "Root command failed", false)
        }
    }

    /** Convenience for commands whose stdout should be interpreted. */
    fun output(command: String, timeoutMs: Int = 10_000): String =
        exec(command, timeoutMs).output.trim()
}
