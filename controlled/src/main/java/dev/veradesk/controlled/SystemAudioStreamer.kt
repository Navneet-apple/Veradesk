package dev.veradesk.controlled

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.SessionLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures device playback (media/game audio) through the MediaProjection token.
 *
 * This is deliberately separate from [MicStreamer]: starting the screen stream
 * shares system audio, while the microphone stream stays opt-in. Android only
 * exposes apps that allow playback capture, so this is best-effort by design.
 */
class SystemAudioStreamer(
    private val context: Context,
    private val onFrame: (AudioFrame) -> Unit,
    private val onError: (String) -> Unit
) {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var sampleRate = 44_100
    private var channels = 2
    private val running = AtomicBoolean(false)

    @Volatile
    var streaming: Boolean = false
        private set

    fun start(projection: MediaProjection): Boolean {
        if (streaming) return true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("Microphone permission is required to share system audio")
            return false
        }
        if (tryStart(projection, 2)) return true
        if (tryStart(projection, 1)) return true
        onError("System audio capture is not supported for this device or app")
        return false
    }

    private fun tryStart(projection: MediaProjection, channelCount: Int): Boolean {
        val channelMask = if (channelCount == 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) return false

        val config = runCatching {
            AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
        }.getOrNull() ?: return false

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()

        val recorder = runCatching {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK_BYTES * 4))
                .setAudioPlaybackCaptureConfig(config)
                .build()
        }.getOrNull() ?: return false

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return false
        }

        val started = runCatching { recorder.startRecording() }.isSuccess
        if (!started) {
            runCatching { recorder.release() }
            return false
        }

        record = recorder
        channels = channelCount
        streaming = true
        running.set(true)
        thread = Thread({
            val buffer = ByteArray(CHUNK_BYTES)
            while (running.get()) {
                val read = runCatching {
                    recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                }.getOrDefault(-1)
                if (read > 0) {
                    onFrame(AudioFrame(sampleRate, channels, buffer.copyOf(read)))
                } else if (read < 0) {
                    SessionLog.log("audio", "System audio read failed: $read")
                    break
                }
            }
        }, "veradesk-system-audio").also {
            it.isDaemon = true
            it.start()
        }
        SessionLog.log("audio", "System audio capture started ($channelCount channel)")
        return true
    }

    fun stop() {
        running.set(false)
        streaming = false
        runCatching { record?.stop() }
        runCatching { thread?.join(500) }
        runCatching { record?.release() }
        thread = null
        record = null
    }

    companion object {
        private const val CHUNK_BYTES = 4096
    }
}
