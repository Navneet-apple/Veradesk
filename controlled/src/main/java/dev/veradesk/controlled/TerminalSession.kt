package dev.veradesk.controlled

import dev.veradesk.core.SessionLog
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A single consented shell attached to the active host session.
 *
 * The shell runs as the app user by default. Root is only used when the user
 * explicitly enabled both remote terminal access and the root-shell switch on
 * the controlled device. The process is killed when the session ends.
 */
class TerminalSession(
    private val useRoot: Boolean,
    private val onData: (ByteArray) -> Unit,
    private val onExit: (Int) -> Unit,
    private val onError: (String) -> Unit
) {

    private val running = AtomicBoolean(false)
    private var process: Process? = null
    private var writer: OutputStream? = null
    private var readerThread: Thread? = null

    fun start(): Boolean {
        if (running.get()) return true
        val command = if (useRoot) {
            arrayOf("su", "-c", "/system/bin/sh -i")
        } else {
            arrayOf("/system/bin/sh", "-i")
        }
        val started = runCatching {
            ProcessBuilder(*command)
                .redirectErrorStream(true)
                .apply {
                    environment()["TERM"] = "dumb"
                    environment()["PS1"] = "veradesk:\\w$ "
                }
                .start()
        }.onFailure {
            SessionLog.log("terminal", "Unable to start shell: ${it.message}")
        }.getOrNull()
        if (started == null) {
            onError("Unable to start a shell on the controlled device")
            return false
        }
        process = started
        writer = started.outputStream
        running.set(true)
        readerThread = Thread({ pump(started) }, "veradesk-terminal-read").apply {
            isDaemon = true
            start()
        }
        SessionLog.log("terminal", "Terminal shell started (${if (useRoot) "root" else "app user"})")
        return true
    }

    private fun pump(started: Process) {
        val buffer = ByteArray(4096)
        try {
            val input = started.inputStream
            while (running.get()) {
                val count = input.read(buffer)
                if (count <= 0) break
                onData(buffer.copyOf(count))
            }
        } catch (error: Exception) {
            if (running.get()) SessionLog.log("terminal", "Shell read stopped: ${error.message}")
        } finally {
            val wasRunning = running.getAndSet(false)
            val code = runCatching { started.waitFor() }.getOrDefault(-1)
            runCatching { writer?.close() }
            writer = null
            process = null
            if (wasRunning) onExit(code)
        }
    }

    fun write(bytes: ByteArray) {
        val stream = writer ?: return
        runCatching {
            synchronized(this) {
                stream.write(bytes)
                stream.flush()
            }
        }.onFailure {
            SessionLog.log("terminal", "Shell write failed: ${it.message}")
            onError("Terminal input failed")
        }
    }

    fun resize(cols: Int, rows: Int) {
        // Pipes do not expose a PTY; the app can still render terminal output.
        SessionLog.log("terminal", "Resize requested (${cols}x$rows) but pipes ignore it")
    }

    fun close() {
        if (!running.getAndSet(false) && process == null) return
        runCatching { process?.destroy() }
        runCatching { process?.let { if (it.isAlive) it.destroyForcibly() } }
        runCatching { writer?.close() }
        writer = null
        process = null
        readerThread?.interrupt()
        readerThread = null
        SessionLog.log("terminal", "Terminal shell closed")
    }
}
