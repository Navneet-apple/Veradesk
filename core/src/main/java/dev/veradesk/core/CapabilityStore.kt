package dev.veradesk.core

import android.content.Context

/** Per-capability access switches enforced on the controlled device. */
class CapabilityStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("veradesk.capabilities", Context.MODE_PRIVATE)

    fun isEnabled(capability: String): Boolean =
        prefs.getBoolean(capability, defaultEnabled(capability))

    fun setEnabled(capability: String, enabled: Boolean) {
        prefs.edit().putBoolean(capability, enabled).apply()
    }

    fun all(): Map<String, Boolean> = Capability.all.associateWith { isEnabled(it) }

    fun reset() {
        prefs.edit().clear().apply()
    }

    /** The remote terminal is the only capability that is off until opted in. */
    private fun defaultEnabled(capability: String): Boolean =
        capability != Capability.TERMINAL
}
