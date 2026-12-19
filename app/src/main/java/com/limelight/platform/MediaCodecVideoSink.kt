package com.limelight.platform

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface

/**
 * Hardware video decoder sink (`MediaCodec`) fed by `MoonBridge.bridgeDrSubmitDecodeUnit`.
 *
 * Synchronizes [submitAccessUnit] and [stop] with a lock so `MoonBridge.stopConnection()` cannot
 * stop/release the codec while the native video depacketizer thread is mid-`queueInputBuffer()`.
 */
class MediaCodecVideoSink(
    private val mimeType: String,
    private val width: Int,
    private val height: Int,
    private val surface: Surface,
) {
    private val lock = Any()
    @Volatile
    private var stopped = false
    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()

    fun start() {
        synchronized(lock) {
            stopped = false
            val format = MediaFormat.createVideoFormat(mimeType, width, height)
            val decoder = MediaCodec.createDecoderByType(mimeType)
            decoder.configure(format, surface, null, 0)
            decoder.start()
            codec = decoder
        }
    }

    fun submitAccessUnit(
        data: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean,
        isCodecConfig: Boolean = false,
    ) {
        if (stopped) return
        synchronized(lock) {
            val decoder = codec ?: return
            if (stopped) return
            try {
                val inputIdx = decoder.dequeueInputBuffer(5_000L)
                if (inputIdx >= 0) {
                    val inputBuf = decoder.getInputBuffer(inputIdx)
                    if (inputBuf != null) {
                        inputBuf.clear()
                        inputBuf.put(data)
                        var flags = 0
                        if (isCodecConfig) flags = flags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                        if (isKeyFrame) flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                        decoder.queueInputBuffer(inputIdx, 0, data.size, presentationTimeUs, flags)
                    }
                }
                drainOutputs(decoder)
            } catch (e: IllegalStateException) {
                if (!stopped) {
                    Log.w(TAG, "MediaCodec submitAccessUnit failed: ${e.message}")
                }
            }
        }
    }

    private fun drainOutputs(decoder: MediaCodec) {
        while (!stopped) {
            val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIdx >= 0) {
                decoder.releaseOutputBuffer(outIdx, true)
            } else {
                break
            }
        }
    }

    fun stop() {
        stopped = true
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
