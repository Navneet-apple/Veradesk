package dev.veradesk.core

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Wire-level frame types. JSON envelopes carry commands, events and errors. */
object WireType {
    const val JSON: Byte = 1
    const val SCREEN: Byte = 2
    const val CAMERA: Byte = 3
    const val AUDIO: Byte = 4
    const val SYSTEM_AUDIO: Byte = 5
    const val VIDEO: Byte = 6
}

object Kind {
    const val CMD = "cmd"
    const val EVT = "evt"
    const val ERR = "err"
}

/** Host -> controlled command names. */
object Cmd {
    const val SCREEN_START = "screen_start"
    const val SCREEN_CONFIG = "screen_config"
    const val SCREEN_STOP = "screen_stop"
    const val SCREEN_AUDIO_START = "screen_audio_start"
    const val SCREEN_AUDIO_STOP = "screen_audio_stop"
    const val CAMERA_START = "camera_start"
    const val CAMERA_STOP = "camera_stop"
    const val MIC_START = "mic_start"
    const val MIC_STOP = "mic_stop"
    const val INPUT_TAP = "input_tap"
    const val INPUT_SWIPE = "input_swipe"
    const val INPUT_MOTION = "input_motion"
    const val INPUT_TEXT = "input_text"
    const val INPUT_KEY = "input_key"
    const val WAKE_DEVICE = "wake_device"
    const val SET_DISPLAY_POWER = "set_display_power"
    const val REQUEST_KEYFRAME = "request_keyframe"
    const val SCREEN_COMPAT = "screen_compat"
    const val SCREEN_POWER = "screen_power"
    const val INFO_GET = "info_get"
    const val APPS_GET = "apps_get"
    const val FILES_LIST = "files_list"
    const val FILE_GET = "file_get"
    const val NOTIFICATIONS_GET = "notifications_get"
    const val CLIPBOARD_GET = "clipboard_get"
    const val CLIPBOARD_SET = "clipboard_set"
    const val TERMINAL_OPEN = "terminal_open"
    const val TERMINAL_INPUT = "terminal_input"
    const val TERMINAL_RESIZE = "terminal_resize"
    const val TERMINAL_CLOSE = "terminal_close"
    const val SYSTEM = "system"
    const val PING = "ping"
    const val DISCONNECT = "disconnect"
}

/** Controlled -> host event names. */
object Ev {
    const val STATUS = "status"
    const val INFO = "info"
    const val APPS = "apps"
    const val FILE_LIST = "file_list"
    const val FILE_DATA = "file_data"
    const val NOTIFICATIONS = "notifications"
    const val CLIPBOARD = "clipboard"
    const val TERMINAL = "terminal"
    const val PONG = "pong"
    const val PROJECTION = "projection"
    const val DISPLAY_RESIZE = "display_resize"
    const val CAPTURE_MODE = "capture_mode"
    const val DISPLAY_POWER = "display_power"
}

object Capability {
    const val SCREEN = "screen"
    const val INPUT = "input"
    const val CAMERA = "camera"
    const val MIC = "mic"
    const val DEVICE = "device"
    const val FILES = "files"
    const val SYSTEM = "system"
    const val NOTIFICATIONS = "notifications"
    const val CLIPBOARD = "clipboard"
    const val SCREEN_AUDIO = "screenaudio"
    const val TERMINAL = "terminal"

    val all = listOf(
        SCREEN,
        SCREEN_AUDIO,
        INPUT,
        CAMERA,
        MIC,
        DEVICE,
        FILES,
        SYSTEM,
        NOTIFICATIONS,
        CLIPBOARD,
        TERMINAL
    )
}

data class ScreenFrame(
    val deviceWidth: Int,
    val deviceHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val jpeg: ByteArray
)

/**
 * Privileged H.264 capture frame produced by the root daemon's MediaCodec
 * encoder. [config] marks an SPS/PPS codec-config buffer, [keyframe] marks an
 * IDR access unit. The host feeds these to its own MediaCodec decoder.
 */
data class VideoFrame(
    val deviceWidth: Int,
    val deviceHeight: Int,
    val width: Int,
    val height: Int,
    val keyframe: Boolean,
    val config: Boolean,
    val data: ByteArray
)

data class CameraFrame(
    val width: Int,
    val height: Int,
    val facing: String,
    val jpeg: ByteArray
)

data class AudioFrame(
    val sampleRate: Int,
    val channels: Int,
    val pcm: ByteArray
)

object Frames {

    const val MAX_FRAME_BYTES = 24 * 1024 * 1024
    const val MAX_FILE_BYTES = 6 * 1024 * 1024

    fun json(kind: String, name: String, data: JSONObject = JSONObject()): ByteArray {
        return JSONObject()
            .put("kind", kind)
            .put("name", name)
            .put("data", data)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    fun command(name: String, data: JSONObject = JSONObject()): ByteArray = json(Kind.CMD, name, data)
    fun event(name: String, data: JSONObject = JSONObject()): ByteArray = json(Kind.EVT, name, data)
    fun error(message: String): ByteArray = json(Kind.ERR, "error", JSONObject().put("message", message))

    fun parse(bytes: ByteArray): JSONObject = JSONObject(String(bytes, Charsets.UTF_8))

    fun screen(frame: ScreenFrame): ByteArray {
        val buffer = ByteBuffer.allocate(16 + frame.jpeg.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(frame.deviceWidth)
        buffer.putInt(frame.deviceHeight)
        buffer.putInt(frame.imageWidth)
        buffer.putInt(frame.imageHeight)
        buffer.put(frame.jpeg)
        val payload = buffer.array()
        val out = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    fun unpackScreen(payload: ByteArray): ScreenFrame {
        val buffer = binaryBuffer(payload)
        val deviceWidth = buffer.int
        val deviceHeight = buffer.int
        val imageWidth = buffer.int
        val imageHeight = buffer.int
        val jpeg = ByteArray(buffer.remaining())
        buffer.get(jpeg)
        return ScreenFrame(deviceWidth, deviceHeight, imageWidth, imageHeight, jpeg)
    }

    fun video(frame: VideoFrame): ByteArray {
        val buffer = ByteBuffer.allocate(20 + frame.data.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(frame.deviceWidth)
        buffer.putInt(frame.deviceHeight)
        buffer.putInt(frame.width)
        buffer.putInt(frame.height)
        var flags = 0
        if (frame.keyframe) flags = flags or 1
        if (frame.config) flags = flags or 2
        buffer.putInt(flags)
        buffer.put(frame.data)
        val payload = buffer.array()
        val out = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    fun unpackVideo(payload: ByteArray): VideoFrame {
        val buffer = binaryBuffer(payload)
        val deviceWidth = buffer.int
        val deviceHeight = buffer.int
        val width = buffer.int
        val height = buffer.int
        val flags = buffer.int
        val data = ByteArray(buffer.remaining())
        buffer.get(data)
        return VideoFrame(
            deviceWidth = deviceWidth,
            deviceHeight = deviceHeight,
            width = width,
            height = height,
            keyframe = flags and 1 != 0,
            config = flags and 2 != 0,
            data = data
        )
    }

    fun camera(frame: CameraFrame): ByteArray {
        val facing = frame.facing.toByteArray(Charsets.UTF_8)
        val buffer = ByteBuffer.allocate(12 + facing.size + frame.jpeg.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(frame.width)
        buffer.putInt(frame.height)
        buffer.putInt(facing.size)
        buffer.put(facing)
        buffer.put(frame.jpeg)
        val payload = buffer.array()
        val out = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    fun unpackCamera(payload: ByteArray): CameraFrame {
        val buffer = binaryBuffer(payload)
        val width = buffer.int
        val height = buffer.int
        val facingLength = buffer.int
        val facing = ByteArray(facingLength)
        buffer.get(facing)
        val jpeg = ByteArray(buffer.remaining())
        buffer.get(jpeg)
        return CameraFrame(width, height, String(facing, Charsets.UTF_8), jpeg)
    }

    fun audio(frame: AudioFrame): ByteArray {
        val buffer = ByteBuffer.allocate(8 + frame.pcm.size).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(frame.sampleRate)
        buffer.putInt(frame.channels)
        buffer.put(frame.pcm)
        val payload = buffer.array()
        val out = ByteBuffer.allocate(4 + payload.size).order(ByteOrder.BIG_ENDIAN)
        out.putInt(payload.size)
        out.put(payload)
        return out.array()
    }

    fun unpackAudio(payload: ByteArray): AudioFrame {
        val buffer = binaryBuffer(payload)
        val sampleRate = buffer.int
        val channels = buffer.int
        val pcm = ByteArray(buffer.remaining())
        buffer.get(pcm)
        return AudioFrame(sampleRate, channels, pcm)
    }

    private fun binaryBuffer(payload: ByteArray): ByteBuffer {
        val buffer = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        if (payload.size >= 4 && buffer.getInt(0) == payload.size - 4) {
            buffer.position(4)
        }
        return buffer
    }
}
