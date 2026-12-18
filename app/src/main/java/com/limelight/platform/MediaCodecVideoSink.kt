package com.limelight.platform

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface

/**
 * Thin Kotlin hardware video decoder sink (`MediaCodec`) designed to consume
 * reassembled Annex-B access units from Rust `crates/streaming` (`UdpVideoReceiver`).
 *
 * Phase 5 replacement for legacy Java `MediaCodecDecoderRenderer.java`.
 */
class MediaCodecVideoSink(
    private val mimeType: String,
    private val width: Int,
    private val height: Int,
    private val surface: Surface,
) {
    private var codec: MediaCodec? = null
    private val bufferInfo = MediaCodec.BufferInfo()

    fun start() {
        val format = MediaFormat.createVideoFormat(mimeType, width, height)
        val decoder = MediaCodec.createDecoderByType(mimeType)
        decoder.configure(format, surface, null, 0)
        decoder.start()
        codec = decoder
    }

    fun submitAccessUnit(
        data: ByteArray,
        presentationTimeUs: Long,
        isKeyFrame: Boolean,
        isCodecConfig: Boolean = false,
    ) {
        val decoder = codec ?: return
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
    }

    private fun drainOutputs(decoder: MediaCodec) {
        while (true) {
            val outIdx = decoder.dequeueOutputBuffer(bufferInfo, 0L)
            if (outIdx >= 0) {
                decoder.releaseOutputBuffer(outIdx, true)
            } else {
                break
            }
        }
    }

    fun stop() {
        codec?.run {
            try {
                stop()
            } catch (_: Exception) {
            }
            release()
        }
        codec = null
    }
}
