package dev.veradesk.controlled

import dev.veradesk.core.SessionLog

/**
 * Fallback input injection used only when the privileged [RootCaptureDaemon] is
 * not running (for example in non-root mode). The daemon path injects
 * MotionEvent/KeyEvent objects in-process and never spawns a process per event.
 *
 * This fallback is deliberately allowlisted: commands are built from validated
 * integers or sanitized text and cannot escape the root shell.
 */
class InputInjector(private val rootManager: RootManager) {

    fun tap(x: Int, y: Int): Boolean =
        run("input tap ${x.coerceAtLeast(0)} ${y.coerceAtLeast(0)}")

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val duration = durationMs.coerceIn(50, 5000)
        return run(
            "input swipe ${x1.coerceAtLeast(0)} ${y1.coerceAtLeast(0)} " +
                "${x2.coerceAtLeast(0)} ${y2.coerceAtLeast(0)} $duration"
        )
    }

    fun key(code: Int): Boolean = run("input keyevent ${code.coerceIn(0, 1000)}")

    fun text(value: String): Boolean {
        val sanitized = Shell.sanitizeInputText(value)
        if (sanitized.isEmpty()) return false
        return run("input text ${Shell.quote(sanitized)}")
    }

    private fun run(line: String): Boolean {
        if (!RootManager.authorized) return false
        val result = rootManager.exec(line, 10_000)
        val ok = !result.timedOut && result.exitCode == 0
        if (!ok) SessionLog.log("input", "Fallback injection failed: ${result.output.take(160)}")
        return ok
    }

    fun close() = Unit
}
