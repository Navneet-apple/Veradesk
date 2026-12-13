package dev.veradesk.controlled

import android.content.Context
import android.os.Build

class ControlledPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("veradesk.controlled", Context.MODE_PRIVATE)

    var relayEnabled: Boolean
        get() = prefs.getBoolean("relay_enabled", BuildConfig.RELAY_HOST.isNotBlank())
        set(value) = prefs.edit().putBoolean("relay_enabled", value).apply()

    var relayHost: String
        get() = prefs.getString("relay_host", null)
            ?: BuildConfig.RELAY_HOST
        set(value) = prefs.edit().putString("relay_host", value).apply()

    var relayPort: Int
        get() = prefs.getInt("relay_port", BuildConfig.RELAY_PORT)
        set(value) = prefs.edit().putInt("relay_port", value).apply()

    var deviceName: String
        get() = prefs.getString("device_name", Build.MODEL) ?: Build.MODEL
        set(value) = prefs.edit().putString("device_name", value).apply()

    var autoSetupDone: Boolean
        get() = prefs.getBoolean("auto_setup_done", false)
        set(value) = prefs.edit().putBoolean("auto_setup_done", value).apply()

    /** True once the guided wizard has been completed at least once. */
    var setupCompleted: Boolean
        get() = prefs.getBoolean("setup_completed", false)
        set(value) = prefs.edit().putBoolean("setup_completed", value).apply()

    /** Whether the user chose the root-backed flow or the standard fallback. */
    var useRoot: Boolean
        get() = prefs.getBoolean("use_root", true)
        set(value) = prefs.edit().putBoolean("use_root", value).apply()

    /**
     * Install the boot autostart script when provisioning with root. Enabled by
     * default so a single "Grant Everything Permanently" tap also survives a
     * reboot; the dashboard switch can still turn it off explicitly.
     */
    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("auto_start_boot", true)
        set(value) = prefs.edit().putBoolean("auto_start_boot", value).apply()

    /** Remote terminal access is opt-in and disabled by default. */
    var terminalEnabled: Boolean
        get() = prefs.getBoolean("terminal_enabled", false)
        set(value) = prefs.edit().putBoolean("terminal_enabled", value).apply()

    /**
     * When enabled, the terminal runs through `su`. Kept separate from
     * [terminalEnabled] so an app-user shell and a root shell require two
     * explicit choices.
     */
    var terminalUseRoot: Boolean
        get() = prefs.getBoolean("terminal_use_root", false)
        set(value) = prefs.edit().putBoolean("terminal_use_root", value).apply()

    companion object {
        const val SERVER_PORT = 45871
        const val DEFAULT_RELAY_PORT = 45870
    }
}
