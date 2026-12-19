package com.limelight.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import com.limelight.platform.StreamDiagnostics.Counter

/**
 * Low-latency PCM audio output (`AudioTrack`) fed by the native Opus decoder in `callbacks.c`.
 *
 * Audio path actually used by a live session:
 * host capture → RTP/UDP (moonlight-common-c `AudioStream.c`) → decrypt (AES-GCM/CBC) → FEC queue
 * → `opus_multistream_decode` (`callbacks.c`) → `MoonBridge.bridgeArPlaySample` → [writePcm].
 *
 * Writes are nonblocking where supported, so a stalled AudioTrack cannot hold
 * the native audio decoder or prevent disconnect. Partial writes are counted;
 * when its bounded buffer is full, stale unsent PCM is discarded.
 */
class AudioTrackSink(
    private val sampleRateHz: Int = 48_000,
    private val channelCount: Int = 2,
    private val samplesPerFrame: Int = 240,
    context: Context? = null,
) {
    @Volatile
    var muted: Boolean = false

    private val lock = Any()
    @Volatile
    private var stopped: Boolean = false
    private var track: AudioTrack? = null
    private val audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private fun channelMask(): Int = when (channelCount) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        4 -> AudioFormat.CHANNEL_OUT_QUAD
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        else -> throw IllegalArgumentException("Unsupported channel count $channelCount")
    }

    fun start() {
        val mask = channelMask()
        val minBuf = AudioTrack.getMinBufferSize(sampleRateHz, mask, AudioFormat.ENCODING_PCM_16BIT)
        require(minBuf > 0) { "AudioTrack.getMinBufferSize failed ($minBuf) rate=$sampleRateHz ch=$channelCount" }
        val frameBytes = samplesPerFrame * channelCount * 2
        // Roughly 12 frames (60 ms at 5 ms/frame) of jitter headroom for unstable Wi-Fi/Tailscale.
        val bufferBytes = maxOf(minBuf * 2, frameBytes * 12)

        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRateHz)
            .setChannelMask(mask)
            .build()
        val audioTrack = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val builder = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            builder.build()
        } else {
            AudioTrack(
                attributes,
                format,
                bufferBytes,
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE,
            )
        }
        check(audioTrack.state == AudioTrack.STATE_INITIALIZED) {
            "AudioTrack failed to initialize (state=${audioTrack.state})"
        }

        requestAudioFocus()
        audioTrack.play()
        synchronized(lock) {
            stopped = false
            track = audioTrack
        }
        val actualBufferBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioTrack.bufferSizeInFrames * channelCount * 2
        } else {
            bufferBytes
        }
        StreamDiagnostics.audioTrackInfo =
            "rate=${sampleRateHz}Hz ch=$channelCount bufferBytes=$actualBufferBytes " +
                "minBuf=$minBuf frameSamples=$samplesPerFrame playState=${audioTrack.playState}"
        Log.i(TAG, "AudioTrack started: ${StreamDiagnostics.audioTrackInfo}")
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT < 26) return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change ->
                // Streaming must keep playing through transient loss (notifications); just record it.
                Log.i(TAG, "audio focus change=$change")
            }
            .build()
        val result = am.requestAudioFocus(req)
        focusRequest = req
        Log.i(TAG, "audio focus request result=$result")
    }

    /** Called on the native audio thread with one decoded interleaved 16-bit PCM frame. */
    fun writePcm(samples: ShortArray) {
        StreamDiagnostics.inc(Counter.AUDIO_PCM_CALLBACKS)
        if (stopped) return
        if (muted || AudioMuteState.clientAudioMuted) {
            StreamDiagnostics.inc(Counter.AUDIO_MUTED_DROPS)
            return
        }
        synchronized(lock) {
            if (stopped) return
            val t = track ?: run {
                StreamDiagnostics.inc(Counter.AUDIO_SAMPLES_DISCARDED, samples.size.toLong())
                return
            }
            StreamDiagnostics.inc(Counter.AUDIO_SAMPLES_DELIVERED, samples.size.toLong())
            var offset = 0
            while (offset < samples.size && !stopped) {
                val written = try {
                    if (Build.VERSION.SDK_INT >= 23) {
                        t.write(samples, offset, samples.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                    } else {
                        t.write(samples, offset, samples.size - offset)
                    }
                } catch (e: IllegalStateException) {
                    if (!stopped) {
                        StreamDiagnostics.inc(Counter.AUDIO_WRITE_ERRORS)
                        StreamDiagnostics.warnRateLimited("audio_ise", "AudioTrack.write IllegalStateException: ${e.message}")
                    }
                    return
                }
                StreamDiagnostics.inc(Counter.AUDIO_TRACK_WRITES)
                if (written < 0) {
                    StreamDiagnostics.inc(Counter.AUDIO_WRITE_ERRORS)
                    StreamDiagnostics.warnRateLimited("audio_write", "AudioTrack.write error code=$written")
                    StreamDiagnostics.inc(Counter.AUDIO_SAMPLES_DISCARDED, (samples.size - offset).toLong())
                    return
                }
                if (written == 0) {
                    StreamDiagnostics.inc(Counter.AUDIO_SAMPLES_DISCARDED, (samples.size - offset).toLong())
                    StreamDiagnostics.warnRateLimited("audio_stall", "AudioTrack buffer full; dropping unsent PCM")
                    return
                }
                if (written < samples.size - offset) StreamDiagnostics.inc(Counter.AUDIO_PARTIAL_WRITES)
                StreamDiagnostics.inc(Counter.AUDIO_SAMPLES_WRITTEN, written.toLong())
                offset += written
            }
        }
    }

    fun underruns(): Int = synchronized(lock) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) track?.underrunCount ?: 0 else 0
    }

    fun stop() {
        stopped = true
        synchronized(lock) {
            track?.run {
                val underrunTotal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) underrunCount else 0
                Log.i(TAG, "AudioTrack stopping: underruns=$underrunTotal")
                try {
                    stop()
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "AudioTrack.stop failed", e)
                }
                try {
                    release()
                } catch (_: Exception) {
                }
            }
            track = null
        }
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest?.let { audioManager?.abandonAudioFocusRequest(it) }
        }
        focusRequest = null
    }

    private companion object {
        const val TAG = "MoonlightAudio"
    }
}
