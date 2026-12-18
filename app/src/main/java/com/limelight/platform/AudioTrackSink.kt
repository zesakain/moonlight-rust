package com.limelight.platform

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack

/**
 * Thin Kotlin low-latency PCM audio output sink (`AudioTrack`) with instant client mute toggle.
 *
 * Phase 5 replacement for legacy Java `AndroidAudioRenderer.java`.
 */
class AudioTrackSink(
    private val sampleRateHz: Int = 48_000,
    private val channelCount: Int = 2,
) {
    @Volatile
    var muted: Boolean = false

    private var track: AudioTrack? = null

    fun start() {
        val channelMask = if (channelCount == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(1920)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRateHz)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack.play()
        track = audioTrack
    }

    fun writePcm(samples: ShortArray) {
        if (muted || AudioMuteState.clientAudioMuted) return
        track?.write(samples, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    fun stop() {
        track?.run {
            try {
                stop()
            } catch (_: Exception) {
            }
            release()
        }
        track = null
    }
}
