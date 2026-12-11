package dev.veradesk.controlled

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import dev.veradesk.core.CameraFrame
import dev.veradesk.core.SessionLog
import kotlin.math.abs

/** Camera2 JPEG streaming with front/rear selection. */
class CameraStreamer(
    private val context: Context,
    private val onFrame: (CameraFrame) -> Unit,
    private val onError: (String) -> Unit
) {

    private val manager = context.getSystemService(CameraManager::class.java)
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var running = false
    private var facing = "front"
    private var lastFrameAt = 0L
    private var width = 1280
    private var height = 720

    fun start(requestedFacing: String): Boolean {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            onError("Camera permission is not granted on the controlled device")
            return false
        }
        if (running && facing == requestedFacing) return true
        stop()
        facing = if (requestedFacing == "back") "back" else "front"
        val cameraId = findCamera(facing)
        if (cameraId == null) {
            onError("No $facing camera available")
            return false
        }
        val worker = HandlerThread("veradesk-camera").also { it.start() }
        thread = worker
        val callbackHandler = Handler(worker.looper)
        handler = callbackHandler
        running = true
        runCatching {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!running) {
                        device.close()
                        return
                    }
                    camera = device
                    createSession(device)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    camera = null
                    onError("Camera disconnected")
                    stop()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    camera = null
                    onError("Camera error: $error")
                    stop()
                }
            }, callbackHandler)
        }.onFailure {
            onError("Unable to open camera: ${it.message}")
            stop()
            return false
        }
        return true
    }

    private fun findCamera(target: String): String? {
        val desired = if (target == "back") {
            CameraCharacteristics.LENS_FACING_BACK
        } else {
            CameraCharacteristics.LENS_FACING_FRONT
        }
        return runCatching {
            manager.cameraIdList.firstOrNull { id ->
                val characteristics = manager.getCameraCharacteristics(id)
                characteristics.get(CameraCharacteristics.LENS_FACING) == desired
            } ?: manager.cameraIdList.firstOrNull()
        }.getOrNull()
    }

    private fun createSession(device: CameraDevice) {
        val callbackHandler = handler ?: return
        runCatching {
            val characteristics = manager.getCameraCharacteristics(device.id)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.JPEG) ?: return
            val selected = sizes
                .filter { it.width <= 1920 && it.height <= 1920 }
                .minByOrNull { abs(it.width * it.height - TARGET_PIXELS) }
                ?: sizes.minByOrNull { abs(it.width * it.height - TARGET_PIXELS) }
                ?: return
            width = selected.width
            height = selected.height

            val imageReader = ImageReader.newInstance(width, height, ImageFormat.JPEG, 2)
            reader = imageReader
            imageReader.setOnImageAvailableListener({ available ->
                val image = available.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    if (!running) return@setOnImageAvailableListener
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastFrameAt < FRAME_INTERVAL_MS) return@setOnImageAvailableListener
                    lastFrameAt = now
                    val buffer = image.planes[0].buffer
                    buffer.rewind()
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    onFrame(CameraFrame(width, height, facing, bytes))
                } catch (error: Exception) {
                    SessionLog.log("camera", "Frame failed: ${error.message}")
                } finally {
                    runCatching { image.close() }
                }
            }, callbackHandler)

            device.createCaptureSession(listOf(imageReader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(configured: CameraCaptureSession) {
                    if (!running) {
                        configured.close()
                        return
                    }
                    session = configured
                    val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(imageReader.surface)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    }
                    runCatching { configured.setRepeatingRequest(request.build(), null, callbackHandler) }
                        .onFailure { onError("Unable to start camera stream: ${it.message}") }
                }

                override fun onConfigureFailed(configured: CameraCaptureSession) {
                    onError("Camera session configuration failed")
                    stop()
                }
            }, callbackHandler)
        }.onFailure {
            onError("Camera setup failed: ${it.message}")
            stop()
        }
    }

    fun stop() {
        running = false
        runCatching { session?.close() }
        runCatching { camera?.close() }
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { reader?.close() }
        session = null
        camera = null
        reader = null
        thread?.quitSafely()
        thread = null
        handler = null
        lastFrameAt = 0L
    }

    companion object {
        private const val TARGET_PIXELS = 1280 * 720
        private const val FRAME_INTERVAL_MS = 125L
    }
}
