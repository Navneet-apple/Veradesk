package dev.veradesk.host

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.Cmd
import dev.veradesk.core.Frames
import dev.veradesk.core.Identity
import dev.veradesk.core.Kind
import dev.veradesk.core.PairingStore
import dev.veradesk.core.PeerInfo
import dev.veradesk.core.Relay
import dev.veradesk.core.Role
import dev.veradesk.core.ScreenFrame
import dev.veradesk.core.SecureChannel
import dev.veradesk.core.SessionLog
import dev.veradesk.core.WireType
import org.json.JSONObject
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors

class HostClient(
    private val context: Context,
    private val params: Params,
    private val identity: Identity,
    private val pairingStore: PairingStore,
    private val listener: Listener
) {

    data class Params(
        val relay: Boolean,
        val host: String,
        val port: Int,
        val relayHost: String,
        val relayPort: Int,
        val room: String,
        val code: String
    )

    interface Listener {
        fun onState(message: String)
        fun onConnected(peer: PeerInfo)
        fun onScreen(bitmap: Bitmap, deviceWidth: Int, deviceHeight: Int)
        fun onCamera(bitmap: Bitmap, facing: String)
        fun onAudio(frame: AudioFrame)
        fun onSystemAudio(frame: AudioFrame)
        fun onTraffic(type: Byte, bytes: Int) {}
        fun onEvent(name: String, data: JSONObject)
        fun onError(message: String)
        fun onClosed(reason: String)
    }

    @Volatile
    private var channel: SecureChannel? = null

    @Volatile
    private var running = false

    @Volatile
    private var closed = false

    @Volatile
    private var socket: Socket? = null

    private var readerThread: Thread? = null
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "veradesk-writer").apply { isDaemon = true }
    }

    private val screenQueue = ArrayBlockingQueue<ScreenFrame>(1)

    @Volatile
    private var screenDecoderThread: Thread? = null

    private val videoDecoder by lazy {
        VideoDecoder(
            onFrame = { bitmap, deviceWidth, deviceHeight ->
                listener.onScreen(bitmap, deviceWidth, deviceHeight)
            },
            onError = { message -> listener.onError(message) },
            onNeedKeyframe = { if (running) requestKeyframe() }
        )
    }

    val isConnected: Boolean
        get() = channel?.established == true && running

    fun connect() {
        closed = false
        Thread({ doConnect() }, "veradesk-connect").start()
    }

    private fun doConnect() {
        if (closed) return
        val relayAvailable = params.relayHost.isNotBlank() && params.room.length >= 4
        val directAvailable = params.host.isNotBlank()
        val attempts = ArrayList<Boolean>()
        if (params.relay) {
            if (relayAvailable) attempts.add(true)
            if (directAvailable) attempts.add(false)
        } else {
            if (directAvailable) attempts.add(false)
            if (relayAvailable) attempts.add(true)
        }
        if (attempts.isEmpty()) {
            listener.onError("Enter a device address, or a relay host and connection ID")
            listener.onClosed("No connection route")
            return
        }

        var lastError: Exception? = null
        for ((index, useRelay) in attempts.withIndex()) {
            if (closed) return
            if (index > 0) {
                listener.onState(
                    if (useRelay) "Direct connection failed; trying the relay…"
                    else "Relay failed; trying the local network…"
                )
            } else {
                listener.onState(if (useRelay) "Connecting through relay…" else "Connecting…")
            }
            try {
                if (connectOnce(useRelay)) return
                lastError = IllegalStateException("Connection closed during setup")
            } catch (error: Exception) {
                lastError = error
                SessionLog.log(
                    "host",
                    "${if (useRelay) "Relay" else "Direct"} connection failed: ${error.message}"
                )
                running = false
                closeSocket()
            }
        }
        if (!closed) {
            val message = lastError?.message ?: "Connection failed"
            listener.onError(message)
            listener.onClosed(message)
        }
    }

    private fun connectOnce(useRelay: Boolean): Boolean {
        val sock = if (useRelay) {
            Relay.connect(
                params.relayHost,
                params.relayPort,
                params.room,
                Role.HOST,
                params.code
            )
        } else {
            Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(params.host, params.port), 12_000)
            }
        }
        sock.tcpNoDelay = true
        if (closed) {
            runCatching { sock.close() }
            return false
        }
        socket = sock

        listener.onState("Authenticating secure channel…")
        val secure = SecureChannel(
            socket = sock,
            role = Role.HOST,
            identity = identity,
            deviceName = Build.MODEL,
            pairingCode = params.code,
            pinStore = pairingStore
        )
        try {
            secure.handshake()
        } catch (error: Exception) {
            runCatching { secure.close() }
            throw error
        }
        if (closed) {
            runCatching { secure.close() }
            return false
        }
        channel = secure
        running = true
        SessionLog.log(
            "host",
            "Paired with ${secure.peer.name} (${secure.peer.fingerprintHex.take(16)}…) via " +
                (if (useRelay) "relay" else "LAN")
        )
        listener.onConnected(secure.peer)
        listener.onState("Connected")

        readerThread = Thread({ readLoop(secure) }, "veradesk-reader").also { it.start() }
        return true
    }

    private fun readLoop(secure: SecureChannel) {
        try {
            while (running) {
                val frame = secure.receive()
                when (frame.type) {
                    WireType.JSON -> handleJson(frame.payload)
                    WireType.SCREEN -> {
                        listener.onTraffic(frame.type, frame.payload.size)
                        queueScreen(Frames.unpackScreen(frame.payload))
                    }
                    WireType.CAMERA -> {
                        listener.onTraffic(frame.type, frame.payload.size)
                        val camera = Frames.unpackCamera(frame.payload)
                        val bitmap = decode(camera.jpeg) ?: continue
                        listener.onCamera(bitmap, camera.facing)
                    }
                    WireType.VIDEO -> {
                        listener.onTraffic(frame.type, frame.payload.size)
                        videoDecoder.onVideo(Frames.unpackVideo(frame.payload))
                    }
                    WireType.AUDIO -> {
                        listener.onTraffic(frame.type, frame.payload.size)
                        listener.onAudio(Frames.unpackAudio(frame.payload))
                    }
                    WireType.SYSTEM_AUDIO -> {
                        listener.onTraffic(frame.type, frame.payload.size)
                        listener.onSystemAudio(Frames.unpackAudio(frame.payload))
                    }
                }
            }
        } catch (eof: EOFException) {
            if (running) listener.onClosed("Controlled device closed the session")
        } catch (error: Exception) {
            if (running) {
                SessionLog.log("host", "Session error: ${error.message}")
                listener.onError(error.message ?: "Session error")
            }
        } finally {
            val wasRunning = running
            running = false
            channel?.close()
            closeSocket()
            runCatching { videoDecoder.release() }
            stopScreenDecoder()
            if (wasRunning) listener.onClosed("Session ended")
        }
    }

    private fun handleJson(payload: ByteArray) {
        val message = runCatching { Frames.parse(payload) }.getOrNull() ?: return
        val kind = message.optString("kind")
        val name = message.optString("name")
        val data = message.optJSONObject("data") ?: JSONObject()
        if (kind == Kind.ERR || name == "error") {
            val text = data.optString("message", "Remote error")
            SessionLog.log("host", "Remote error: $text")
            listener.onError(text)
            return
        }
        if (name == "pong") {
            val sent = data.optLong("time", 0L)
            if (sent > 0L) {
                data.put("rtt", (System.currentTimeMillis() - sent).coerceAtLeast(0L))
            }
        }
        listener.onEvent(name, data)
    }

    private fun queueScreen(frame: ScreenFrame) {
        startScreenDecoder()
        screenQueue.poll()
        screenQueue.offer(frame)
    }

    private fun startScreenDecoder() {
        if (screenDecoderThread != null) return
        screenDecoderThread = Thread({
            while (running) {
                val frame = try {
                    screenQueue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (!running) break
                val bitmap = decode(frame.jpeg) ?: continue
                if (running) listener.onScreen(bitmap, frame.deviceWidth, frame.deviceHeight)
            }
        }, "veradesk-screen-decode").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopScreenDecoder() {
        screenDecoderThread?.interrupt()
        screenDecoderThread = null
        screenQueue.clear()
    }

    private var decodeFailureLogged = false

    private fun decode(bytes: ByteArray): Bitmap? {
        val bitmap = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
            .onFailure { SessionLog.log("host", "Frame decode error: ${it.message}") }
            .getOrNull()
        if (bitmap == null && !decodeFailureLogged) {
            decodeFailureLogged = true
            SessionLog.log("host", "Unable to decode a ${bytes.size}-byte frame")
        }
        return bitmap
    }

    fun startScreen(
        quality: Int = 55,
        maxFps: Int = 24,
        bitrateKbps: Int = 4_000,
        scalePercent: Int = 100
    ) = send(Frames.command(Cmd.SCREEN_START, screenOptions(quality, maxFps, bitrateKbps, scalePercent)))

    fun configureScreen(
        quality: Int,
        maxFps: Int,
        bitrateKbps: Int,
        scalePercent: Int
    ) = send(Frames.command(Cmd.SCREEN_CONFIG, screenOptions(quality, maxFps, bitrateKbps, scalePercent)))

    private fun screenOptions(
        quality: Int,
        maxFps: Int,
        bitrateKbps: Int,
        scalePercent: Int
    ): JSONObject = JSONObject()
        .put("quality", quality.coerceIn(20, 95))
        .put("maxFps", maxFps.coerceIn(1, 30))
        .put("bitrate", bitrateKbps.coerceIn(300, 20_000))
        .put("scale", scalePercent.coerceIn(25, 100))

    fun stopScreen() = send(Frames.command(Cmd.SCREEN_STOP))
    fun setSystemAudio(enabled: Boolean) = send(
        Frames.command(if (enabled) Cmd.SCREEN_AUDIO_START else Cmd.SCREEN_AUDIO_STOP)
    )
    fun startCamera(facing: String) = send(Frames.command(Cmd.CAMERA_START, JSONObject().put("facing", facing)))
    fun stopCamera() = send(Frames.command(Cmd.CAMERA_STOP))
    fun startMic() = send(Frames.command(Cmd.MIC_START))
    fun stopMic() = send(Frames.command(Cmd.MIC_STOP))
    fun tap(x: Int, y: Int) = send(Frames.command(Cmd.INPUT_TAP, JSONObject().put("x", x).put("y", y)))
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, duration: Int) = send(
        Frames.command(
            Cmd.INPUT_SWIPE,
            JSONObject().put("x1", x1).put("y1", y1).put("x2", x2).put("y2", y2)
                .put("duration", duration)
        )
    )
    fun text(value: String) = send(Frames.command(Cmd.INPUT_TEXT, JSONObject().put("text", value)))
    fun key(code: Int) = send(Frames.command(Cmd.INPUT_KEY, JSONObject().put("code", code)))
    fun getInfo() = send(Frames.command(Cmd.INFO_GET))
    fun getApps() = send(Frames.command(Cmd.APPS_GET))
    fun listFiles(path: String) = send(Frames.command(Cmd.FILES_LIST, JSONObject().put("path", path)))
    fun getFile(path: String) = send(Frames.command(Cmd.FILE_GET, JSONObject().put("path", path)))
    fun getNotifications() = send(Frames.command(Cmd.NOTIFICATIONS_GET))
    fun getClipboard() = send(Frames.command(Cmd.CLIPBOARD_GET))
    fun setClipboard(value: String) = send(Frames.command(Cmd.CLIPBOARD_SET, JSONObject().put("text", value)))
    fun system(action: String) = send(Frames.command(Cmd.SYSTEM, JSONObject().put("action", action)))
    fun terminalOpen(cols: Int = 120, rows: Int = 40) = send(
        Frames.command(Cmd.TERMINAL_OPEN, JSONObject().put("cols", cols).put("rows", rows))
    )
    fun terminalInput(text: String) = send(
        Frames.command(Cmd.TERMINAL_INPUT, JSONObject().put("text", text))
    )
    fun terminalResize(cols: Int, rows: Int) = send(
        Frames.command(Cmd.TERMINAL_RESIZE, JSONObject().put("cols", cols).put("rows", rows))
    )
    fun terminalClose() = send(Frames.command(Cmd.TERMINAL_CLOSE))
    fun wake() = send(Frames.command(Cmd.WAKE_DEVICE))
    fun setDisplayPower(on: Boolean) = send(
        Frames.command(Cmd.SET_DISPLAY_POWER, JSONObject().put("on", on))
    )
    fun requestKeyframe() = send(Frames.command(Cmd.REQUEST_KEYFRAME))
    fun forceCompatCapture() = send(Frames.command(Cmd.SCREEN_COMPAT))
    fun ping() = send(
        Frames.command(Cmd.PING, JSONObject().put("time", System.currentTimeMillis()))
    )

    private fun send(payload: ByteArray) {
        if (closed) return
        val current = channel
        if (current == null || !current.established) {
            listener.onError("Not connected")
            return
        }
        runCatching {
            writer.execute {
                runCatching { current.sendJson(payload) }
                    .onFailure { listener.onError(it.message ?: "Send failed") }
            }
        }.onFailure { listener.onError(it.message ?: "Send failed") }
    }

    fun disconnect() {
        if (running) runCatching { channel?.sendJson(Frames.command(Cmd.DISCONNECT)) }
        close()
    }

    fun close() {
        closed = true
        running = false
        channel?.close()
        closeSocket()
        readerThread?.interrupt()
        writer.shutdownNow()
        runCatching { videoDecoder.release() }
        stopScreenDecoder()
    }

    private fun closeSocket() {
        runCatching { socket?.close() }
        socket = null
    }
}
