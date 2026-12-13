package dev.veradesk.controlled

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import dev.veradesk.core.SessionLog

/**
 * One-tap root provisioning. Every change is applied through the root shell and
 * progress is reported live per category so the setup wizard can tick rows as
 * they complete.
 */
class RootProvisioner(
    private val context: Context,
    private val rootManager: RootManager
) {

    enum class Step {
        ROOT,
        PERMISSIONS,
        APPOPS,
        NOTIFICATIONS,
        BATTERY,
        BOOT,
        DAEMON
    }

    enum class State { PENDING, RUNNING, OK, ERROR }

    data class Update(
        val step: Step,
        val state: State,
        val message: String = ""
    )

    data class Result(
        val granted: Boolean,
        val detail: String,
        val failures: List<String>
    )

    private val pkg: String get() = context.packageName

    private val notificationComponent: String
        get() = "$pkg/dev.veradesk.controlled.VeradeskNotificationListener"

    private val permissions = listOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.WRITE_EXTERNAL_STORAGE
    )

    private val appOps = listOf(
        "MANAGE_EXTERNAL_STORAGE",
        "SYSTEM_ALERT_WINDOW",
        "PROJECT_MEDIA",
        "RUN_IN_BACKGROUND",
        "RUN_ANY_IN_BACKGROUND",
        "START_FOREGROUND",
        "WAKE_LOCK",
        "WRITE_SETTINGS",
        "READ_CLIPBOARD",
        "WRITE_CLIPBOARD"
    )

    /**
     * Runs the complete provisioning sequence. [onUpdate] is delivered on a
     * background thread and must be marshalled to the UI by the caller.
     */
    fun grantEverything(
        withBootScript: Boolean = false,
        onUpdate: (Update) -> Unit
    ): Result {
        val failures = mutableListOf<String>()

        onUpdate(Update(Step.ROOT, State.RUNNING))
        val status = rootManager.probe()
        if (!status.granted) {
            onUpdate(Update(Step.ROOT, State.ERROR, status.detail))
            return Result(false, status.detail, listOf(status.detail))
        }
        onUpdate(Update(Step.ROOT, State.OK, status.detail))

        // 1. Runtime permissions (API mismatches are ignored on purpose).
        onUpdate(Update(Step.PERMISSIONS, State.RUNNING))
        val permissionScript = buildString {
            appendLine("PKG=\"$pkg\"")
            appendLine("for PERM in \\")
            permissions.forEachIndexed { index, permission ->
                val suffix = if (index == permissions.lastIndex) "; do" else " \\"
                appendLine("  $permission$suffix")
            }
            appendLine("  pm grant \"\$PKG\" \"\$PERM\" 2>/dev/null || true")
            appendLine("done")
        }
        rootManager.execScript(permissionScript, 40_000)
        val missingPermissions = permissions.filter { permission ->
            runCatching {
                context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
            }.getOrDefault(true)
        }
        val criticalMissing = missingPermissions.filter { it == Manifest.permission.CAMERA || it == Manifest.permission.RECORD_AUDIO }
        if (criticalMissing.isEmpty()) {
            onUpdate(Update(Step.PERMISSIONS, State.OK, "Runtime permissions granted"))
        } else {
            val message = "Could not grant: ${criticalMissing.joinToString { it.substringAfterLast('.') }}"
            failures += message
            onUpdate(Update(Step.PERMISSIONS, State.ERROR, message))
        }

        // 2. AppOps (background, storage, overlay, clipboard, fallback projection).
        onUpdate(Update(Step.APPOPS, State.RUNNING))
        val appOpScript = buildString {
            appendLine("PKG=\"$pkg\"")
            appendLine("for OP in \\")
            appOps.forEachIndexed { index, op ->
                val suffix = if (index == appOps.lastIndex) "; do" else " \\"
                appendLine("  $op$suffix")
            }
            appendLine("  appops set \"\$PKG\" \"\$OP\" allow 2>/dev/null || true")
            appendLine("done")
        }
        rootManager.execScript(appOpScript, 30_000)
        onUpdate(Update(Step.APPOPS, State.OK, "System AppOps applied"))

        // 3. Notification listener.
        onUpdate(Update(Step.NOTIFICATIONS, State.RUNNING))
        rootManager.exec(
            "cmd notification allow_listener \"$notificationComponent\" 2>/dev/null || true",
            10_000
        )
        val listenerReady = VeradeskNotificationListener.isEnabled(context)
        if (listenerReady) {
            onUpdate(Update(Step.NOTIFICATIONS, State.OK, "Notification listener enabled"))
        } else {
            // Some OEMs need a short settle delay before the setting is visible.
            Thread.sleep(400)
            if (VeradeskNotificationListener.isEnabled(context)) {
                onUpdate(Update(Step.NOTIFICATIONS, State.OK, "Notification listener enabled"))
            } else {
                onUpdate(
                    Update(
                        Step.NOTIFICATIONS,
                        State.ERROR,
                        "Notification listener could not be enabled automatically"
                    )
                )
            }
        }

        // 4. Doze / battery whitelist.
        onUpdate(Update(Step.BATTERY, State.RUNNING))
        rootManager.exec(
            "dumpsys deviceidle whitelist +\"$pkg\" 2>/dev/null || true",
            10_000
        )
        onUpdate(Update(Step.BATTERY, State.OK, "Battery optimization exemption applied"))

        if (withBootScript) {
            onUpdate(Update(Step.BOOT, State.RUNNING))
            if (installBootScript()) {
                onUpdate(Update(Step.BOOT, State.OK, "Boot autostart installed"))
            } else {
                onUpdate(Update(Step.BOOT, State.ERROR, "Boot autostart could not be installed"))
            }
        }

        SessionLog.log(
            "root",
            if (failures.isEmpty()) "Provisioning complete" else "Provisioning finished with ${failures.size} issue(s)"
        )
        return Result(
            granted = true,
            detail = if (failures.isEmpty()) "Everything is granted" else "Some items need attention",
            failures = failures
        )
    }

    fun isBootScriptInstalled(): Boolean {
        val result = rootManager.exec("test -f $BOOT_SCRIPT && echo yes || echo no", 8_000)
        return result.output.contains("yes")
    }

    /** Installs /data/adb/service.d/veradesk_boot.sh with mode 0755. */
    fun installBootScript(): Boolean {
        val script = buildBootScript()
        val encoded = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = buildString {
            appendLine("mkdir -p /data/adb/service.d")
            appendLine("echo '$encoded' | base64 -d > $BOOT_SCRIPT")
            appendLine("chmod 755 $BOOT_SCRIPT")
            appendLine("chown 0:0 $BOOT_SCRIPT")
            appendLine("test -f $BOOT_SCRIPT && echo INSTALLED")
        }
        val result = rootManager.execScript(command, 20_000)
        val ok = result.output.contains("INSTALLED")
        SessionLog.log("root", if (ok) "Boot script installed" else "Boot script install failed")
        return ok
    }

    /** Removes the boot autostart script. */
    fun removeBootScript(): Boolean {
        val result = rootManager.exec("rm -f $BOOT_SCRIPT && echo REMOVED", 10_000)
        return result.output.contains("REMOVED")
    }

    private fun buildBootScript(): String = buildString {
        appendLine("#!/system/bin/sh")
        appendLine("# Generated by Veradesk Controlled. Re-applies persistent access on boot.")
        appendLine("export PATH=/system/bin:/system/xbin:/sbin:\$PATH")
        appendLine("PKG=\"$pkg\"")
        appendLine("SVC=\"\$PKG/dev.veradesk.controlled.ControlService\"")
        appendLine("ACTION=\"dev.veradesk.controlled.action.START\"")
        appendLine("until [ \"\$(getprop sys.boot_completed)\" = \"1\" ]; do sleep 2; done")
        appendLine("sleep 5")
        appendLine("for OP in \\")
        appOps.forEachIndexed { index, op ->
            val suffix = if (index == appOps.lastIndex) "; do" else " \\"
            appendLine("  $op$suffix")
        }
        appendLine("  appops set \"\$PKG\" \"\$OP\" allow >/dev/null 2>&1 || true")
        appendLine("done")
        appendLine("dumpsys deviceidle whitelist +\"\$PKG\" >/dev/null 2>&1 || true")
        appendLine("cmd notification allow_listener \"$notificationComponent\" >/dev/null 2>&1 || true")
        // `am` inherits the boot script's UID 0 here, so it may start the
        // non-exported foreground service before any user interaction.
        appendLine("i=0")
        appendLine("while [ \$i -lt 60 ]; do")
        appendLine("  if pidof \"\$PKG\" >/dev/null 2>&1; then break; fi")
        appendLine(
            "  am start-foreground-service -n \"\$SVC\" -a \"\$ACTION\" " +
                ">/dev/null 2>&1 || true"
        )
        appendLine("  sleep 5")
        appendLine("  i=\$((i+1))")
        appendLine("done")
        appendLine("exit 0")
    }

    fun currentPermissionReport(): String {
        val camera = context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val mic = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val notifications = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return buildString {
            append("Camera: ").append(if (camera) "allowed" else "not allowed")
            append(" • Microphone: ").append(if (mic) "allowed" else "not allowed")
            append(" • Notifications: ").append(if (notifications) "allowed" else "not allowed")
        }
    }

    companion object {
        const val BOOT_SCRIPT = "/data/adb/service.d/veradesk_boot.sh"
        const val BOOT_DIR = "/data/adb/service.d"
    }
}
