package dev.veradesk.host

import android.content.Context
import android.os.Build

class HostPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("veradesk.host", Context.MODE_PRIVATE)

    var host: String
        get() = prefs.getString("host", "") ?: ""
        set(value) = prefs.edit().putString("host", value).apply()

    var port: Int
        get() = prefs.getInt("port", 45871)
        set(value) = prefs.edit().putInt("port", value).apply()

    var code: String
        get() = prefs.getString("code", "") ?: ""
        set(value) = prefs.edit().putString("code", value).apply()

    var remember: Boolean
        get() = prefs.getBoolean("remember", true)
        set(value) = prefs.edit().putBoolean("remember", value).apply()

    var relayHost: String
        get() = prefs.getString("relay_host", "") ?: ""
        set(value) = prefs.edit().putString("relay_host", value).apply()

    var relayPort: Int
        get() = prefs.getInt("relay_port", 45870)
        set(value) = prefs.edit().putInt("relay_port", value).apply()

    var room: String
        get() = prefs.getString("room", "") ?: ""
        set(value) = prefs.edit().putString("room", value).apply()

    var displayName: String
        get() = prefs.getString("display_name", Build.MODEL) ?: Build.MODEL
        set(value) = prefs.edit().putString("display_name", value).apply()

    fun clearConnection() {
        prefs.edit()
            .remove("host")
            .remove("code")
            .remove("relay_host")
            .remove("room")
            .apply()
    }
}
