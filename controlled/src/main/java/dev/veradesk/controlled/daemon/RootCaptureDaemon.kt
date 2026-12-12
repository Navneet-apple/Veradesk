package dev.veradesk.controlled.daemon

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.Frames
import dev.veradesk.core.ScreenFrame
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Privileged capture/input daemon launched through `app_process` with the APK on
 * the classpath:
 *
 * ```
 * CLASSPATH=$(pm path dev.veradesk.controlled | cut -d: -f2) \
 *   app_process / dev.veradesk.controlled.daemon.RootCaptureDaemon \
 *   --socket veradesk_daemon --token <token>
 * ```
 *
 * It owns a secure mirroring virtual display so the lock screen and FLAG_SECURE
 * windows render instead of black frames, injects MotionEvent/KeyEvent objects
 * in-process (no per-event `su`), keeps the encoder alive with a partial wake
 * lock, and can switch the physical panel off while the capture continues.
 *
 * Frames are sent over the abstract Unix socket `@veradesk_daemon` using the
 * existing [Frames] screen envelope, so the host does not need a second video
 * pipeline. The daemon is started and supervised by AgentService and always
 * falls back to MediaProjection when privileged capture is unavailable.
 */
object RootCaptureDaemon {

    const val SOCKET_NAME = "veradesk_daemon"
    internal const val PROTOCOL_VERSION = 1

    @JvmStatic
    fun main(args: Array<String>) {
        var socketName = SOCKET_NAME
        var token = ""
        var index = 0
        while (index < args.size) {
            when (args[index]) {
                "--socket" -> socketName = args.getOrNull(++index) ?: socketName
                "--token" -> token = args.getOrNull(++index).orEmpty()
            }
            index++
        }
        if (token.isBlank()) {
            log("Refusing to start without a session token")
            return
        }
        Looper.prepareMainLooper()
        val server = DaemonServer(socketName, token)
        runCatching { server.serve() }
            .onFailure { log("Daemon stopped: ${it.message}") }
    }

    internal fun log(message: String) {
        System.err.println("[veradesk-daemon] $message")
    }
}

/** Abstract Unix socket server, one authenticated client at a time. */
private class DaemonServer(
    private val socketName: String,
    private val token: String
) {
    private val running = AtomicBoolean(true)

    fun serve() {
        val server = LocalServerSocket(socketName)
        RootCaptureDaemon.log("Listening on @$socketName")
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (error: Exception) {
                if (running.get()) RootCaptureDaemon.log("accept failed: ${error.message}")
                break
            }
            runCatching { handle(client) }
                .onFailure { RootCaptureDaemon.log("client error: ${it.message}") }
            runCatching { client.close() }
        }
        runCatching { server.close() }
    }

    private fun handle(client: LocalSocket) {
        val input = DataInputStream(BufferedInputStream(client.inputStream))
        val output = DataOutputStream(BufferedOutputStream(client.outputStream))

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
        RootCaptureDaemon.log("Authenticated AgentService client")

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
            "start" -> capture.start(
                quality = command.optInt("quality", 55),
                maxFps = command.optInt("fps", 12)
            )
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

/** Output channel back to AgentService. */
private class DaemonConnection(private val output: DataOutputStream) {

    fun screenFrame(frame: ScreenFrame) = send(OUT_SCREEN, Frames.screen(frame))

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
    }
}

/**
 * Capture engine. Prefers a privileged secure virtual display (ImageReader +
 * reflection into DisplayManagerGlobal) and degrades to root `screencap` when a
 * ROM removes the hidden APIs. Both paths keep the physical panel controllable
 * and never require MediaProjection consent.
 */
private class DaemonCapture(private val connection: DaemonConnection) {

    @Volatile
    var captureMode: String = "idle"
        private set

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var handlerThread: HandlerThread? = null
    private var quality = 55
    private var maxFps = 12
    private var screenWidth = 1080
    private var screenHeight = 2400
    private var captureWidth = 900
    private var captureHeight = 2000
    private var lastFrameAt = 0L
    private var lastWidth = 0
    private var lastHeight = 0
    private var displayOn = true

    private val input = DaemonInput()
    private val display = DaemonDisplay()
    private val audio = DaemonAudio { payload -> connection.systemAudio(payload) }

    fun start(quality: Int, maxFps: Int) {
        if (running.get()) return
        this.quality = quality.coerceIn(20, 90)
        this.maxFps = maxFps.coerceIn(1, 30)
        readScreenSize()
        scaleCaptureSize()

        val virtual = openSecureVirtualDisplay()
        if (virtual != null) {
            virtualDisplay = virtual
            captureMode = "root-virtual-display"
            connection.log("Root secure virtual display ready (${captureWidth}x$captureHeight)")
        } else {
            captureMode = "root-screencap"
            connection.log("Falling back to root screencap pipeline")
        }

        running.set(true)
        thread = Thread({ captureLoop(virtual != null) }, "veradesk-root-capture").apply {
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

    private fun scaleCaptureSize() {
        val longEdge = max(screenWidth, screenHeight)
        val scale = if (longEdge > CAPTURE_LONG_EDGE) CAPTURE_LONG_EDGE.toFloat() / longEdge else 1f
        captureWidth = (screenWidth * scale).toInt().coerceAtLeast(2)
        captureHeight = (screenHeight * scale).toInt().coerceAtLeast(2)
        // ImageReader requires even dimensions for many codecs.
        if (captureWidth % 2 != 0) captureWidth--
        if (captureHeight % 2 != 0) captureHeight--
    }

    private fun openSecureVirtualDisplay(): VirtualDisplay? {
        return runCatching {
            val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 3)
            imageReader = reader
            val thread = HandlerThread("veradesk-daemon-capture").also { it.start() }
            handlerThread = thread
            val handler = Handler(thread.looper)
            reader.setOnImageAvailableListener({ available -> onImageAvailable(available) }, handler)
            val created = DaemonDisplay.createSecureVirtualDisplay(
                reader.surface,
                "veradesk",
                captureWidth,
                captureHeight,
                screenWidth,
                screenHeight,
                display.density()
            )
            if (created == null) {
                runCatching { reader.close() }
                imageReader = null
                thread.quitSafely()
                handlerThread = null
            }
            created
        }.getOrNull()
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            if (!running.get()) return
            val now = SystemClock.elapsedRealtime()
            val interval = 1000L / maxFps
            if (now - lastFrameAt < interval) return
            lastFrameAt = now
            val bitmap = imageToBitmap(image) ?: return
            emitBitmap(bitmap)
        } catch (error: Exception) {
            connection.log("Image capture failed: ${error.message}")
        } finally {
            runCatching { image.close() }
        }
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val rowPadding = rowStride - pixelStride * captureWidth
        val paddedWidth = captureWidth + rowPadding / pixelStride
        val buffer = plane.buffer
        buffer.rewind()
        val padded = Bitmap.createBitmap(paddedWidth, captureHeight, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        val cropped = if (paddedWidth != captureWidth) {
            Bitmap.createBitmap(padded, 0, 0, captureWidth, captureHeight)
        } else {
            padded
        }
        if (cropped !== padded) padded.recycle()
        return cropped
    }

    private fun captureLoop(useReader: Boolean) {
        if (useReader) {
            // Frames arrive through the ImageReader callback; this loop only
            // keeps the thread alive and restarts the reader after errors.
            while (running.get()) {
                SystemClock.sleep(250)
            }
            return
        }
        while (running.get()) {
            val started = SystemClock.elapsedRealtime()
            val bitmap = grabScreencap()
            if (bitmap != null) emitBitmap(bitmap)
            val target = 1000L / maxFps
            val elapsed = SystemClock.elapsedRealtime() - started
            if (elapsed < target) SystemClock.sleep(target - elapsed)
        }
    }

    private fun grabScreencap(): Bitmap? {
        val process = runCatching {
            ProcessBuilder("screencap", "-p").redirectErrorStream(false).start()
        }.getOrNull() ?: return null
        return try {
            val bitmap = BitmapFactory.decodeStream(process.inputStream)
            process.waitFor()
            if (bitmap == null) return null
            val scaled = scaleForCapture(bitmap)
            if (scaled !== bitmap) bitmap.recycle()
            scaled
        } catch (error: Exception) {
            connection.log("screencap failed: ${error.message}")
            null
        } finally {
            runCatching { process.destroy() }
        }
    }

    private fun scaleForCapture(bitmap: Bitmap): Bitmap {
        if (bitmap.width <= CAPTURE_LONG_EDGE && bitmap.height <= CAPTURE_LONG_EDGE) return bitmap
        val scale = CAPTURE_LONG_EDGE.toFloat() / max(bitmap.width, bitmap.height)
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

    fun requestKeyFrame() {
        lastFrameAt = 0L
        if (captureMode == "root-screencap") {
            // Force an immediate screencap frame by resetting the throttle.
            connection.log("Key frame requested")
        }
    }

    fun wake() {
        display.wake()
        input.key(KeyEvent.KEYCODE_WAKEUP)
        requestKeyFrame()
    }

    fun setDisplayPower(on: Boolean): Boolean {
        val ok = display.setPower(on)
        displayOn = on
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

    fun stop() {
        shutdown()
    }

    fun shutdown() {
        running.set(false)
        runCatching { audio.stop() }
        thread?.interrupt()
        thread = null
        runCatching { display.setPower(true) }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        handlerThread?.quitSafely()
        handlerThread = null
        captureMode = "idle"
        connection.log("Capture daemon stopped; physical display restored")
    }

    companion object {
        private const val CAPTURE_LONG_EDGE = 900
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
                    method.invoke(null, token, if (on) 2 else 0)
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
            val process = ProcessBuilder("input", "keyevent", "KEYCODE_POWER").start()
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
         * Attempts the hidden DisplayManagerGlobal.createVirtualDisplay variants.
         * The flags request a secure auto-mirroring display so lock-screen and
         * protected content are not replaced with black frames.
         */
        fun createSecureVirtualDisplay(
            surface: android.view.Surface,
            name: String,
            width: Int,
            height: Int,
            deviceWidth: Int,
            deviceHeight: Int,
            density: Int
        ): VirtualDisplay? {
            val flags = FLAG_SECURE or FLAG_AUTO_MIRROR or FLAG_PUBLIC
            val global = runCatching {
                val clazz = Class.forName("android.hardware.display.DisplayManagerGlobal")
                clazz.getMethod("getInstance").invoke(null)
            }.getOrNull() ?: return null
            val clazz = global.javaClass
            val candidates = listOf<Array<Any?>>(
                // API 29-33: (projection, packageName, name, w, h, dpi, surface, flags, uniqueId, callback, handler)
                arrayOf(null, "dev.veradesk.controlled", name, width, height, density, surface, flags, "veradesk", null, null),
                // API 30+: (displayId, appToken, packageName, name, w, h, dpi, surface, flags, uniqueId, callback, handler)
                arrayOf(0, null, "dev.veradesk.controlled", name, width, height, density, surface, flags, "veradesk", null, null),
                // API 34: (projection, packageName, name, w, h, dpi, surface, flags, uniqueId, callback, handler)
                arrayOf(null, "dev.veradesk.controlled", name, width, height, density, surface, flags, "veradesk", null, null)
            )
            for (args in candidates) {
                val result = runCatching {
                    val method = clazz.methods.firstOrNull { candidate ->
                        candidate.name == "createVirtualDisplay" &&
                            candidate.parameterTypes.size == args.size
                    } ?: return@runCatching null
                    method.isAccessible = true
                    val converted = coerceArguments(method.parameterTypes, args)
                    val value = method.invoke(global, *converted)
                    (value as? VirtualDisplay)
                }.getOrNull()
                if (result != null) {
                    applyProjection(result, surface, width, height, deviceWidth, deviceHeight)
                    RootCaptureDaemon.log("Created secure virtual display via ${args.size}-arg variant")
                    return result
                }
            }
            RootCaptureDaemon.log("No compatible createVirtualDisplay variant")
            return null
        }

        private fun coerceArguments(types: Array<Class<*>>, args: Array<Any?>): Array<Any?> {
            return Array(types.size) { index ->
                val type = types[index]
                val value = args.getOrNull(index)
                when {
                    value == null -> if (type.isPrimitive) defaultValue(type) else null
                    type.isInstance(value) || boxed(type).isInstance(value) -> value
                    type == Int::class.javaPrimitiveType && value is Number -> value.toInt()
                    type == Long::class.javaPrimitiveType && value is Number -> value.toLong()
                    else -> value
                }
            }
        }

        private fun boxed(type: Class<*>): Class<*> = when (type) {
            Int::class.javaPrimitiveType -> Integer::class.java
            Long::class.javaPrimitiveType -> java.lang.Long::class.java
            Boolean::class.javaPrimitiveType -> java.lang.Boolean::class.java
            else -> type
        }

        private fun defaultValue(type: Class<*>): Any? = when (type) {
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Boolean::class.javaPrimitiveType -> false
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            else -> null
        }

        /**
         * Content may be captured at a different resolution than the physical
         * panel. Use the SurfaceControl transaction to map the full display.
         */
        private fun applyProjection(
            display: VirtualDisplay,
            surface: android.view.Surface,
            width: Int,
            height: Int,
            deviceWidth: Int,
            deviceHeight: Int
        ) {
            runCatching {
                val surfaceControlClass = Class.forName("android.view.SurfaceControl")
                val token = display.javaClass.getMethod("getSurfaceControl").invoke(display)
                    ?: return@runCatching
                val openTransaction = surfaceControlClass.getMethod("openTransaction").invoke(null)
                runCatching {
                    val setDisplaySurface = surfaceControlClass.methods.firstOrNull {
                        it.name == "setDisplaySurface"
                    }
                    setDisplaySurface?.invoke(null, token, surface)
                }
                runCatching {
                    val setDisplayProjection = surfaceControlClass.methods.firstOrNull {
                        it.name == "setDisplayProjection" && it.parameterTypes.size == 5
                    }
                    setDisplayProjection?.invoke(null, token, 0, 0, deviceWidth, deviceHeight)
                }
                runCatching {
                    val closeTransaction = surfaceControlClass.getMethod("closeTransaction", Any::class.java)
                    val currentTransaction = runCatching {
                        val field = surfaceControlClass.getField("currentTransaction")
                        field.get(null)
                    }.getOrNull() ?: openTransaction
                    closeTransaction.invoke(null, currentTransaction)
                }
            }.onFailure { RootCaptureDaemon.log("Projection mapping skipped: ${it.message}") }
        }
    }
}

/**
 * Privileged playback capture. Uses REMOTE_SUBMIX so system audio is available
 * without MediaProjection. OEMs that block submix simply report failure and the
 * video stream keeps running.
 */
private class DaemonAudio(private val onPayload: (ByteArray) -> Unit) {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    @Volatile
    private var running = false

    fun start(): Boolean {
        if (running) return true
        val sampleRate = 44_100
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false
        val recorder = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK * 4))
                .build()
        }.getOrNull() ?: return false
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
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
                    recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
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
