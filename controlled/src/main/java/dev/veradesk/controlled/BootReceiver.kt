package dev.veradesk.controlled

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.veradesk.core.SessionLog

/**
 * Secondary boot hook. The root-installed `/data/adb/service.d` script is the
 * primary path (it also re-applies AppOps and starts the agent as UID 0); this
 * receiver covers devices where the script cannot run and the app is launched
 * normally after boot.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = ControlledPrefs(context)
        if (!prefs.setupCompleted || !prefs.autoStartOnBoot) return
        if (!prefs.useRoot && !RootManager.authorized) {
            // Without root there is nothing to resume before user interaction.
            return
        }
        runCatching {
            ControlService.start(context)
            SessionLog.log("boot", "Agent restarted after boot")
        }.onFailure {
            SessionLog.log("boot", "Boot autostart failed: ${it.message}")
        }
    }
}
