package dev.veradesk.controlled

import dev.veradesk.core.SessionLog
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Injects input through a single long-lived local root shell. Commands are
 * generated from validated integers or sanitized text only. Nothing here is
 * reachable from the network except through the authenticated command handler.
 */
class InputInjector(private val rootManager: RootManager) {

    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private val draining = AtomicBoolean(false)

    private fun ensureShell(): BufferedWriter? {
        writer?.let { return it }
        if (!RootManager.authorized) return null
        val binary = rootManager.suBinary() ?: return null
        val started = runCatching {
            ProcessBuilder(binary).redirectErrorStream(true).start()
        }.getOrNull() ?: return null
        process = started
        writer = BufferedWriter(OutputStreamWriter(started.outputStream, Charsets.UTF_8))
        draining.set(true)
        Thread({
            val buffer = ByteArray(1024)
            runCatching {
                while (draining.get()) {
                    val read = started.inputStream.read(buffer)
                    if (read < 0) break
                }
            }
        }, "veradesk-su-drain").apply { isDaemon = true }.start()
        return writer
    }

    fun tap(x: Int, y: Int): Boolean = command("input tap ${x.coerceAtLeast(0)} ${y.coerceAtLeast(0)}")

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val duration = durationMs.coerceIn(50, 5000)
        return command(
            "input swipe ${x1.coerceAtLeast(0)} ${y1.coerceAtLeast(0)} " +
                "${x2.coerceAtLeast(0)} ${y2.coerceAtLeast(0)} $duration"
        )
    }

    fun key(code: Int): Boolean = command("input keyevent $code")

    fun text(value: String): Boolean {
        val sanitized = Shell.sanitizeInputText(value)
        if (sanitized.isEmpty()) return false
        return command("input text ${Shell.quote(sanitized)}")
    }

    private fun command(line: String): Boolean {
        val out = ensureShell() ?: return false
        return runCatching {
            out.write(line)
            out.newLine()
            out.flush()
            true
        }.getOrElse {
            SessionLog.log("input", "Injection failed: ${it.message}")
            false
        }
    }

    fun close() {
        draining.set(false)
        runCatching { writer?.close() }
        writer = null
        runCatching { process?.destroy() }
        process = null
    }
}
