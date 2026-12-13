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
            onError = { message -> listener.onError(message) }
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
        try {
            listener.onState(if (params.relay) "Connecting through relay…" else "Connecting…")
            val sock = if (params.relay) {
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
                return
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
            secure.handshake()
            if (closed) {
                runCatching { secure.close() }
                return
            }
            channel = secure
            running = true
            SessionLog.log("host", "Paired with ${secure.peer.name} (${secure.peer.fingerprintHex.take(16)}…)")
            listener.onConnected(secure.peer)
            listener.onState("Connected")

            readerThread = Thread({ readLoop(secure) }, "veradesk-reader").also { it.start() }
        } catch (error: Exception) {
            SessionLog.log("host", "Connection failed: ${error.message}")
            running = false
            closeSocket()
            if (!closed) {
                listener.onError(error.message ?: "Connection failed")
                listener.onClosed(error.message ?: "Connection failed")
            }
        }
    }

    private fun readLoop(secure: SecureChannel) {
        try {
            while (running) {
                val frame = secure.receive()
                when (frame.type) {
                    WireType.JSON -> handleJson(frame.payload)
                    WireType.SCREEN -> queueScreen(Frames.unpackScreen(frame.payload))
                    WireType.CAMERA -> {
                        val camera = Frames.unpackCamera(frame.payload)
                        val bitmap = decode(camera.jpeg) ?: continue
                        listener.onCamera(bitmap, camera.facing)
                    }
                    WireType.VIDEO -> videoDecoder.onVideo(Frames.unpackVideo(frame.payload))
                    WireType.AUDIO -> listener.onAudio(Frames.unpackAudio(frame.payload))
                    WireType.SYSTEM_AUDIO -> listener.onSystemAudio(Frames.unpackAudio(frame.payload))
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

    fun startScreen(quality: Int = 55, maxFps: Int = 24) = send(
        Frames.command(
            Cmd.SCREEN_START,
            JSONObject().put("quality", quality).put("maxFps", maxFps)
        )
    )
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
    fun wake() = send(Frames.command(Cmd.WAKE_DEVICE))
    fun setDisplayPower(on: Boolean) = send(
        Frames.command(Cmd.SET_DISPLAY_POWER, JSONObject().put("on", on))
    )
    fun requestKeyframe() = send(Frames.command(Cmd.REQUEST_KEYFRAME))
    fun forceCompatCapture() = send(Frames.command(Cmd.SCREEN_COMPAT))
    fun ping() = send(Frames.command(Cmd.PING))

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
