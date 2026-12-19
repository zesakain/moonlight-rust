package com.limelight.platform

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface

/**
 * Low-latency hardware video decoder sink (`MediaCodec`) with unstable-bitrate resilience:
 * - Requests Android low-latency & realtime decoder priority (`KEY_LOW_LATENCY`, `KEY_PRIORITY`).
 * - Synchronizes [submitAccessUnit] and [stop] so teardown never races the depacketizer thread.
 * - On input timeout returns `false` so the depacketizer requests a fresh IDR.
 * - An independent output thread prevents a decoded picture from waiting for the next network packet.
 * - On burst catch-up (multiple decoded frames queued after jitter), drops stale intermediate
 *   frames and renders only the newest frame so latency does not snowball.
 */
class MediaCodecVideoSink(
    private val mimeType: String,
    private val width: Int,
    private val height: Int,
    private val surface: Surface,
    private val fps: Int,
) {
    private val lock = Any()
    @Volatile
    private var stopped = false
    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private var outputThread: Thread? = null
    private var outputFailed = false

    fun start() {
        synchronized(lock) {
            stopped = false
            val decoder = MediaCodec.createDecoderByType(mimeType)
            try {
                configureDecoder(decoder, withLowLatencyHints = true)
            } catch (e: Exception) {
                Log.w(TAG, "Low-latency MediaFormat hints rejected by $mimeType decoder; retrying basic format: ${e.message}")
                decoder.reset()
                configureDecoder(decoder, withLowLatencyHints = false)
            }
            decoder.start()
            codec = decoder
            outputFailed = false
            // A decoded picture may become ready after submitAccessUnit returns.
            // Keep draining even if the next network frame is delayed or lost.
            outputThread = Thread({ outputLoop() }, "MoonlightVideoOutput").also { it.start() }
        }
    }

    private fun configureDecoder(decoder: MediaCodec, withLowLatencyHints: Boolean) {
        val format = MediaFormat.createVideoFormat(mimeType, width, height)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        if (withLowLatencyHints) {
            if (Build.VERSION.SDK_INT >= 30) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            if (Build.VERSION.SDK_INT >= 23) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
            }
        }
        decoder.configure(format, surface, null, 0)
    }

    /**
     * Submits one Annex-B access unit to `MediaCodec`.
     *
     * @return `true` if queued cleanly, or `false` if the caller should return `DR_NEED_IDR` to
     * recover immediately after packet loss / bitrate spike.
     */
    fun submitAccessUnit(
        data: ByteArray,
        length: Int,
        presentationTimeUs: Long,
        isKeyFrame: Boolean,
        isCodecConfig: Boolean = false,
    ): Boolean {
        if (stopped) return true
        if (length !in 1..data.size) return false
        synchronized(lock) {
            val decoder = codec ?: return true
            if (stopped) return true
            try {
                // Drain ready outputs first to keep input buffers free during bitrate bursts.
                if (outputFailed) {
                    outputFailed = false
                    return false
                }
                drainOutputs(decoder)

                val inputIdx = decoder.dequeueInputBuffer(10_000L)
                if (inputIdx < 0) {
                    // Decoder stalled or backed up under unstable bitrate — request IDR recovery.
                    StreamDiagnostics.warnRateLimited("video_input_timeout", "MediaCodec input buffer timeout; requesting IDR")
                    return false
                }
                val inputBuf = decoder.getInputBuffer(inputIdx)
                if (inputBuf != null) {
                    if (length > inputBuf.capacity()) {
                        Log.w(TAG, "Frame (${length}B) exceeds MediaCodec buffer (${inputBuf.capacity()}B); requesting IDR")
                        decoder.queueInputBuffer(inputIdx, 0, 0, presentationTimeUs, 0)
                        return false
                    }
                    inputBuf.clear()
                    inputBuf.put(data, 0, length)
                    var flags = 0
                    if (isCodecConfig) flags = flags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    if (isKeyFrame) flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    decoder.queueInputBuffer(inputIdx, 0, length, presentationTimeUs, flags)
                } else {
                    decoder.queueInputBuffer(inputIdx, 0, 0, presentationTimeUs, 0)
                    return false
                }
                drainOutputs(decoder)
                return true
            } catch (e: MediaCodec.CodecException) {
                if (!stopped) {
                    Log.w(TAG, "MediaCodec CodecException (transient=${e.isTransient}, recoverable=${e.isRecoverable}): ${e.message}")
                    if (e.isTransient || e.isRecoverable) {
                        runCatching { decoder.flush() }
                    }
                    return false
                }
                return true
            } catch (e: IllegalStateException) {
                if (!stopped) {
                    Log.w(TAG, "MediaCodec submitAccessUnit failed: ${e.message}")
                    return false
                }
                return true
            }
        }
    }

    /**
     * Drains all decoded output buffers; if multiple frames arrived in a burst (jitter),
     * drops older frames and renders only the most recent one to keep latency low.
     */
    private fun drainOutputs(decoder: MediaCodec) {
        var pendingIdx = -1
        while (!stopped) {
            val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIdx >= 0) {
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    decoder.releaseOutputBuffer(outIdx, false)
                    continue
                }
                if (pendingIdx >= 0) {
                    // Drop stale frame so we render the latest one after a network burst.
                    decoder.releaseOutputBuffer(pendingIdx, false)
                    StreamDiagnostics.inc(StreamDiagnostics.Counter.VIDEO_STALE_OUTPUTS)
                }
                pendingIdx = outIdx
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                continue
            } else {
                break
            }
        }
        if (pendingIdx >= 0 && !stopped) {
            decoder.releaseOutputBuffer(pendingIdx, true)
            StreamDiagnostics.recordRenderedFrame()
        }
    }

    private fun outputLoop() {
        while (!stopped) {
            synchronized(lock) {
                if (stopped) return
                val decoder = codec ?: return
                if (!outputFailed) {
                    try {
                        drainOutputs(decoder)
                    } catch (e: MediaCodec.CodecException) {
                        if (e.isTransient || e.isRecoverable) {
                            runCatching { decoder.flush() }
                        }
                        outputFailed = true
                        StreamDiagnostics.warnRateLimited("video_output_codec", "MediaCodec output failed: ${e.message}")
                    } catch (e: IllegalStateException) {
                        outputFailed = true
                        StreamDiagnostics.warnRateLimited("video_output", "MediaCodec output failed: ${e.message}")
                    }
                }
            }
            try {
                Thread.sleep(3)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    fun stop() {
        stopped = true
        outputThread?.interrupt()
        outputThread = null
        synchronized(lock) {
            codec?.run {
                try {
                    stop()
                } catch (_: Exception) {
                }
                try {
                    release()
                } catch (_: Exception) {
                }
            }
            codec = null
        }
    }

    private companion object {
        const val TAG = "MoonlightVideo"
    }
}
