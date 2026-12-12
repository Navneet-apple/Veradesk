package dev.veradesk.host

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.veradesk.core.AudioFrame
import dev.veradesk.core.SessionLog

/** Plays remote PCM audio. Recreates the track if the format changes. */
class AudioPlayer(
    private val usage: Int = AudioAttributes.USAGE_MEDIA,
    private val contentType: Int = AudioAttributes.CONTENT_TYPE_MUSIC
) {

    private var track: AudioTrack? = null
    private var sampleRate = 0
    private var channels = 0

    @Synchronized
    fun write(frame: AudioFrame) {
        if (frame.pcm.isEmpty()) return
        if (track == null || frame.sampleRate != sampleRate || frame.channels != channels) {
            release()
            sampleRate = frame.sampleRate
            channels = frame.channels.coerceIn(1, 2)
        }
        val current = track ?: createTrack() ?: return
        runCatching { current.write(frame.pcm, 0, frame.pcm.size, AudioTrack.WRITE_BLOCKING) }
    }

    private fun createTrack(): AudioTrack? {
        val channelMask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            SessionLog.log("audio", "AudioTrack buffer unavailable (${sampleRate}Hz/${channels}ch)")
            return null
        }
        val bufferSize = maxOf(minBuffer, 16 * 1024)
        val created = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(contentType)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.onFailure {
            SessionLog.log("audio", "AudioTrack create failed: ${it.message}")
        }.getOrNull() ?: return null
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            SessionLog.log("audio", "AudioTrack not initialized (${sampleRate}Hz/${channels}ch)")
            runCatching { created.release() }
            return null
        }
        runCatching { created.play() }
            .onFailure { SessionLog.log("audio", "AudioTrack play failed: ${it.message}") }
        SessionLog.log("audio", "Playing ${sampleRate}Hz/${channels}ch")
        track = created
        return created
    }

    @Synchronized
    fun stop() {
        release()
    }

    private fun release() {
        track?.let { audio ->
            runCatching { audio.stop() }
            runCatching { audio.release() }
        }
        track = null
    }
}
