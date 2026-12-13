package dev.veradesk.controlled.daemon

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.Frames
import dev.veradesk.core.ScreenFrame
import dev.veradesk.core.VideoFrame
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Privileged capture/input daemon launched through `app_process` with the APK on
 * the classpath:
 *
 * ```
 * APK=$(pm path dev.veradesk.controlled | head -n 1 | cut -d: -f2)
 * CLASSPATH=$APK app_process64 / dev.veradesk.controlled.daemon.RootCaptureDaemon \
 *   --port 45873 --token <token>
 * ```
 *
 * SELinux prevents `untrusted_app` processes from connecting to a root-owned
 * abstract `LocalSocket`, so the daemon listens on loopback TCP
 * (`127.0.0.1:<port>`) and authenticates every connection with the random
 * per-launch `--token` supplied by [dev.veradesk.controlled.RootDaemonClient].
 * The client captures this process's stdout/stderr and forwards every line to
 * the live Logs tab and logcat, so startup crashes are never silent.
 *
 * The virtual display renders into a MediaCodec `video/avc` input surface. The
 * encoder is configured to emit SPS/PPS immediately and a sync frame whenever a
 * host connects or wakes the device, so the host can decode without consent.
 *
 * It owns a secure mirroring virtual display so the lock screen and FLAG_SECURE
 * windows render instead of black frames, injects MotionEvent/KeyEvent objects
 * in-process (no per-event `su`), keeps the encoder alive with a partial wake
 * lock, and can switch the physical panel off while the capture continues.
 */
object RootCaptureDaemon {

    const val LOOPBACK = "127.0.0.1"
    const val DEFAULT_PORT = 45873
    internal const val PROTOCOL_VERSION = 2

    /** Diagnostic marker when display creation is denied; capture falls back to screencap. */
    internal const val UID2000_REQUIRED_MARKER = "VERADESK_UID2000_REQUIRED"

    /** Fake application context so shell-UID launches report a useful package. */
    @Volatile
    internal var appContext: Context? = null

    internal const val SHELL_UID = 2000

    @JvmStatic
    fun main(args: Array<String>) {
        var port = DEFAULT_PORT
        var token = ""
        var index = 0
        while (index < args.size) {
            when (args[index]) {
                "--port" -> port = args.getOrNull(++index)?.toIntOrNull() ?: port
                "--socket" -> Unit // legacy argument; loopback TCP replaced LocalSocket
                "--token" -> token = args.getOrNull(++index).orEmpty()
            }
            index++
        }
        if (token.isBlank()) {
            log("Refusing to start without a session token")
            return
        }
        initializeFramework()
        val uid = Process.myUid()
        val packageName = if (uid == SHELL_UID) "com.android.shell" else "dev.veradesk.controlled"
        appContext = FakeContext(RootCaptureDaemon::class.java.classLoader, packageName)
        log("Starting daemon uid=$uid sdk=${Build.VERSION.SDK_INT} opPackage=$packageName")
        val server = DaemonServer(port, token)
        runCatching { server.serve() }
            .onFailure { log("Daemon stopped: ${it.stackTraceToString()}") }
    }

    /**
     * Initializes just enough of the Android runtime for framework services to
     * be usable from app_process. Both calls are guarded because a few ROMs
     * initialize the main looper differently, and `systemMain()` throws on some
     * builds when called twice.
     */
    private fun initializeFramework() {
        runCatching { Looper.prepareMainLooper() }
            .onFailure { log("Looper.prepareMainLooper failed: ${it.message}") }
        runCatching {
            val activityThread = Class.forName("android.app.ActivityThread")
            val main = activityThread.getMethod("systemMain").invoke(null)
            val systemContext = runCatching {
                activityThread.getMethod("getSystemContext").invoke(main)
            }.getOrNull()
            log(
                "ActivityThread.systemMain ready" +
                    if (systemContext != null) " (systemContext available)" else ""
            )
        }.onFailure {
            log("ActivityThread.systemMain skipped: ${it.message ?: it.javaClass.simpleName}")
        }
    }

    internal fun log(message: String) {
        val line = "[veradesk-daemon] $message"
        System.err.println(line)
        System.err.flush()
        runCatching { android.util.Log.i("VeradeskDaemon", message) }
    }
}

/**
 * Minimal context for shell-UID launches. `getOpPackageName()` is what the
 * framework checks when an app_process client talks to system services.
 */
internal class FakeContext(
    classLoader: ClassLoader?,
    private val opPackage: String
) : ContextWrapper(null) {
    init {
        // ContextWrapper has no getClassLoader override; nothing else is needed.
        @Suppress("UNUSED_VARIABLE")
        val ignored = classLoader
    }

    override fun getOpPackageName(): String = opPackage
    override fun getPackageName(): String = opPackage
    override fun getApplicationInfo(): android.content.pm.ApplicationInfo =
        android.content.pm.ApplicationInfo().apply {
            packageName = opPackage
            uid = Process.myUid()
        }
}

/** Loopback TCP server, one authenticated client at a time. */
private class DaemonServer(
    private val port: Int,
    private val token: String
) {
    private val running = AtomicBoolean(true)

    fun serve() {
        val address = InetAddress.getByName(RootCaptureDaemon.LOOPBACK)
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(address, port), 8)
        }
        RootCaptureDaemon.log("Listening on ${RootCaptureDaemon.LOOPBACK}:$port")
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (error: Exception) {
                if (running.get()) RootCaptureDaemon.log("accept failed: ${error.message}")
                break
            }
            runCatching { handle(client) }
                .onFailure { RootCaptureDaemon.log("client error: ${it.stackTraceToString()}") }
            runCatching { client.close() }
        }
        runCatching { server.close() }
    }

    private fun handle(client: Socket) {
        val input = DataInputStream(BufferedInputStream(client.inputStream))
        val output = DataOutputStream(BufferedOutputStream(client.outputStream))

        runCatching { client.soTimeout = 5_000 }
        val presented = input.readUTF()
        if (presented != token) {
            output.writeUTF("DENY")
            output.flush()
            RootCaptureDaemon.log("Rejected client with invalid token")
            return
        }
        output.writeUTF("OK")
        output.writeInt(RootCaptureDaemon.PROTOCOL_VERSION)
        output.flush()
        runCatching { client.soTimeout = 0 }
        RootCaptureDaemon.log("Authenticated ControlService client from ${client.remoteSocketAddress}")

        val connection = DaemonConnection(output)
        val capture = DaemonCapture(connection)
        try {
            while (running.get()) {
                val type = input.readByte().toInt()
                val length = input.readInt()
                if (length < 0 || length > 1 shl 20) break
                val payload = ByteArray(length)
                input.readFully(payload)
                if (type == DaemonConnection.IN_COMMAND) {
                    val command = runCatching { JSONObject(String(payload, Charsets.UTF_8)) }.getOrNull()
                    if (command != null) dispatch(command, capture, connection)
                }
            }
        } catch (_: Exception) {
            // Connection closed by the agent or the daemon is shutting down.
        } finally {
            capture.shutdown()
        }
    }

    private fun dispatch(command: JSONObject, capture: DaemonCapture, connection: DaemonConnection) {
        when (command.optString("cmd")) {
            "start" -> {
                capture.start(
                    quality = command.optInt("quality", 55),
                    maxFps = command.optInt("fps", 24),
                    bitrateKbps = command.optInt("bitrate", 4_000),
                    scalePercent = command.optInt("scale", 100)
                )
                // A newly connected host needs SPS/PPS and a decodable key frame.
                capture.requestKeyFrame()
            }
            "stop" -> capture.stop()
            "audio_start" -> connection.result(
                command.optString("id"),
                JSONObject().put("ok", capture.startSystemAudio())
            )
            "audio_stop" -> {
                capture.stopSystemAudio()
                connection.event(JSONObject().put("event", "audio").put("on", false))
            }
            "wake" -> {
                capture.wake()
                connection.event(JSONObject().put("event", "awake"))
            }
            "power" -> {
                val off = command.optBoolean("off", false)
                val ok = capture.setDisplayPower(!off)
                connection.event(JSONObject().put("event", "display_power").put("on", !off).put("ok", ok))
            }
            "keyframe" -> capture.requestKeyFrame()
            "compat" -> capture.forceScreencap()
            "motion" -> capture.injectMotion(command)
            "key" -> capture.injectKey(command.optInt("code"))
            "clipboard_get" -> connection.result(
                command.optString("id"),
                JSONObject().put("text", capture.readClipboard())
            )
            "clipboard_set" -> connection.result(
                command.optString("id"),
                JSONObject().put("ok", capture.writeClipboard(command.optString("text")))
            )
            "info" -> connection.result(
                command.optString("id"),
                JSONObject()
                    .put("root", true)
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("capture", capture.captureMode)
            )
            else -> connection.log("Unknown daemon command")
        }
    }
}

/** Output channel back to ControlService. */
private class DaemonConnection(private val output: DataOutputStream) {

    fun screenFrame(frame: ScreenFrame) = send(OUT_SCREEN, Frames.screen(frame))

    fun videoFrame(frame: VideoFrame) = send(OUT_VIDEO, Frames.video(frame))

    fun event(data: JSONObject) = send(OUT_EVENT, data.toString().toByteArray(Charsets.UTF_8))

    fun systemAudio(payload: ByteArray) = send(OUT_AUDIO, payload)

    fun log(message: String) {
        RootCaptureDaemon.log(message)
        runCatching { send(OUT_LOG, message.toByteArray(Charsets.UTF_8)) }
    }

    fun result(id: String, data: JSONObject) {
        runCatching { send(OUT_RESULT, JSONObject(data.toString()).put("id", id).toString().toByteArray()) }
    }

    @Synchronized
    private fun send(type: Int, payload: ByteArray) {
        output.writeByte(type)
        output.writeInt(payload.size)
        output.write(payload)
        output.flush()
    }

    companion object {
        const val IN_COMMAND = 1
        const val OUT_SCREEN = 1
        const val OUT_EVENT = 2
        const val OUT_LOG = 3
        const val OUT_RESULT = 4
        const val OUT_AUDIO = 5
        const val OUT_VIDEO = 6
    }
}

/**
 * Capture engine. Prefers a privileged secure virtual display rendered into a
 * MediaCodec H.264 input surface and degrades to root `screencap` (JPEG) when a
 * ROM removes the hidden APIs. Both paths keep the physical panel controllable
 * and never require MediaProjection consent.
 */
private class DaemonCapture(private val connection: DaemonConnection) {

    @Volatile
    var captureMode: String = "idle"
        private set

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var encoder: H264Encoder? = null
    private var displayHandle: DaemonDisplay.DisplayHandle? = null
    private var quality = 55
    private var maxFps = 24
    private var bitrateKbps = 4_000
    private var scalePercent = 100
    @Volatile
    private var keyFrameRequested = false
    private var screenWidth = 1080
    private var screenHeight = 2400
    private var captureWidth = 900
    private var captureHeight = 2000

    /**
     * Incremented every time the capture pipeline is (re)started or torn down.
     * Loops and encoder callbacks from an older generation immediately stop so
     * a rapid reconfigure cannot leave two capture loops fighting over the
     * display and encoder.
     */
    @Volatile
    private var captureGeneration = 0

    private fun isCurrent(generation: Int): Boolean =
        running.get() && generation == captureGeneration

    private var lastFrameAt = 0L
    private var lastWidth = 0
    private var lastHeight = 0
    private var startedAt = 0L

    /** Number of non-config H.264 access units emitted since [start]. */
    @Volatile
    private var encodedFrames = 0

    /** True once the encoder path was abandoned for the screencap pipeline. */
    @Volatile
    private var switchedToScreencap = false

    /** Set by the host to force the always-works `screencap` pipeline. */
    @Volatile
    private var compatRequested = false

    /** Consecutive screencap failures, used to log once instead of per frame. */
    private var screencapFailures = 0

    /** Set when the ROM's screencap cannot emit raw RGBA and needs PNG. */
    @Volatile
    private var rawScreencapUnsupported = false

    /** Largest encoded chunk seen since [start], used to detect black frames. */
    @Volatile
    private var largestEncodedChunk = 0

    private val input = DaemonInput()
    private val display = DaemonDisplay()
    private val audio = DaemonAudio { payload -> connection.systemAudio(payload) }

    @Synchronized
    fun start(
        quality: Int,
        maxFps: Int,
        bitrateKbps: Int = 4_000,
        scalePercent: Int = 100
    ) {
        val nextQuality = quality.coerceIn(20, 95)
        val nextFps = maxFps.coerceIn(1, 30)
        val nextBitrate = bitrateKbps.coerceIn(300, 20_000)
        val nextScale = scalePercent.coerceIn(25, 100)
        if (running.get()) {
            val sameSettings = this.quality == nextQuality &&
                this.maxFps == nextFps &&
                this.bitrateKbps == nextBitrate &&
                this.scalePercent == nextScale
            if (sameSettings && (switchedToScreencap || !compatRequested)) {
                // Hosts retry screen_start until the first frame arrives. Never
                // tear down a healthy pipeline for an identical request; just
                // refresh the decoder with SPS/PPS and a sync frame.
                if (!switchedToScreencap) {
                    requestKeyFrame()
                } else {
                    connection.log("Capture already running (screencap); retry ignored")
                }
                return
            }
            teardownCaptureOnly()
        }
        this.quality = nextQuality
        this.maxFps = nextFps
        this.bitrateKbps = nextBitrate
        this.scalePercent = nextScale
        startedAt = SystemClock.elapsedRealtime()
        encodedFrames = 0
        switchedToScreencap = false
        compatRequested = false
        screencapFailures = 0
        largestEncodedChunk = 0
        readScreenSize()
        scaleCaptureSize()
        val generation = ++captureGeneration
        // Mark the generation live before the encoder's drain thread starts so
        // its initial SPS/PPS + IDR are not discarded by the generation guard.
        running.set(true)

        val h264 = runCatching {
            H264Encoder(captureWidth, captureHeight, this.maxFps, this.bitrateKbps) { data, keyFrame, config ->
                if (!isCurrent(generation)) return@H264Encoder
                if (!config) {
                    encodedFrames++
                    if (data.size > largestEncodedChunk) largestEncodedChunk = data.size
                    lastFrameAt = SystemClock.elapsedRealtime()
                }
                connection.videoFrame(
                    VideoFrame(
                        deviceWidth = screenWidth,
                        deviceHeight = screenHeight,
                        width = captureWidth,
                        height = captureHeight,
                        keyframe = keyFrame,
                        config = config,
                        data = data
                    )
                )
                if (!config && (lastWidth != screenWidth || lastHeight != screenHeight)) {
                    lastWidth = screenWidth
                    lastHeight = screenHeight
                    connection.event(
                        JSONObject()
                            .put("event", "resize")
                            .put("width", screenWidth)
                            .put("height", screenHeight)
                    )
                }
            }
        }.onFailure {
            connection.log("MediaCodec H.264 encoder unavailable: ${it.stackTraceToString()}")
        }.getOrNull()

        var created = false
        if (h264 != null) {
            val handle = openSecureVirtualDisplay(h264.inputSurface)
            if (handle != null) {
                encoder = h264
                displayHandle = handle
                h264.startDraining()
                created = true
                captureMode = "root-virtual-display"
                connection.log("Root H.264 virtual display ready (${captureWidth}x$captureHeight)")
            } else {
                h264.release()
            }
        }

        if (!created) {
            captureMode = "root-screencap"
            switchedToScreencap = true
            connection.log("Falling back to root screencap pipeline")
        }

        thread = Thread({ captureLoop(created, generation) }, "veradesk-root-capture").apply {
            isDaemon = true
            start()
        }
        connection.event(
            JSONObject()
                .put("event", "capture_mode")
                .put("mode", captureMode)
                .put("width", screenWidth)
                .put("height", screenHeight)
        )
    }

    private fun readScreenSize() {
        val (width, height) = display.screenSize()
        if (width > 0 && height > 0) {
            screenWidth = width
            screenHeight = height
        }
    }

    private fun targetLongEdge(): Int =
        (CAPTURE_LONG_EDGE * (scalePercent / 100f)).toInt().coerceAtLeast(240)

    private fun scaleCaptureSize() {
        val longEdge = max(screenWidth, screenHeight)
        val target = targetLongEdge()
        val scale = if (longEdge > target) target.toFloat() / longEdge else 1f
        captureWidth = (screenWidth * scale).toInt().coerceAtLeast(2)
        captureHeight = (screenHeight * scale).toInt().coerceAtLeast(2)
        // MediaCodec requires even dimensions for many codecs.
        if (captureWidth % 2 != 0) captureWidth--
        if (captureHeight % 2 != 0) captureHeight--
    }

    private fun openSecureVirtualDisplay(surface: Surface): DaemonDisplay.DisplayHandle? {
        return runCatching {
            DaemonDisplay.createCaptureDisplay(
                surface,
                "veradesk",
                captureWidth,
                captureHeight,
                screenWidth,
                screenHeight,
                display.density()
            )
        }.onFailure { connection.log("Virtual display setup failed: ${it.stackTraceToString()}") }
            .getOrNull()
    }

    private fun captureLoop(useEncoder: Boolean, generation: Int) {
        if (useEncoder) {
            // Many ROMs accept a display token but never mirror frames into it
            // (Secure displays, changed SurfaceControl transactions, etc.).
            // Watch for the first encoded frame and fall back to `screencap`
            // instead of leaving the host with a permanently black screen.
            val deadline = startedAt + ENCODER_START_TIMEOUT_MS
            while (isCurrent(generation) && encodedFrames == 0 && !compatRequested &&
                SystemClock.elapsedRealtime() < deadline
            ) {
                SystemClock.sleep(100)
            }
            if (isCurrent(generation) && (encodedFrames == 0 || compatRequested)) {
                fallbackToScreencap(
                    if (compatRequested) {
                        "Host requested compatibility capture; using root screencap pipeline"
                    } else {
                        "No H.264 frames after ${ENCODER_START_TIMEOUT_MS}ms; " +
                            "switching to root screencap pipeline"
                    },
                    generation
                )
            }
            // A display that is created but not mirrored often yields a stream
            // of near-empty "black" frames. Give the encoder a short settle
            // window and switch if every chunk is implausibly small.
            val settleDeadline = SystemClock.elapsedRealtime() + BLANK_FRAME_SETTLE_MS
            while (isCurrent(generation) && !switchedToScreencap && !compatRequested &&
                encodedFrames < 6 && SystemClock.elapsedRealtime() < settleDeadline
            ) {
                SystemClock.sleep(100)
            }
            if (isCurrent(generation) && !switchedToScreencap && !compatRequested &&
                largestEncodedChunk in 1 until BLANK_FRAME_BYTES
            ) {
                fallbackToScreencap(
                    "Encoder produced only tiny frames; virtual display is probably " +
                        "blank, switching to root screencap pipeline",
                    generation
                )
            }
            if (!isCurrent(generation)) return
            if (switchedToScreencap) {
                screencapLoop(generation)
                return
            }
            // Frames arrive from the MediaCodec drain thread; this loop keeps
            // the capture thread alive and honours a mid-stream compatibility
            // request from the host.
            while (isCurrent(generation)) {
                if (compatRequested && !switchedToScreencap) {
                    fallbackToScreencap("Host requested compatibility screencap capture", generation)
                }
                if (switchedToScreencap) {
                    screencapLoop(generation)
                    return
                }
                SystemClock.sleep(250)
            }
            return
        }
        screencapLoop(generation)
    }

    private fun screencapLoop(generation: Int) {
        while (isCurrent(generation)) {
            val started = SystemClock.elapsedRealtime()
            val bitmap = grabScreencap()
            if (bitmap != null) {
                if (!isCurrent(generation)) {
                    runCatching { bitmap.recycle() }
                    break
                }
                screencapFailures = 0
                emitBitmap(bitmap)
            }
            val target = 1000L / maxFps
            val elapsed = SystemClock.elapsedRealtime() - started
            if (elapsed < target) SystemClock.sleep(target - elapsed)
        }
    }

    /**
     * Tears down the virtual display and H.264 encoder and lets the capture
     * thread continue with `screencap`. Called from the capture thread only.
     */
    private fun fallbackToScreencap(reason: String, generation: Int) {
        if (generation != captureGeneration || switchedToScreencap) return
        switchedToScreencap = true
        compatRequested = false
        captureMode = "root-screencap"
        connection.log(reason)
        val oldDisplay = displayHandle
        runCatching { oldDisplay?.release() }
        if (generation == captureGeneration && displayHandle === oldDisplay) displayHandle = null
        val oldEncoder = encoder
        runCatching { oldEncoder?.release() }
        if (generation == captureGeneration && encoder === oldEncoder) encoder = null
        connection.event(
            JSONObject()
                .put("event", "capture_mode")
                .put("mode", captureMode)
                .put("width", screenWidth)
                .put("height", screenHeight)
        )
    }

    private fun screencapBinary(): String? = listOf(
        "/system/bin/screencap",
        "/system/xbin/screencap",
        "screencap"
    ).firstOrNull { candidate ->
        candidate == "screencap" || runCatching { java.io.File(candidate).exists() }.getOrDefault(false)
    }

    private fun grabScreencap(): Bitmap? {
        val binary = screencapBinary()
        if (binary == null) {
            if (screencapFailures++ == 0) connection.log("screencap binary not found")
            return null
        }
        // Raw RGBA output avoids a full PNG decode on every frame. Fall back
        // to PNG when a ROM only supports the historical format.
        if (!rawScreencapUnsupported) {
            grabScreencapRaw(binary)?.let { return it }
            rawScreencapUnsupported = true
        }
        return grabScreencapPng(binary)
    }

    private fun grabScreencapRaw(binary: String): Bitmap? {
        val process = runCatching {
            ProcessBuilder(binary).redirectErrorStream(false).start()
        }.getOrNull() ?: return null
        return try {
            val input = BufferedInputStream(process.inputStream, 64 * 1024)
            val header = ByteArray(12)
            var headerRead = 0
            while (headerRead < header.size) {
                val count = input.read(header, headerRead, header.size - headerRead)
                if (count <= 0) return null
                headerRead += count
            }
            val headerBuffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val width = headerBuffer.int
            val height = headerBuffer.int
            val format = headerBuffer.int
            if (width <= 0 || height <= 0 || width > 16_384 || height > 16_384) return null
            if (format != PixelFormat.RGBA_8888) return null
            val size = width.toLong() * height * 4
            if (size <= 0 || size > 64L * 1024 * 1024) return null
            val pixels = ByteArray(size.toInt())
            var pixelRead = 0
            while (pixelRead < pixels.size) {
                val count = input.read(pixels, pixelRead, pixels.size - pixelRead)
                if (count <= 0) return null
                pixelRead += count
            }
            if (!process.waitFor(2, TimeUnit.SECONDS)) return null
            val buffer = ByteBuffer.wrap(pixels)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            val scaled = scaleForCapture(bitmap)
            if (scaled !== bitmap) bitmap.recycle()
            scaled
        } catch (_: Exception) {
            null
        } finally {
            runCatching { process.destroy() }
        }
    }

    private fun grabScreencapPng(binary: String): Bitmap? {
        val process = runCatching {
            ProcessBuilder(binary, "-p").redirectErrorStream(false).start()
        }.getOrNull() ?: return null
        return try {
            val longEdge = max(screenWidth, screenHeight)
            val options = BitmapFactory.Options().apply {
                inSampleSize = if (longEdge > targetLongEdge() * 2) 2 else 1
            }
            val bitmap = BitmapFactory.decodeStream(process.inputStream, null, options)
            process.waitFor()
            if (bitmap == null) {
                if (screencapFailures++ == 0) {
                    connection.log("screencap produced no image (SELinux or secure display?)")
                }
                return null
            }
            val scaled = scaleForCapture(bitmap)
            if (scaled !== bitmap) bitmap.recycle()
            scaled
        } catch (error: Exception) {
            if (screencapFailures++ == 0) connection.log("screencap failed: ${error.message}")
            null
        } finally {
            runCatching { process.destroy() }
        }
    }

    private fun scaleForCapture(bitmap: Bitmap): Bitmap {
        val target = targetLongEdge()
        if (bitmap.width <= target && bitmap.height <= target) return bitmap
        val scale = target.toFloat() / max(bitmap.width, bitmap.height)
        val width = (bitmap.width * scale).toInt().coerceAtLeast(2)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(2)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun emitBitmap(bitmap: Bitmap) {
        try {
            val output = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)
            val jpeg = output.toByteArray()
            connection.screenFrame(
                ScreenFrame(
                    deviceWidth = screenWidth,
                    deviceHeight = screenHeight,
                    imageWidth = bitmap.width,
                    imageHeight = bitmap.height,
                    jpeg = jpeg
                )
            )
            if (lastWidth != screenWidth || lastHeight != screenHeight) {
                lastWidth = screenWidth
                lastHeight = screenHeight
                connection.event(
                    JSONObject()
                        .put("event", "resize")
                        .put("width", screenWidth)
                        .put("height", screenHeight)
                )
            }
        } catch (error: Exception) {
            connection.log("Frame send failed: ${error.message}")
        } finally {
            runCatching { bitmap.recycle() }
        }
    }

    /**
     * Switches to the JPEG `screencap` pipeline on demand. Useful when a ROM
     * accepts a virtual display but renders black frames, which the encoder
     * liveness watchdog cannot detect.
     */
    fun forceScreencap() {
        compatRequested = true
        if (encoder == null) switchedToScreencap = true
        connection.log("Compatibility capture requested by host")
    }

    /**
     * Requests a decodable key frame. When the encoder is live the cached
     * SPS/PPS config buffer is re-sent first, then PARAMETER_KEY_REQUEST_SYNC_FRAME
     * forces an IDR on the next encoded frame.
     */
    fun requestKeyFrame() {
        if (!running.get()) return
        lastFrameAt = 0L
        keyFrameRequested = true
        if (switchedToScreencap) {
            connection.log("Key frame not needed (screencap pipeline)")
            return
        }
        val active = encoder
        if (active != null) {
            runCatching {
                active.lastConfig?.let { config ->
                    connection.videoFrame(
                        VideoFrame(
                            deviceWidth = screenWidth,
                            deviceHeight = screenHeight,
                            width = captureWidth,
                            height = captureHeight,
                            keyframe = false,
                            config = true,
                            data = config
                        )
                    )
                }
            }
            active.requestSyncFrame()
            connection.log("Key frame requested (SPS/PPS + sync frame)")
        } else {
            connection.log("Key frame requested (screencap)")
        }
    }

    fun wake() {
        display.wake()
        input.key(KeyEvent.KEYCODE_WAKEUP)
        requestKeyFrame()
    }

    fun setDisplayPower(on: Boolean): Boolean {
        val ok = display.setPower(on)
        connection.event(JSONObject().put("event", "display_power").put("on", on).put("ok", ok))
        return ok
    }

    fun injectMotion(command: JSONObject) {
        input.motion(command, screenWidth, screenHeight)
    }

    fun injectKey(code: Int) {
        input.key(code)
    }

    fun startSystemAudio(): Boolean {
        val ok = audio.start()
        connection.event(JSONObject().put("event", "audio").put("on", ok))
        return ok
    }

    fun stopSystemAudio() {
        audio.stop()
    }

    fun readClipboard(): String {
        val result = runCatching {
            val process = ProcessBuilder("cmd", "clipboard", "get").redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText().trim()
            process.waitFor()
            text
        }.getOrDefault("")
        return result
    }

    fun writeClipboard(value: String): Boolean {
        return runCatching {
            val process = ProcessBuilder("cmd", "clipboard", "set", value).redirectErrorStream(true).start()
            process.waitFor() == 0
        }.getOrDefault(false)
    }

    /** Stops capture for a live reconfigure without touching audio or display power. */
    private fun teardownCaptureOnly() {
        captureGeneration++
        running.set(false)
        switchedToScreencap = true
        val previous = thread
        thread = null
        previous?.interrupt()
        if (previous != null && previous !== Thread.currentThread()) {
            runCatching { previous.join(1200) }
        }
        runCatching { displayHandle?.release() }
        displayHandle = null
        runCatching { encoder?.release() }
        encoder = null
        SystemClock.sleep(120)
    }

    fun stop() {
        shutdown()
    }

    @Synchronized
    fun shutdown() {
        captureGeneration++
        running.set(false)
        switchedToScreencap = true
        runCatching { audio.stop() }
        val previous = thread
        thread = null
        previous?.interrupt()
        if (previous != null && previous !== Thread.currentThread()) {
            runCatching { previous.join(1200) }
        }
        runCatching { displayHandle?.release() }
        displayHandle = null
        runCatching { encoder?.release() }
        encoder = null
        runCatching { display.setPower(true) }
        captureMode = "idle"
        connection.log("Capture daemon stopped; physical display restored")
    }

    companion object {
        private const val CAPTURE_LONG_EDGE = 900
        private const val ENCODER_START_TIMEOUT_MS = 2_500L
        private const val BLANK_FRAME_SETTLE_MS = 2_000L
        private const val BLANK_FRAME_BYTES = 1_800
    }
}

/**
 * MediaCodec `video/avc` encoder fed by the virtual display's input surface.
 * The first output buffer carries BUFFER_FLAG_CODEC_CONFIG (SPS/PPS); it is
 * cached so it can be re-sent to any host that connects later.
 */
private class H264Encoder(
    private val width: Int,
    private val height: Int,
    frameRate: Int,
    bitrateKbps: Int,
    private val onChunk: (data: ByteArray, keyFrame: Boolean, config: Boolean) -> Unit
) {

    val inputSurface: Surface
    private val codec: MediaCodec
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null

    @Volatile
    var lastConfig: ByteArray? = null
        private set

    init {
        codec = MediaCodec.createEncoderByType(MIME_TYPE)
        val automatic = width.toDouble() * height * frameRate * BIT_RATE_FACTOR
        val bitRate = (if (bitrateKbps > 0) bitrateKbps * 1_000.0 else automatic)
            .coerceIn(MIN_BIT_RATE, MAX_BIT_RATE)
            .toInt()
        val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_MAX_FPS_TO_ENCODER, frameRate)
            setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 0)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()
        RootCaptureDaemon.log("MediaCodec encoder started ${width}x$height @${frameRate}fps ${bitRate / 1000}kbps")
    }

    fun startDraining() {
        if (drainThread != null) return
        running.set(true)
        val thread = Thread({ drainLoop() }, "veradesk-h264-drain").apply {
            isDaemon = true
            start()
        }
        drainThread = thread
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val index = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (error: Exception) {
                RootCaptureDaemon.log("Encoder output failed: ${error.message}")
                break
            }
            when {
                index >= 0 -> {
                    try {
                        if (info.size > 0) {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null) {
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                val data = ByteArray(info.size)
                                buffer.get(data)
                                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                                val keyFrame = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                if (config) {
                                    lastConfig = data
                                    RootCaptureDaemon.log("Encoder emitted SPS/PPS (${data.size} bytes)")
                                }
                                runCatching { onChunk(data, keyFrame, config) }
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                    } catch (error: Exception) {
                        RootCaptureDaemon.log("Encoder buffer error: ${error.message}")
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outputFormat = codec.outputFormat
                    RootCaptureDaemon.log("Encoder output format: $outputFormat")
                    // Some devices deliver SPS/PPS only through the output
                    // format change instead of a BUFFER_FLAG_CODEC_CONFIG buffer.
                    val config = extractCodecConfig(outputFormat)
                    if (config != null) {
                        lastConfig = config
                        runCatching { onChunk(config, false, true) }
                    }
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
            }
        }
    }

    fun requestSyncFrame() {
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        }.onFailure { RootCaptureDaemon.log("Sync frame request failed: ${it.message}") }
    }

    private fun extractCodecConfig(format: MediaFormat): ByteArray? {
        val csd0 = runCatching { format.getByteBuffer("csd-0") }.getOrNull()
        val csd1 = runCatching { format.getByteBuffer("csd-1") }.getOrNull()
        if (csd0 == null && csd1 == null) return null
        val output = java.io.ByteArrayOutputStream()
        for (buffer in listOfNotNull(csd0, csd1)) {
            val copy = buffer.duplicate()
            val bytes = ByteArray(copy.remaining())
            copy.get(bytes)
            output.write(bytes)
        }
        return output.toByteArray()
    }

    fun release() {
        running.set(false)
        runCatching { drainThread?.join(800) }
        drainThread = null
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
    }

    private companion object {
        const val MIME_TYPE = "video/avc"
        const val BIT_RATE_FACTOR = 0.20
        const val MIN_BIT_RATE = 300_000.0
        const val MAX_BIT_RATE = 20_000_000.0
    }
}

/** In-process input injection through InputManagerGlobal reflection. */
private class DaemonInput {

    fun motion(command: JSONObject, width: Int, height: Int) {
        val action = command.optInt("action", MotionEvent.ACTION_DOWN)
        val downTime = command.optLong("downTime", SystemClock.uptimeMillis())
        val eventTime = command.optLong("eventTime", SystemClock.uptimeMillis())
        val pointers = command.optJSONArray("pointers") ?: JSONArray()
        val count = max(1, pointers.length())
        val properties = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        for (index in 0 until count) {
            val pointer = pointers.optJSONObject(index) ?: JSONObject()
            val id = pointer.optInt("id", index)
            properties[index].id = id
            properties[index].toolType = if (pointer.optString("tool") == "stylus") {
                MotionEvent.TOOL_TYPE_STYLUS
            } else {
                MotionEvent.TOOL_TYPE_FINGER
            }
            coords[index].x = (pointer.optDouble("x", 0.5) * width).toFloat().coerceIn(0f, width.toFloat())
            coords[index].y = (pointer.optDouble("y", 0.5) * height).toFloat().coerceIn(0f, height.toFloat())
            coords[index].pressure = pointer.optDouble("pressure", 1.0).toFloat()
            coords[index].size = 1f
        }
        val event = runCatching {
            MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                count,
                properties,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
            )
        }.getOrNull() ?: return
        try {
            inject(event)
        } finally {
            runCatching { event.recycle() }
        }
    }

    fun key(code: Int) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0)
        val up = KeyEvent(now, now + 16, KeyEvent.ACTION_UP, code, 0)
        inject(down)
        inject(up)
    }

    private fun inject(event: android.view.InputEvent) {
        val ok = injectWith("android.hardware.input.InputManagerGlobal", event)
            || injectWith("android.hardware.input.InputManager", event)
        if (!ok) RootCaptureDaemon.log("Input injection failed for ${event.javaClass.simpleName}")
    }

    private fun injectWith(className: String, event: android.view.InputEvent): Boolean {
        return runCatching {
            val clazz = Class.forName(className)
            val instance = runCatching { clazz.getMethod("getInstance").invoke(null) }
                .getOrElse { return@runCatching false }
            val method = clazz.methods.firstOrNull {
                it.name == "injectInputEvent" && it.parameterTypes.size == 2
            } ?: return@runCatching false
            val mode = if (method.parameterTypes[1].name == "int") 0 else 0
            method.isAccessible = true
            method.invoke(instance, event, mode)
            true
        }.getOrDefault(false)
    }
}

/** Reflection bridge for secure virtual displays and physical panel power. */
private class DaemonDisplay {

    class DisplayHandle(private val onRelease: () -> Unit) {
        fun release() = runCatching { onRelease() }
    }

    fun screenSize(): Pair<Int, Int> {
        val fromWm = runCatching {
            val process = ProcessBuilder("wm", "size").redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            process.waitFor()
            parseSize(text)
        }.getOrNull()
        if (fromWm != null) return fromWm
        val fromDisplay = runCatching {
            val global = displayManagerGlobal() ?: return@runCatching null
            val info = global.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
                .invoke(global, 0) ?: return@runCatching null
            val width = info.javaClass.getField("logicalWidth").getInt(info)
            val height = info.javaClass.getField("logicalHeight").getInt(info)
            Pair(width, height)
        }.getOrNull()
        return fromDisplay ?: Pair(1080, 2400)
    }

    private fun parseSize(text: String): Pair<Int, Int>? {
        val match = Regex("(\\d+)x(\\d+)").find(text) ?: return null
        val width = match.groupValues[1].toIntOrNull() ?: return null
        val height = match.groupValues[2].toIntOrNull() ?: return null
        return Pair(width, height)
    }

    fun density(): Int {
        return runCatching {
            val process = ProcessBuilder("wm", "density").redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            process.waitFor()
            Regex("(\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 420
        }.getOrDefault(420)
    }

    fun wake() {
        runCatching {
            val process = ProcessBuilder("input", "keyevent", "KEYCODE_WAKEUP").redirectErrorStream(true).start()
            process.waitFor()
        }
        setPower(true)
    }

    fun setPower(on: Boolean): Boolean {
        val token = physicalDisplayToken()
        if (token != null) {
            val viaSurface = runCatching {
                val surfaceControl = Class.forName("android.view.SurfaceControl")
                val method = surfaceControl.methods.firstOrNull {
                    it.name == "setDisplayPowerMode" && it.parameterTypes.size == 2
                }
                if (method != null) {
                    method.isAccessible = true
                    // SurfaceControl power modes: OFF = 0, NORMAL = 1, DOZE = 2.
                    // Mode 2 used to be sent for "on", which left the panel in
                    // doze and looked like the controlled screen switching off.
                    method.invoke(null, token, if (on) 1 else 0)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
            if (viaSurface) {
                RootCaptureDaemon.log("Physical display power ${if (on) "on" else "off"}")
                return true
            }
        }
        return runCatching {
            // Never toggle KEYCODE_POWER: it flips whatever the current state
            // is, so "restore display on" could actually power the panel off.
            val key = if (on) "KEYCODE_WAKEUP" else "KEYCODE_SLEEP"
            val process = ProcessBuilder("input", "keyevent", key).start()
            process.waitFor()
            true
        }.getOrDefault(false)
    }

    fun physicalDisplayToken(): Any? {
        return runCatching {
            val surfaceControl = Class.forName("android.view.SurfaceControl")
            val token = runCatching {
                surfaceControl.getMethod("getInternalDisplayToken").invoke(null)
            }.getOrNull() ?: runCatching {
                surfaceControl.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
                    .invoke(null, 0L)
            }.getOrNull()
            token
        }.getOrNull()
    }

    private fun displayManagerGlobal(): Any? {
        return runCatching {
            val clazz = Class.forName("android.hardware.display.DisplayManagerGlobal")
            clazz.getMethod("getInstance").invoke(null)
        }.getOrNull()
    }

    companion object {
        private const val FLAG_SECURE = 1 shl 7
        private const val FLAG_AUTO_MIRROR = 1 shl 4
        private const val FLAG_PUBLIC = 1 shl 0

        /**
         * Tries each capture tier in order, logging the exact failure for every
         * tier so a ROM incompatibility is never silent:
         *
         *  a) Android 14+ static `DisplayManager.createVirtualDisplay(...)`.
         *  b) Android 10-13 `SurfaceControl.createDisplay` + display transaction.
         * When every tier fails (for example SELinux denies display creation),
         * the capture loop falls back to the `screencap` pipeline.
         */
        fun createCaptureDisplay(
            surface: Surface,
            name: String,
            width: Int,
            height: Int,
            deviceWidth: Int,
            deviceHeight: Int,
            density: Int
        ): DisplayHandle? {
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    val handle = createStaticDisplay(surface, name, width, height, density)
                    if (handle != null) {
                        RootCaptureDaemon.log("Tier 1 (static DisplayManager) succeeded")
                        return handle
                    }
                    RootCaptureDaemon.log("Tier 1 (static DisplayManager) returned no display")
                } catch (error: Throwable) {
                    RootCaptureDaemon.log("Tier 1 (static DisplayManager) failed: ${describe(error)}")
                    noteSecurityFailure(error)
                }
            } else {
                RootCaptureDaemon.log("Tier 1 skipped on SDK ${Build.VERSION.SDK_INT}")
            }

            try {
                val handle = createSurfaceControlDisplay(
                    surface,
                    name,
                    width,
                    height,
                    deviceWidth,
                    deviceHeight
                )
                if (handle != null) {
                    RootCaptureDaemon.log("Tier 2 (SurfaceControl) succeeded")
                    return handle
                }
                RootCaptureDaemon.log("Tier 2 (SurfaceControl) returned no display")
            } catch (error: Throwable) {
                RootCaptureDaemon.log("Tier 2 (SurfaceControl) failed: ${describe(error)}")
                noteSecurityFailure(error)
            }
            return null
        }

        /** Tier (a): Android 14+ public/static helper. */
        private fun createStaticDisplay(
            surface: Surface,
            name: String,
            width: Int,
            height: Int,
            density: Int
        ): DisplayHandle? {
            val displayManager = Class.forName("android.hardware.display.DisplayManager")
            val method = runCatching {
                displayManager.getMethod(
                    "createVirtualDisplay",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Surface::class.java
                )
            }.getOrElse {
                displayManager.declaredMethods.firstOrNull { candidate ->
                    candidate.name == "createVirtualDisplay" &&
                        candidate.parameterTypes.size == 5 &&
                        candidate.parameterTypes[0] == String::class.java &&
                        candidate.parameterTypes[4] == Surface::class.java
                } ?: throw it
            }
            method.isAccessible = true
            val display = method.invoke(null, name, width, height, density, surface) ?: return null
            return DisplayHandle {
                runCatching { display.javaClass.getMethod("release").invoke(display) }
                val displayId = runCatching {
                    display.javaClass.getMethod("getDisplay").invoke(display)?.let { value ->
                        runCatching { value.javaClass.getMethod("getDisplayId").invoke(value) as Int }
                            .getOrNull()
                    }
                }.getOrNull()
                if (displayId != null) releaseDisplayId(displayId)
            }
        }

        /** Tier (b): Android 10-13 SurfaceControl display + transaction. */
        private fun createSurfaceControlDisplay(
            surface: Surface,
            name: String,
            width: Int,
            height: Int,
            deviceWidth: Int,
            deviceHeight: Int
        ): DisplayHandle? {
            val sc = Class.forName("android.view.SurfaceControl")
            val display = sc.getMethod(
                "createDisplay",
                String::class.java,
                Boolean::class.javaPrimitiveType
            ).invoke(null, name, true) ?: return null
            // API 29 transactions take the display's IBinder handle, while some
            // OEM builds accept the SurfaceControl itself. Try both.
            val handle = runCatching {
                display.javaClass.getMethod("getHandle").invoke(display)
            }.getOrNull()
            val transaction = runCatching {
                sc.getMethod("openTransaction").invoke(null)
            }.getOrNull()

            var applied = false
            try {
                val surfaceOk = invokeDisplayTransaction(
                    sc, transaction, "setDisplaySurface", display, handle, listOf(surface)
                )
                if (!surfaceOk) throw IllegalStateException("setDisplaySurface unavailable")
                invokeDisplayTransaction(
                    sc, transaction, "setDisplayLayerStack", display, handle, listOf(0)
                )
                invokeDisplayTransaction(
                    sc, transaction, "setDisplayProjection", display, handle,
                    listOf(0, Rect(0, 0, deviceWidth, deviceHeight), Rect(0, 0, width, height))
                )

                if (transaction != null) {
                    runCatching {
                        transaction.javaClass.getMethod("apply").invoke(transaction)
                    }.onFailure {
                        runCatching {
                            sc.getMethod("closeTransaction", transaction.javaClass)
                                .invoke(null, transaction)
                        }
                    }
                }
                applied = true
            } catch (error: Throwable) {
                RootCaptureDaemon.log("SurfaceControl transaction failed: ${describe(error)}")
                runCatching { destroySurfaceControlDisplay(sc, display) }
                throw error
            }

            if (!applied) return null
            return DisplayHandle { runCatching { destroySurfaceControlDisplay(sc, display) } }
        }

        /**
         * Invokes a hidden display transaction method on either the
         * `SurfaceControl.Transaction` instance or the static `SurfaceControl`
         * class, adapting the first argument to the expected token type.
         */
        private fun invokeDisplayTransaction(
            sc: Class<*>,
            transaction: Any?,
            methodName: String,
            display: Any,
            handle: Any?,
            extra: List<Any?>
        ): Boolean {
            val parameterCount = extra.size + 1
            val candidates = ArrayList<java.lang.reflect.Method>()
            if (transaction != null) {
                candidates += transaction.javaClass.methods.filter {
                    it.name == methodName && it.parameterTypes.size == parameterCount
                }
            }
            candidates += sc.methods.filter {
                it.name == methodName && it.parameterTypes.size == parameterCount
            }
            for (method in candidates) {
                val firstType = method.parameterTypes[0]
                val token = when {
                    firstType.isInstance(display) -> display
                    handle != null && firstType.isInstance(handle) -> handle
                    else -> continue
                }
                val args = arrayOfNulls<Any?>(parameterCount)
                args[0] = token
                for (index in extra.indices) args[index + 1] = extra[index]
                val isStatic = java.lang.reflect.Modifier.isStatic(method.modifiers)
                val receiver = if (isStatic) null else transaction
                val ok = runCatching {
                    method.isAccessible = true
                    method.invoke(receiver, *args)
                }.isSuccess
                if (ok) return true
            }
            return false
        }

        private fun destroySurfaceControlDisplay(sc: Class<*>, display: Any) {
            runCatching { sc.getMethod("destroyDisplay", display.javaClass).invoke(null, display) }
        }

        private fun releaseDisplayId(displayId: Int) {
            runCatching {
                val global = Class.forName("android.hardware.display.DisplayManagerGlobal")
                    .getMethod("getInstance").invoke(null)
                global.javaClass.getMethod("releaseVirtualDisplay", Int::class.javaPrimitiveType)
                    .invoke(global, displayId)
            }
        }

        /**
         * SELinux may deny the display creation call. Log a marker for the
         * client and let the capture loop use the `screencap` fallback.
         */
        private fun noteSecurityFailure(error: Throwable) {
            if (Process.myUid() != 0) return
            var current: Throwable? = error
            while (current != null) {
                if (current is SecurityException) {
                    RootCaptureDaemon.log(RootCaptureDaemon.UID2000_REQUIRED_MARKER)
                    return
                }
                current = current.cause
            }
        }

        private fun describe(error: Throwable): String {
            val cause = error.cause
            return buildString {
                append(error.javaClass.simpleName)
                append(": ")
                append(error.message)
                if (cause != null && cause !== error) {
                    append(" <- ")
                    append(cause.javaClass.simpleName)
                    append(": ")
                    append(cause.message)
                }
            }
        }
    }
}

/**
 * Privileged playback capture. Uses REMOTE_SUBMIX so system audio is available
 * without MediaProjection. OEMs that block submix simply report failure and the
 * video stream keeps running.
 */
private class DaemonAudio(private val onPayload: (ByteArray) -> Unit) {

    private var record: android.media.AudioRecord? = null
    private var thread: Thread? = null
    @Volatile
    private var running = false

    fun start(): Boolean {
        if (running) return true
        val sampleRate = 44_100
        val minBuffer = android.media.AudioRecord.getMinBufferSize(
            sampleRate,
            android.media.AudioFormat.CHANNEL_IN_STEREO,
            android.media.AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false
        val recorder = runCatching {
            android.media.AudioRecord.Builder()
                .setAudioSource(android.media.MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(
                    android.media.AudioFormat.Builder()
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(android.media.AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK * 4))
                .build()
        }.getOrNull() ?: return false
        if (recorder.state != android.media.AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return false
        }
        if (!runCatching { recorder.startRecording() }.isSuccess) {
            runCatching { recorder.release() }
            return false
        }
        record = recorder
        running = true
        thread = Thread({
            val buffer = ByteArray(CHUNK)
            while (running) {
                val read = runCatching {
                    recorder.read(buffer, 0, buffer.size, android.media.AudioRecord.READ_BLOCKING)
                }.getOrDefault(-1)
                if (read > 0) {
                    onPayload(Frames.audio(AudioFrame(sampleRate, 2, buffer.copyOf(read))))
                } else if (read < 0) {
                    break
                }
            }
        }, "veradesk-daemon-audio").apply {
            isDaemon = true
            start()
        }
        RootCaptureDaemon.log("System audio capture started through REMOTE_SUBMIX")
        return true
    }

    fun stop() {
        running = false
        runCatching { record?.stop() }
        runCatching { thread?.join(400) }
        runCatching { record?.release() }
        record = null
        thread = null
    }

    companion object {
        private const val CHUNK = 4096
    }
}
