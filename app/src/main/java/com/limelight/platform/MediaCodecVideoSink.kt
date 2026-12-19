package com.limelight.platform

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface

/**
 * Android decoder adapter. All codec operations are serialized, but input never
 * waits for a buffer while holding the lock: the output worker must be able to
 * release buffers during a burst. Recover once with the basic codec configuration
 * before reporting a terminal failure to the session owner.
 */
class MediaCodecVideoSink(
    private val mimeType: String,
    private val width: Int,
    private val height: Int,
    private val surface: Surface,
    private val fps: Int,
    private val onFatalError: (String) -> Unit,
) {
    private val lock = Any()
    @Volatile private var stopped = false
    /**
     * Strictly gated to 1080p+ <10 Mbps unstable links.
     * Defaults to false so LAN / high-bandwidth (>10 Mbps) behavior is 100% unchanged.
     */
    @Volatile var lowBw1080pUnstableMode: Boolean = false
    /**
     * Set during transient network latency/jitter spikes (`RECOVERING` state).
     * Prevents premature 2-second decoder stall fatal teardown while waiting for an IDR.
     * Defaults to false so normal/LAN behavior is 100% untouched.
     */
    @Volatile var networkRecovering: Boolean = false
    /**
     * Client-side latest-frame-wins render interval (ms) for Ultra-Low-Bandwidth Survival Mode
     * (e.g., 66-200 ms for 5-15 FPS). Zero (default) disables pacing for zero LAN/normal overhead.
     */
    @Volatile var survivalRenderIntervalMs: Long = 0L
    private var lastSurvivalRenderMs = 0L
    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()
    private var outputThread: Thread? = null
    private var outputFailed = false
    private var fallbackUsed = false
    private var healthyRenderStartMs = 0L
    private var consecutiveTimeouts = 0
    private var lastProgressMs = 0L
    private var lastPictureSubmitMs = 0L
    private var failureReported = false

    fun start() {
        synchronized(lock) {
            stopped = false
            outputFailed = false
            fallbackUsed = false
            consecutiveTimeouts = 0
            lastProgressMs = 0L
            lastPictureSubmitMs = 0L
            failureReported = false
            codec = try {
                openDecoder(true)
            } catch (e: Exception) {
                Log.w(TAG, "Low-latency decoder start failed; retrying basic configuration", e)
                openDecoder(false)
            }
            outputThread = Thread({ outputLoop() }, "MoonlightVideoOutput").also { it.start() }
        }
    }

    private fun openDecoder(withHints: Boolean): MediaCodec {
        val decoder = MediaCodec.createDecoderByType(mimeType)
        try {
            val format = MediaFormat.createVideoFormat(mimeType, width, height)
            if (withHints) {
                format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                if (Build.VERSION.SDK_INT >= 30 &&
                    decoder.codecInfo.getCapabilitiesForType(mimeType)
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                ) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                if (Build.VERSION.SDK_INT >= 23) {
                    format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    // Run hardware decoder at maximum clock so large >30 Mbps frames do not queue up.
                    format.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                }
            }
            decoder.configure(format, surface, null, 0)
            decoder.start()
            return decoder
        } catch (e: Exception) {
            runCatching { decoder.release() }
            throw e
        }
    }

    private fun closeCodecLocked() {
        val decoder = codec ?: return
        codec = null
        runCatching { decoder.stop() }
        runCatching { decoder.release() }
    }

    // Called under lock. An IDR (including parameter sets) is required after
    // replacing a codec. Returning false tells common-c to regenerate that frame.
    private fun recoverLocked(reason: String): Boolean {
        if (stopped) return true
        Log.w(TAG, "Decoder recovery: $reason")
        if (!fallbackUsed && surface.isValid) {
            fallbackUsed = true
            closeCodecLocked()
            try {
                codec = openDecoder(false)
                outputFailed = false
                consecutiveTimeouts = 0
                lastProgressMs = 0L
                lastPictureSubmitMs = 0L
                return false
            } catch (e: Exception) {
                Log.e(TAG, "Basic decoder recovery failed", e)
            }
        }
        if (!failureReported) {
            failureReported = true
            // Do not call stopConnection on the native decode thread; the
            // activity posts the error and shuts down from its lifecycle thread.
            onFatalError("Video decoder stalled: $reason")
        }
        stopped = true
        return true
    }

    fun submitAccessUnit(
        data: ByteArray,
        length: Int,
        presentationTimeUs: Long,
        isKeyFrame: Boolean,
        isCodecConfig: Boolean = false,
    ): Boolean {
        if (stopped) return true
        if (length !in 1..data.size) return false
        val waitBudgetMs = if (lowBw1080pUnstableMode) 20L else 40L
        val deadline = SystemClock.elapsedRealtime() + waitBudgetMs
        while (!stopped) {
            synchronized(lock) {
                if (stopped) return true
                val decoder = codec ?: return true
                try {
                    if (outputFailed) return recoverLocked("output failed")
                    val now = SystemClock.elapsedRealtime()
                    // A network gap is not a decoder hang.
                    if (lastPictureSubmitMs != 0L && now - lastPictureSubmitMs > 1_000) {
                        lastProgressMs = 0L
                    }
                    val stallBudgetMs = if (networkRecovering) 10_000L else 2_000L
                    if (lastProgressMs != 0L &&
                        now - lastProgressMs > stallBudgetMs
                    ) {
                        if (networkRecovering) {
                            // During a transient network spike, flush and request an IDR instead of killing the session.
                            runCatching { decoder.flush() }
                            lastProgressMs = 0L
                            lastPictureSubmitMs = 0L
                            consecutiveTimeouts = 0
                            return false
                        }
                        return recoverLocked("no decoded output for two seconds")
                    }
                    val inputIdx = decoder.dequeueInputBuffer(0L)
                    if (inputIdx >= 0) {
                        val input = decoder.getInputBuffer(inputIdx)
                        if (input == null || length > input.capacity()) {
                            decoder.queueInputBuffer(inputIdx, 0, 0, presentationTimeUs, 0)
                            StreamDiagnostics.warnRateLimited("video_input_size", "Decoder input buffer too small for $length bytes")
                            if (++consecutiveTimeouts >= 3) return recoverLocked("input buffer too small")
                            return false
                        }
                        input.clear()
                        input.put(data, 0, length)
                        var flags = 0
                        if (isCodecConfig) flags = flags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        if (isKeyFrame) flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                        decoder.queueInputBuffer(inputIdx, 0, length, presentationTimeUs, flags)
                        if (!isCodecConfig) {
                            consecutiveTimeouts = 0
                            lastPictureSubmitMs = SystemClock.elapsedRealtime()
                            if (lastProgressMs == 0L) lastProgressMs = lastPictureSubmitMs
                            drainOutputs(decoder)
                        }
                        return true
                    }
                    // No input buffer free: drain outputs once to free buffers before waiting.
                    drainOutputs(decoder)
                    if (SystemClock.elapsedRealtime() >= deadline) {
                        StreamDiagnostics.warnRateLimited("video_input_timeout", "Decoder input buffer wait expired")
                        if (++consecutiveTimeouts >= 3) return recoverLocked("repeated input buffer timeouts")
                        return false
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Decoder submission failed", e)
                    return recoverLocked(e.message ?: "codec exception")
                }
            }
            // Release the codec lock before waiting, so output can make progress.
            try {
                Thread.sleep(1)
            } catch (_: InterruptedException) {
                return stopped
            }
        }
        return true
    }

    private fun drainOutputs(decoder: MediaCodec) {
        var pendingIdx = -1
        // On 1080p <10 Mbps unstable or Survival Mode, drain deeper (16) so latest-frame-wins
        // discards any accumulated burst backlog; LAN/high-bw stays at 8.
        val maxDrain = if (lowBw1080pUnstableMode || survivalRenderIntervalMs > 0L) 16 else 8
        try {
            repeat(maxDrain) {
                if (stopped) return@repeat
                val idx = decoder.dequeueOutputBuffer(bufferInfo, 0L)
                when {
                    idx >= 0 -> {
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            decoder.releaseOutputBuffer(idx, false)
                        } else {
                            if (pendingIdx >= 0) {
                                decoder.releaseOutputBuffer(pendingIdx, false)
                                StreamDiagnostics.inc(StreamDiagnostics.Counter.VIDEO_STALE_OUTPUTS)
                            }
                            pendingIdx = idx
                        }
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                        idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    else -> return
                }
            }
        } finally {
            if (pendingIdx >= 0) {
                if (stopped) {
                    decoder.releaseOutputBuffer(pendingIdx, false)
                } else {
                    val minInterval = survivalRenderIntervalMs
                    val nowMs = SystemClock.elapsedRealtime()
                    if (minInterval > 0L && lastSurvivalRenderMs != 0L && nowMs - lastSurvivalRenderMs < minInterval) {
                        // Survival Mode FPS collapse (5-15 FPS): skip intermediate frames without blocking decoder.
                        decoder.releaseOutputBuffer(pendingIdx, false)
                        lastProgressMs = nowMs
                        StreamDiagnostics.inc(StreamDiagnostics.Counter.VIDEO_STALE_OUTPUTS)
                    } else {
                        // RTP receive timestamps need not share Surface's clock.
                        // Explicitly display immediately, never schedule by those PTS.
                        decoder.releaseOutputBuffer(pendingIdx, System.nanoTime())
                        lastProgressMs = nowMs
                        if (minInterval > 0L) lastSurvivalRenderMs = nowMs
                        if (fallbackUsed) {
                            if (healthyRenderStartMs == 0L) {
                                healthyRenderStartMs = nowMs
                            } else if (nowMs - healthyRenderStartMs >= 30_000L) {
                                // Sustained healthy rendering resets recovery budget for long sessions.
                                fallbackUsed = false
                                healthyRenderStartMs = 0L
                            }
                        }
                        StreamDiagnostics.recordRenderedFrame()
                    }
                }
            }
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
                    } catch (e: Exception) {
                        outputFailed = true
                        StreamDiagnostics.warnRateLimited("video_output", "Decoder output failed: ${e.message}")
                    }
                }
            }
            try {
                Thread.sleep(4)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /**
     * Flushes stale queued frames inside MediaCodec before resyncing on a new IDR keyframe.
     * Only called during sustained backlog recovery; never invoked on healthy LAN streams.
     */
    fun flushForKeyframe() {
        if (stopped) return
        synchronized(lock) {
            if (stopped) return
            val decoder = codec ?: return
            try {
                decoder.flush()
                consecutiveTimeouts = 0
                lastProgressMs = 0L
                lastPictureSubmitMs = 0L
            } catch (e: Exception) {
                Log.w(TAG, "Decoder flushForKeyframe failed: ${e.message}")
                outputFailed = true
            }
        }
    }

    fun stop() {
        stopped = true
        outputThread?.interrupt()
        outputThread = null
        synchronized(lock) {
            closeCodecLocked()
        }
    }

    private companion object {
        const val TAG = "MoonlightVideo"
    }
}
