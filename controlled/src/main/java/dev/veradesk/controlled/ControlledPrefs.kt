package dev.veradesk.controlled

import android.content.Context
import android.os.Build

class ControlledPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("veradesk.controlled", Context.MODE_PRIVATE)

    var relayEnabled: Boolean
        get() = prefs.getBoolean("relay_enabled", false)
        set(value) = prefs.edit().putBoolean("relay_enabled", value).apply()

    var relayHost: String
        get() = prefs.getString("relay_host", "") ?: ""
        set(value) = prefs.edit().putString("relay_host", value).apply()

    var relayPort: Int
        get() = prefs.getInt("relay_port", 45870)
        set(value) = prefs.edit().putInt("relay_port", value).apply()

    var deviceName: String
        get() = prefs.getString("device_name", Build.MODEL) ?: Build.MODEL
        set(value) = prefs.edit().putString("device_name", value).apply()

    var autoSetupDone: Boolean
        get() = prefs.getBoolean("auto_setup_done", false)
        set(value) = prefs.edit().putBoolean("auto_setup_done", value).apply()

    companion object {
        const val SERVER_PORT = 45871
    }
}
