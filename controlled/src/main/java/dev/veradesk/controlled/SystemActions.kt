package dev.veradesk.controlled

object SystemActions {

    fun execute(rootManager: RootManager, action: String): String {
        if (!RootManager.authorized) {
            return "Root permission not granted. Open Veradesk Controlled and tap Grant root permissions."
        }
        val command = when (action) {
            "reboot" -> "svc power reboot || reboot"
            "shutdown" -> "svc power shutdown || reboot -p"
            "wifi_on" -> "svc wifi enable; cmd wifi set-wifi-enabled enabled"
            "wifi_off" -> "svc wifi disable; cmd wifi set-wifi-enabled disabled"
            "bt_on" -> "cmd bluetooth_manager enable; svc bluetooth enable"
            "bt_off" -> "cmd bluetooth_manager disable; svc bluetooth disable"
            "volume_up" -> "input keyevent 24"
            "volume_down" -> "input keyevent 25"
            else -> return "Unknown action: $action"
        }
        val result = rootManager.exec(command, 15_000)
        return when {
            result.timedOut -> "Command timed out"
            result.exitCode != 0 -> "Command failed: ${result.output.take(300)}"
            action == "reboot" || action == "shutdown" -> "Command accepted"
            else -> "Done"
        }
    }
}
