package dev.veradesk.controlled

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.SessionLog
import java.util.concurrent.atomic.AtomicBoolean

/** Streams 16 kHz mono PCM microphone audio. */
class MicStreamer(
    private val context: Context,
    private val onFrame: (AudioFrame) -> Unit,
    private val onError: (String) -> Unit
) {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var streaming: Boolean = false
        private set

    fun start(): Boolean {
        if (streaming) return true
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("Microphone permission is not granted on the controlled device")
            return false
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            onError("Microphone is not available")
            return false
        }
        val recorder = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK_BYTES * 4))
                .build()
        }.getOrNull() ?: run {
            onError("Unable to create microphone recorder")
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            onError("Microphone initialization failed")
            return false
        }
        record = recorder
        running.set(true)
        streaming = true
        recorder.startRecording()
        thread = Thread({
            val buffer = ByteArray(CHUNK_BYTES)
            while (running.get()) {
                val read = runCatching {
                    recorder.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                }.getOrDefault(-1)
                if (read > 0) {
                    onFrame(AudioFrame(SAMPLE_RATE, 1, buffer.copyOf(read)))
                } else if (read < 0) {
                    SessionLog.log("mic", "Microphone read failed: $read")
                    break
                }
            }
        }, "veradesk-mic").also { it.isDaemon = true; it.start() }
        SessionLog.log("mic", "Microphone streaming started")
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
        private const val SAMPLE_RATE = 16_000
        private const val CHUNK_BYTES = 1280
    }
}
