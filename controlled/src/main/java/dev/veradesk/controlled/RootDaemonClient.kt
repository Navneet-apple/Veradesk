package dev.veradesk.controlled

import android.content.Context
import android.util.Log
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.Frames
import dev.veradesk.core.ScreenFrame
import dev.veradesk.core.SessionLog
import dev.veradesk.core.VideoFrame
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-process client for [dev.veradesk.controlled.daemon.RootCaptureDaemon].
 *
 * ControlService launches the root daemon through `su`, resolving the APK with
 * `pm path` and choosing `app_process64` on 64-bit devices. The daemon listens
 * on loopback TCP (`127.0.0.1:<port>`, SELinux-safe) and authenticates with a
 * random per-launch token. This client captures the daemon's stdout/stderr and
 * forwards every line to the live Logs tab and logcat, so a startup crash is
 * never silent. If the daemon reports that UID 0 cannot create a display, it is
 * relaunched as the shell UID (2000).
 */
class RootDaemonClient(
    private val context: Context,
    private val rootManager: RootManager,
    private val onFrame: (ScreenFrame) -> Unit,
    private val onVideo: (VideoFrame) -> Unit,
    private val onEvent: (JSONObject) -> Unit,
    private val onSystemAudio: (AudioFrame) -> Unit,
    private val onFailure: (String) -> Unit
) {

    private val random = SecureRandom()
    private var token: String = ""
    private var port: Int = dev.veradesk.controlled.daemon.RootCaptureDaemon.DEFAULT_PORT
    private val running = AtomicBoolean(false)
    private val relaunchRequested = AtomicBoolean(false)
    private val shellUid = AtomicBoolean(false)

    @Volatile
    private var process: Process? = null
    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var output: DataOutputStream? = null
    private var supervisorThread: Thread? = null
    private var logThread: Thread? = null

    @Volatile
    var connected: Boolean = false
        private set

    @Volatile
    var captureActive: Boolean = false
        private set

    @Volatile
    var captureMode: String = "none"
        private set

    /** Latest requested capture parameters, replayed after a UID 2000 relaunch. */
    @Volatile
    private var pendingCapture: Pair<Int, Int>? = null

    /** Launches the daemon process and supervises the loopback connection. */
    fun start(): Boolean {
        if (running.get()) return connected
        if (!RootManager.authorized) {
            onFailure("Root is not granted; privileged capture is unavailable")
            return false
        }
        token = newToken()
        port = reservePort()
        running.set(true)
        supervisorThread = Thread({ supervise() }, "veradesk-daemon-connect").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun supervise() {
        try {
            if (!launch(shellUid = false)) {
                onFailure("Root capture daemon could not be launched")
                return
            }
            while (running.get()) {
                val current = process
                if (current == null) break
                if (connectOnce()) {
                    connected = true
                    SessionLog.log("daemon", "Connected to privileged capture daemon")
                    replayPendingCapture()
                    readLoop()
                }
                if (!running.get()) break
                if (relaunchRequested.compareAndSet(true, false)) {
                    if (!shellUid.get()) {
                        relaunchAsShell()
                        continue
                    }
                }
                if (!current.isAlive) {
                    onFailure(
                        "Root capture daemon exited (code ${runCatching { current.exitValue() }.getOrDefault(-1)})"
                    )
                    break
                }
                sleep(400)
            }
        } catch (error: Exception) {
            if (running.get()) {
                connected = false
                SessionLog.log(
                    "daemon",
                    "Supervisor stopped: ${error.message ?: error.javaClass.simpleName}"
                )
                onFailure("Root capture daemon connection failed")
            }
        }
    }

    private fun relaunchAsShell() {
        SessionLog.log("daemon", "UID 0 display capture denied; relaunching daemon as shell UID 2000")
        shellUid.set(true)
        connected = false
        closeConnection()
        killProcess()
        launch(shellUid = true)
    }

    private fun launch(shellUid: Boolean): Boolean {
        val script = buildLaunchScript(shellUid)
        val started = rootManager.startScript(script)
        if (started == null) {
            SessionLog.log("daemon", "Unable to start su process for the capture daemon")
            return false
        }
        process = started
        startLogPump(started)
        return true
    }

    /**
     * Resolves the installed APK with `pm path` (first line only), picks the
     * 64-bit app_process when present, and runs the daemon in the foreground so
     * this client can read its stdout/stderr. stderr is merged into stdout.
     */
    private fun buildLaunchScript(shellUid: Boolean): String {
        val inner = buildString {
            append("APK=\$(pm path dev.veradesk.controlled | head -n 1 | cut -d: -f2); ")
            append("if [ -z \"\$APK\" ]; then APK=")
            append(shellQuote(context.applicationInfo.sourceDir))
            append("; fi; ")
            append("APP=app_process; ")
            append("[ -x /system/bin/app_process64 ] && APP=/system/bin/app_process64; ")
            append("[ -x /system/bin/app_process ] || APP=app_process; ")
            append("CLASSPATH=\"\$APK\" \$APP / dev.veradesk.controlled.daemon.RootCaptureDaemon")
            append(" --port ").append(port)
            append(" --token ").append(shellQuote(token))
            append(" 2>&1")
        }
        if (!shellUid) return inner
        return "su 2000 -c " + shellQuote(inner)
    }

    private fun startLogPump(process: Process) {
        logThread?.interrupt()
        logThread = Thread({
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { raw ->
                        val line = raw.trim()
                        if (line.isEmpty()) return@forEach
                        SessionLog.log("daemon", line)
                        runCatching { Log.i("VeradeskDaemon", line) }
                        if (line.contains(dev.veradesk.controlled.daemon.RootCaptureDaemon.UID2000_REQUIRED_MARKER)) {
                            relaunchRequested.set(true)
                            // Unblock the supervisor's read loop so it can relaunch.
                            closeConnection()
                        }
                    }
                }
            }.onFailure {
                SessionLog.log("daemon", "Log pump stopped: ${it.message}")
            }
        }, "veradesk-daemon-log").apply {
            isDaemon = true
            start()
        }
    }

    private fun connectOnce(): Boolean {
        if (socket != null) return true
        val candidate = Socket()
        return try {
            candidate.tcpNoDelay = true
            candidate.connect(InetSocketAddress(InetAddress.getByName(LOOPBACK), port), 1_000)
            candidate.soTimeout = 2_000
            val out = DataOutputStream(BufferedOutputStream(candidate.outputStream))
            out.writeUTF(token)
            out.flush()
            val input = DataInputStream(BufferedInputStream(candidate.inputStream))
            val reply = input.readUTF()
            if (reply != "OK") {
                runCatching { candidate.close() }
                return false
            }
            input.readInt() // protocol version
            candidate.soTimeout = 0
            socket = candidate
            output = out
            pendingInput = input
            true
        } catch (error: Exception) {
            runCatching { candidate.close() }
            false
        }
    }

    @Volatile
    private var pendingInput: DataInputStream? = null

    private fun replayPendingCapture() {
        val params = pendingCapture ?: return
        captureActive = true
        send(JSONObject().put("cmd", "start").put("quality", params.first).put("fps", params.second))
        send(JSONObject().put("cmd", "keyframe"))
    }

    private fun readLoop() {
        val input = pendingInput ?: return
        try {
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val type = input.readByte().toInt()
                val length = input.readInt()
                if (length < 0 || length > 32 * 1024 * 1024) break
                val payload = ByteArray(length)
                input.readFully(payload)
                when (type) {
                    1 -> runCatching { onFrame(Frames.unpackScreen(payload)) }
                    2 -> runCatching { onEvent(JSONObject(String(payload, Charsets.UTF_8))) }
                    3 -> SessionLog.log("daemon", String(payload, Charsets.UTF_8))
                    4 -> Unit
                    5 -> runCatching { onSystemAudio(Frames.unpackAudio(payload)) }
                    6 -> runCatching { onVideo(Frames.unpackVideo(payload)) }
                }
            }
        } catch (error: Exception) {
            if (running.get()) SessionLog.log("daemon", "Reader stopped: ${error.message}")
        } finally {
            connected = false
            captureActive = false
            captureMode = "none"
            closeConnection()
        }
    }

    fun awaitConnected(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (connected) return true
            if (!running.get()) return false
            sleep(50)
        }
        return connected
    }

    fun startSystemAudio(): Boolean = send(JSONObject().put("cmd", "audio_start"))

    fun stopSystemAudio(): Boolean = send(JSONObject().put("cmd", "audio_stop"))

    fun startCapture(quality: Int, fps: Int): Boolean {
        pendingCapture = Pair(quality, fps)
        captureActive = true
        return send(
            JSONObject()
                .put("cmd", "start")
                .put("quality", quality)
                .put("fps", fps)
        ).also { ok ->
            if (!ok) captureActive = false
        }
    }

    fun stopCapture() {
        pendingCapture = null
        captureActive = false
        send(JSONObject().put("cmd", "stop"))
    }

    fun wake() = send(JSONObject().put("cmd", "wake"))

    fun setDisplayPower(on: Boolean) = send(
        JSONObject().put("cmd", "power").put("off", !on)
    )

    fun requestKeyFrame() = send(JSONObject().put("cmd", "keyframe"))

    fun sendMotion(data: JSONObject): Boolean =
        send(JSONObject(data.toString()).put("cmd", "motion"))

    fun sendKey(code: Int): Boolean =
        send(JSONObject().put("cmd", "key").put("code", code))

    fun setCaptureMode(mode: String) {
        captureMode = mode
    }

    private fun send(command: JSONObject): Boolean {
        val stream = output ?: return false
        return try {
            val payload = command.toString().toByteArray(Charsets.UTF_8)
            synchronized(this) {
                stream.writeByte(1)
                stream.writeInt(payload.size)
                stream.write(payload)
                stream.flush()
            }
            true
        } catch (error: Exception) {
            SessionLog.log("daemon", "Send failed: ${error.message}")
            false
        }
    }

    fun stop() {
        running.set(false)
        connected = false
        captureActive = false
        pendingCapture = null
        runCatching { send(JSONObject().put("cmd", "stop")) }
        closeConnection()
        killProcess()
        supervisorThread?.interrupt()
        supervisorThread = null
        logThread?.interrupt()
        logThread = null
        if (RootManager.authorized) {
            runCatching { rootManager.exec(PKILL_COMMAND, 5_000) }
        }
    }

    private fun closeConnection() {
        runCatching { socket?.close() }
        socket = null
        output = null
        pendingInput = null
    }

    private fun killProcess() {
        val current = process ?: return
        process = null
        runCatching { current.destroy() }
        if (RootManager.authorized) {
            runCatching { rootManager.exec(PKILL_COMMAND, 5_000) }
        }
    }

    private fun reservePort(): Int {
        return runCatching {
            ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { it.localPort }
        }.getOrDefault(dev.veradesk.controlled.daemon.RootCaptureDaemon.DEFAULT_PORT)
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val PKILL_COMMAND =
            "pkill -f '[d]ev.veradesk.controlled.daemon.RootCaptureDaemon' 2>/dev/null || true"
    }
}
