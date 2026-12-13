package dev.veradesk.controlled

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import dev.veradesk.core.ScreenFrame
import dev.veradesk.core.SessionLog
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * MediaProjection screen capture. The consent token is obtained by the visible
 * activity (Android permits no root bypass for this). Once authorized, this
 * class keeps one VirtualDisplay alive for the service lifetime and toggles
 * whether frames are transmitted.
 */
class ScreenStreamer(
    private val context: Context,
    private val onFrame: (ScreenFrame) -> Unit,
    private val onError: (String) -> Unit,
    private val onStopped: () -> Unit
) {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    var streaming: Boolean = false
        private set

    private var quality = 55
    private var maxFps = 24
    private var lastFrameAt = 0L
    private var realWidth = 0
    private var realHeight = 0
    private var captureWidth = 0
    private var captureHeight = 0
    private var stopping = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            SessionLog.log("screen", "MediaProjection stopped by system or user")
            streaming = false
            releaseResources(stopProjection = false)
            if (!stopping) {
                onError("Screen sharing was stopped. Re-authorize screen capture on the controlled device.")
                onStopped()
            }
        }
    }

    fun start(created: MediaProjection, quality: Int, maxFps: Int): Boolean {
        if (projection != null) {
            this.quality = quality
            this.maxFps = maxFps.coerceIn(1, 30)
            streaming = true
            return true
        }
        val metrics = DisplayMetrics()
        val windowManager = context.getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        realWidth = metrics.widthPixels
        realHeight = metrics.heightPixels

        val longEdge = max(realWidth, realHeight)
        val scale = if (longEdge > CAPTURE_LONG_EDGE) CAPTURE_LONG_EDGE.toFloat() / longEdge else 1f
        captureWidth = (realWidth * scale).roundToInt().coerceAtLeast(2)
        captureHeight = (realHeight * scale).roundToInt().coerceAtLeast(2)

        this.quality = quality.coerceIn(20, 90)
        this.maxFps = maxFps.coerceIn(1, 30)
        projection = created
        stopping = false

        val thread = HandlerThread("veradesk-screen").also { it.start() }
        handlerThread = thread
        val callbackHandler = Handler(thread.looper)
        handler = callbackHandler

        created.registerCallback(projectionCallback, callbackHandler)
        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ available -> handleImage(available) }, callbackHandler)

        virtualDisplay = runCatching {
            created.createVirtualDisplay(
                "Veradesk",
                captureWidth,
                captureHeight,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                callbackHandler
            )
        }.getOrNull()

        if (virtualDisplay == null) {
            releaseResources(stopProjection = true)
            onError("Unable to create the screen capture display")
            return false
        }
        streaming = true
        SessionLog.log(
            "screen",
            "Streaming ${captureWidth}x$captureHeight @${maxFps}fps q$quality " +
                "(screen ${realWidth}x$realHeight)"
        )
        return true
    }

    fun setStreaming(enabled: Boolean) {
        streaming = enabled
        if (!enabled) lastFrameAt = 0L
    }

    private fun handleImage(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        try {
            if (!streaming) return
            val now = SystemClock.elapsedRealtime()
            val interval = 1000L / maxFps
            if (now - lastFrameAt < interval) return
            lastFrameAt = now

            val plane = image.planes[0]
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
            val output = ByteArrayOutputStream(captureWidth * captureHeight / 6)
            cropped.compress(Bitmap.CompressFormat.JPEG, quality, output)
            val jpeg = output.toByteArray()
            val imageWidth = cropped.width
            val imageHeight = cropped.height
            if (cropped !== padded) cropped.recycle()
            padded.recycle()
            onFrame(ScreenFrame(realWidth, realHeight, imageWidth, imageHeight, jpeg))
        } catch (error: Exception) {
            SessionLog.log("screen", "Frame failed: ${error.message}")
        } finally {
            runCatching { image.close() }
        }
    }

    fun stop() {
        stopping = true
        streaming = false
        releaseResources(stopProjection = true)
    }

    private fun releaseResources(stopProjection: Boolean) {
        streaming = false
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        virtualDisplay = null
        imageReader = null
        val current = projection
        projection = null
        if (current != null) {
            runCatching { current.unregisterCallback(projectionCallback) }
            if (stopProjection) runCatching { current.stop() }
        }
        handlerThread?.let {
            it.quitSafely()
        }
        handlerThread = null
        handler = null
    }

    companion object {
        private const val CAPTURE_LONG_EDGE = 900
    }
}
