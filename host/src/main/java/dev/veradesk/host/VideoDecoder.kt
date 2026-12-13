package dev.veradesk.host

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import dev.veradesk.core.SessionLog
import dev.veradesk.core.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decodes the privileged daemon's `video/avc` stream into bitmaps. Codec config
 * (SPS/PPS) arrives as a dedicated [VideoFrame.config] frame and is installed as
 * `csd-0`/`csd-1`; decoding starts on the first IDR frame. Output is rendered to
 * an [ImageReader] surface so the rest of the host UI stays bitmap based.
 */
class VideoDecoder(
    private val onFrame: (Bitmap, deviceWidth: Int, deviceHeight: Int) -> Unit,
    private val onError: (String) -> Unit,
    private val onNeedKeyframe: () -> Unit = {}
) {

    private val lock = Any()
    private var codec: MediaCodec? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var drainThread: Thread? = null
    private val running = AtomicBoolean(false)

    private var width = 0
    private var height = 0
    private var deviceWidth = 0
    private var deviceHeight = 0
    private var pts = 0L

    @Volatile
    private var started = false

    @Volatile
    private var decoderFailed = false

    private var lastConfig: ByteArray? = null
    private var droppedFrames = 0

    fun onVideo(frame: VideoFrame) {
        synchronized(lock) {
            try {
                if (frame.config) {
                    lastConfig = frame.data
                    // Apply updated SPS/PPS to a running decoder as an in-band
                    // access unit; some encoders change their parameter sets
                    // without a resolution change.
                    if (started && !decoderFailed) feed(frame.data)
                    return
                }
                if (frame.width <= 0 || frame.height <= 0) return
                if (decoderFailed) {
                    releaseInternal()
                }
                if (!started || frame.width != width || frame.height != height) {
                    if (!frame.keyframe) return
                    start(frame)
                }
                if (feed(frame.data)) {
                    droppedFrames = 0
                } else {
                    droppedFrames++
                    // Dropping reference frames corrupts the image until the
                    // next IDR. Ask the controller for one instead of showing
                    // smeared blocks indefinitely.
                    if (droppedFrames >= MAX_DROPPED_BEFORE_KEYFRAME) {
                        droppedFrames = 0
                        onNeedKeyframe()
                    }
                }
            } catch (error: Exception) {
                onError("Video decode failed: ${error.message}")
            }
        }
    }

    private fun start(frame: VideoFrame) {
        releaseInternal()
        width = frame.width
        height = frame.height
        deviceWidth = frame.deviceWidth
        deviceHeight = frame.deviceHeight

        val ht = HandlerThread("veradesk-video-decode").also { it.start() }
        handlerThread = ht
        val handler = Handler(ht.looper)
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        reader.setOnImageAvailableListener({ available -> drainImage(available) }, handler)

        val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height)
        lastConfig?.let { config -> installCsd(format, config) }

        val decoder = try {
            MediaCodec.createDecoderByType(MIME_TYPE)
        } catch (error: Exception) {
            releaseInternal()
            throw error
        }
        try {
            decoder.configure(format, reader.surface, null, 0)
            decoder.start()
        } catch (error: Exception) {
            runCatching { decoder.release() }
            releaseInternal()
            throw error
        }
        codec = decoder
        started = true
        decoderFailed = false
        droppedFrames = 0
        pts = 0L
        running.set(true)
        drainThread = Thread({ drainOutput(decoder) }, "veradesk-video-drain").apply {
            isDaemon = true
            start()
        }
        SessionLog.log("host", "H.264 decoder started ${width}x$height")
    }

    private fun installCsd(format: MediaFormat, config: ByteArray) {
        val nals = splitAnnexB(config)
        val sps = nals.firstOrNull { nalType(it) == 7 }
        val pps = nals.firstOrNull { nalType(it) == 8 }
        when {
            sps != null && pps != null -> {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(withStartCode(sps)))
                format.setByteBuffer("csd-1", ByteBuffer.wrap(withStartCode(pps)))
            }
            nals.isNotEmpty() -> {
                format.setByteBuffer("csd-0", ByteBuffer.wrap(config))
            }
            else -> format.setByteBuffer("csd-0", ByteBuffer.wrap(config))
        }
    }

    private fun feed(data: ByteArray): Boolean {
        val decoder = codec ?: return false
        var index = -1
        var attempts = 0
        while (index < 0 && attempts < INPUT_ATTEMPTS) {
            index = runCatching { decoder.dequeueInputBuffer(INPUT_TIMEOUT_US) }.getOrDefault(-1)
            attempts++
        }
        if (index < 0) return false
        val buffer = decoder.getInputBuffer(index)
        if (buffer == null || data.size > buffer.capacity()) {
            // Return the dequeued buffer so the decoder does not run out of
            // input slots, then let the caller request a fresh keyframe.
            runCatching { decoder.queueInputBuffer(index, 0, 0, pts, 0) }
            return false
        }
        buffer.clear()
        buffer.put(data)
        decoder.queueInputBuffer(index, 0, data.size, pts++, 0)
        return true
    }

    private fun drainOutput(decoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val index = try {
                decoder.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US)
            } catch (error: Exception) {
                if (running.get()) {
                    decoderFailed = true
                    onError("Video decoder stopped: ${error.message}")
                    onNeedKeyframe()
                }
                break
            }
            when {
                index >= 0 -> {
                    runCatching { decoder.releaseOutputBuffer(index, true) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    SessionLog.log("host", "Video decoder output format: ${decoder.outputFormat}")
                }
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
            }
        }
    }

    private fun drainImage(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        try {
            val frameWidth = width
            val frameHeight = height
            if (frameWidth <= 0 || frameHeight <= 0) return
            val plane = image.planes.getOrNull(0) ?: return
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val rowPadding = rowStride - pixelStride * frameWidth
            val paddedWidth = frameWidth + rowPadding / pixelStride
            val buffer = plane.buffer
            buffer.rewind()
            val padded = Bitmap.createBitmap(paddedWidth, frameHeight, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            val cropped = if (paddedWidth != frameWidth) {
                Bitmap.createBitmap(padded, 0, 0, frameWidth, frameHeight)
            } else {
                padded
            }
            if (cropped !== padded) padded.recycle()
            onFrame(cropped, deviceWidth, deviceHeight)
        } catch (error: Exception) {
            onError("Video frame conversion failed: ${error.message}")
        } finally {
            runCatching { image.close() }
        }
    }

    fun release() {
        synchronized(lock) {
            releaseInternal()
        }
    }

    private fun releaseInternal() {
        running.set(false)
        started = false
        decoderFailed = false
        droppedFrames = 0
        runCatching { drainThread?.join(600) }
        drainThread = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { imageReader?.close() }
        imageReader = null
        handlerThread?.quitSafely()
        handlerThread = null
    }

    private fun splitAnnexB(data: ByteArray): List<ByteArray> {
        val units = ArrayList<ByteArray>()
        var start = -1
        var index = 0
        while (index + 2 < data.size) {
            val three = data[index] == 0.toByte() &&
                data[index + 1] == 0.toByte() &&
                data[index + 2] == 1.toByte()
            val four = index + 3 < data.size &&
                data[index] == 0.toByte() &&
                data[index + 1] == 0.toByte() &&
                data[index + 2] == 0.toByte() &&
                data[index + 3] == 1.toByte()
            if (three || four) {
                if (start >= 0) units += data.copyOfRange(start, index)
                start = index + if (four) 4 else 3
                index = start
            } else {
                index++
            }
        }
        if (start in 0 until data.size) units += data.copyOfRange(start, data.size)
        return units.filter { it.isNotEmpty() }
    }

    private fun nalType(nal: ByteArray): Int {
        val header = nal.firstOrNull()?.toInt() ?: return -1
        return header and 0x1F
    }

    private fun withStartCode(nal: ByteArray): ByteArray {
        val out = ByteArray(nal.size + 4)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = 1
        System.arraycopy(nal, 0, out, 4, nal.size)
        return out
    }

    private companion object {
        const val MIME_TYPE = "video/avc"
        const val INPUT_TIMEOUT_US = 10_000L
        const val OUTPUT_TIMEOUT_US = 5_000L
        const val INPUT_ATTEMPTS = 4
        const val MAX_DROPPED_BEFORE_KEYFRAME = 4
    }
}
