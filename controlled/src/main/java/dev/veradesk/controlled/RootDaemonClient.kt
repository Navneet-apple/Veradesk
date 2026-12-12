package dev.veradesk.controlled

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.Frames
import dev.veradesk.core.ScreenFrame
import dev.veradesk.core.SessionLog
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App-process client for [dev.veradesk.controlled.daemon.RootCaptureDaemon].
 *
 * AgentService launches the root daemon through `su` and talks to it over the
 * abstract Unix socket `@veradesk_daemon`. The daemon authenticates with a
 * random per-launch token; frames and events are relayed to the encrypted host
 * session by the same callbacks used by the MediaProjection fallback.
 */
class RootDaemonClient(
    private val context: Context,
    private val rootManager: RootManager,
    private val onFrame: (ScreenFrame) -> Unit,
    private val onEvent: (JSONObject) -> Unit,
    private val onSystemAudio: (AudioFrame) -> Unit,
    private val onFailure: (String) -> Unit
) {

    private val random = SecureRandom()
    private var token: String = ""
    private var apkPath: String = ""
    private val running = AtomicBoolean(false)
    private var socket: LocalSocket? = null
    private var output: DataOutputStream? = null
    private var readerThread: Thread? = null
    private var connectThread: Thread? = null

    @Volatile
    var connected: Boolean = false
        private set

    @Volatile
    var captureActive: Boolean = false
        private set

    @Volatile
    var captureMode: String = "none"
        private set

    /** Launches the daemon process and connects to its socket. */
    fun start(): Boolean {
        if (running.get()) return connected
        if (!RootManager.authorized) {
            onFailure("Root is not granted; privileged capture is unavailable")
            return false
        }
        token = newToken()
        apkPath = runCatching { context.applicationInfo.sourceDir }.getOrDefault("")
        if (apkPath.isBlank()) {
            onFailure("Unable to resolve the Veradesk APK path")
            return false
        }
        val launch = buildString {
            append("pkill -f '[d]ev.veradesk.controlled.daemon.RootCaptureDaemon' 2>/dev/null || true; ")
            append("CLASSPATH=").append(shellQuote(apkPath))
            append(" app_process / dev.veradesk.controlled.daemon.RootCaptureDaemon")
            append(" --socket ").append(dev.veradesk.controlled.daemon.RootCaptureDaemon.SOCKET_NAME)
            append(" --token ").append(shellQuote(token))
            append(" >/dev/null 2>&1 &")
        }
        val result = rootManager.exec(launch, 15_000)
        if (result.exitCode != 0 && !result.output.contains("app_process")) {
            SessionLog.log("daemon", "Launch command returned ${result.exitCode}: ${result.output.take(160)}")
        }
        running.set(true)
        connectThread = Thread({
            try {
                connectWithRetry()
            } catch (error: Exception) {
                if (running.get()) {
                    connected = false
                    SessionLog.log(
                        "daemon",
                        "Connect thread stopped: ${error.message ?: error.javaClass.simpleName}"
                    )
                    onFailure("Root capture daemon connection failed")
                }
            }
        }, "veradesk-daemon-connect").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun connectWithRetry() {
        var attempts = 0
        while (running.get() && attempts < 30) {
            attempts++
            if (connectOnce()) {
                connected = true
                SessionLog.log("daemon", "Connected to privileged capture daemon")
                readLoop()
                return
            }
            if (!running.get()) break
            try {
                Thread.sleep(250)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        if (running.get()) {
            connected = false
            onFailure("Root capture daemon did not become ready")
        }
    }

    private fun connectOnce(): Boolean {
        val candidate = LocalSocket()
        return try {
            candidate.connect(
                LocalSocketAddress(
                    dev.veradesk.controlled.daemon.RootCaptureDaemon.SOCKET_NAME,
                    LocalSocketAddress.Namespace.ABSTRACT
                )
            )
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
            // Wrap the already-created input stream for the reader thread.
            pendingInput = input
            true
        } catch (error: Exception) {
            runCatching { candidate.close() }
            false
        }
    }

    @Volatile
    private var pendingInput: DataInputStream? = null

    private fun readLoop() {
        val input = pendingInput ?: return
        try {
            while (running.get()) {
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
                }
            }
        } catch (error: Exception) {
            if (running.get()) SessionLog.log("daemon", "Reader stopped: ${error.message}")
        } finally {
            connected = false
            captureActive = false
            captureMode = "none"
            if (running.get()) onFailure("Root capture daemon disconnected")
        }
    }

    fun awaitConnected(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (connected) return true
            if (!running.get()) return false
            try {
                Thread.sleep(50)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return connected
            }
        }
        return connected
    }

    fun startSystemAudio(): Boolean = send(JSONObject().put("cmd", "audio_start"))

    fun stopSystemAudio(): Boolean = send(JSONObject().put("cmd", "audio_stop"))

    fun startCapture(quality: Int, fps: Int): Boolean {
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
        runCatching { send(JSONObject().put("cmd", "stop")) }
        runCatching { socket?.close() }
        socket = null
        output = null
        readerThread = null
        connectThread?.interrupt()
        connectThread = null
        if (RootManager.authorized) {
            runCatching {
                rootManager.exec(
                    "pkill -f '[d]ev.veradesk.controlled.daemon.RootCaptureDaemon' 2>/dev/null || true",
                    5_000
                )
            }
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"
}
