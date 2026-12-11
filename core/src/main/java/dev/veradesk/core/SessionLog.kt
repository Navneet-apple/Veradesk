package dev.veradesk.core

import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet

/**
 * In-memory session history shared by both apps. This intentionally never
 * includes pairing codes, keys or file contents.
 */
object SessionLog {

    private const val MAX_LINES = 300
    private val formatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArraySet<(String) -> Unit>()

    fun log(tag: String, message: String) {
        val line = "${LocalTime.now().format(formatter)} [$tag] $message"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        listeners.forEach { listener -> runCatching { listener(line) } }
    }

    fun snapshot(): String = synchronized(lines) { lines.joinToString("\n") }

    fun addListener(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }
}
