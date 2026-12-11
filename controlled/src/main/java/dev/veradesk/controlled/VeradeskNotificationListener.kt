package dev.veradesk.controlled

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

class VeradeskNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val entry = JSONObject()
            .put("package", sbn.packageName)
            .put("title", title.take(200))
            .put("text", text.take(600))
            .put("time", sbn.postTime)
        synchronized(entries) {
            entries.addLast(entry)
            while (entries.size > MAX_ENTRIES) entries.removeFirst()
        }
    }

    companion object {
        private const val MAX_ENTRIES = 100
        private val entries = ArrayDeque<JSONObject>()

        fun snapshot(): JSONArray = synchronized(entries) {
            JSONArray().also { array -> entries.forEach { array.put(it) } }
        }

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val component = ComponentName(context, VeradeskNotificationListener::class.java)
            val flattened = component.flattenToString()
            val shortName = "${component.packageName}/.${component.className.substringAfterLast('.')}"
            return enabled.split(':').any {
                it.equals(flattened, true) || it.equals(shortName, true) ||
                    (it.contains(component.packageName, true) &&
                        it.contains("VeradeskNotificationListener", true))
            }
        }
    }
}
