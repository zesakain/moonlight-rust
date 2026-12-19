package com.limelight.platform

import android.util.Log
import com.limelight.nvstream.jni.MoonBridge
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe rolling-window meter computing input `Kbps` and `PPS` from actual
 * transmitted packets without resetting mid-window or dropping to 0 on reads.
 */
class InputBandwidthMeter(private val windowMs: Long = 500L) {
    data class Sample(val kbps: Int, val pps: Int)

    private var windowStartMs = 0L
    private var windowBytes = 0L
    private var windowPackets = 0L
    private var lastSample = Sample(0, 0)

    @Synchronized
    fun record(wireBytes: Int, nowMs: Long): Sample? {
        if (wireBytes <= 0) return null
        if (windowStartMs == 0L) {
            windowStartMs = nowMs
        }
        windowBytes += wireBytes.toLong()
        windowPackets += 1L
        return rollIfDueLocked(nowMs)
    }

    /** Returns a sample only when a window rolls, avoiding premature 0 resets mid-window. */
    @Synchronized
    fun snapshotIfRolled(nowMs: Long): Sample? {
        if (windowStartMs == 0L) return null
        return rollIfDueLocked(nowMs)
    }

    /** Returns the latest completed sample (rolling if due) for direct callers and unit tests. */
    @Synchronized
    fun snapshot(nowMs: Long): Sample {
        if (windowStartMs != 0L) {
            rollIfDueLocked(nowMs)
        }
        return lastSample
    }

    @Synchronized
    fun reset() {
        windowStartMs = 0L
        windowBytes = 0L
        windowPackets = 0L
        lastSample = Sample(0, 0)
    }

    private fun rollIfDueLocked(nowMs: Long): Sample? {
        val elapsedMs = nowMs - windowStartMs
        if (elapsedMs < windowMs || elapsedMs <= 0L) return null
        val kbps = ((windowBytes * 8_000L) / (elapsedMs * 1_000L)).toInt().coerceAtLeast(0)
        val pps = ((windowPackets * 1_000L) / elapsedMs).toInt().coerceAtLeast(0)
        lastSample = Sample(kbps, pps)
        windowStartMs = nowMs
        windowBytes = 0L
        windowPackets = 0L
        return lastSample
    }
}

/**
 * Structured runtime diagnostics for the streaming session (input + audio + lifecycle).
 *
 * Every pipeline stage increments its own counter so a silent drop can be located without a
 * debugger: touch → generated events → Rust packets → sink availability → JNI call → native queue
 * → audio decode → PCM delivery → AudioTrack write.
 *
 * Nothing here records keys, certificates, tokens or other session secrets.
 */
object StreamDiagnostics {
    const val TAG = "MoonlightDiag"

    enum class Counter(val label: String) {
        // Input pipeline
        TOUCH_EVENTS("touch events received"),
        INPUT_EVENTS_GENERATED("input events generated (dispatcher)"),
        RUST_PACKETS("rust dispatch packets produced"),
        SINK_AVAILABLE("input sink available"),
        SINK_UNAVAILABLE_DROPS("packets DROPPED (sink unavailable)"),
        JNI_INPUT_CALLS("JNI input calls executed"),
        JNI_INPUT_ERRORS("JNI input calls that threw"),
        RUST_ENGINE_FALLBACKS("Rust engine unavailable → Kotlin fallback"),
        INPUT_RATE_LIMITED_DROPS("input packets capped by <300 Kbps guard"),
        // Audio pipeline
        AUDIO_SETUP_CALLS("audio setup() calls"),
        AUDIO_SETUP_FAILURES("audio setup() failures"),
        AUDIO_PCM_CALLBACKS("PCM callbacks from native decoder"),
        AUDIO_SAMPLES_DELIVERED("PCM samples delivered to sink"),
        AUDIO_MUTED_DROPS("PCM callbacks dropped (muted)"),
        AUDIO_TRACK_WRITES("AudioTrack write() calls"),
        AUDIO_PARTIAL_WRITES("AudioTrack partial writes"),
        AUDIO_WRITE_ERRORS("AudioTrack write() errors"),
        AUDIO_SAMPLES_WRITTEN("samples accepted by AudioTrack"),
        AUDIO_SAMPLES_DISCARDED("samples discarded (buffer full)"),
        VIDEO_STALE_OUTPUTS("stale decoded frames dropped"),
        VIDEO_QUEUE_RECOVERIES("video decode queue latency recoveries"),
        // Lifecycle
        STATE_TRANSITIONS("session state transitions"),
    }

    private val counters = Counter.values().associateWith { AtomicLong(0) }
    private val transitions = ConcurrentLinkedDeque<String>()
    private val lastLogMs = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Volatile
    var sessionState: String = "IDLE"
        private set

    @Volatile
    var audioTrackInfo: String = "none"

    // Live video & network metrics for the in-stream Performance Overlay
    @Volatile var videoWidth: Int = 0
    @Volatile var videoHeight: Int = 0
    @Volatile var videoTargetFps: Int = 0
    @Volatile var videoBitrateKbps: Int = 0
    @Volatile var configuredBitrateKbps: Int = 0
    @Volatile var nextBitrateKbps: Int = 0
    @Volatile var videoCodecName: String = "—"
    @Volatile var hdrActive: Boolean = false
    @Volatile var connectionPoor: Boolean = false
    @Volatile var survivalActive: Boolean = false
    @Volatile var recoveringStatus: String = ""
    @Volatile var idrRequests: Int = 0
    @Volatile var liveFps: Int = 0
    @Volatile var lastSubmitMs: Float = 0f
    // Separate standalone input channel telemetry (never mixed with video target bitrate).
    private val inputMeter = InputBandwidthMeter(windowMs = 500L)
    @Volatile var inputKbps: Int = 0
    @Volatile var inputPeakKbps: Int = 0
    @Volatile var inputPps: Int = 0
    // BBR-inspired client-side baseline RTT & queuing inflation telemetry.
    @Volatile var rtPropMs: Int = 0
    @Volatile var rttRatio: Float = 1.0f

    @Volatile private var lastRenderedAtMs = 0L
    private var frameWindowStartMs = 0L
    private var frameWindowCount = 0

    fun recordVideoConfig(
        width: Int,
        height: Int,
        targetFps: Int,
        bitrateKbps: Int,
        codec: String,
        hdr: Boolean,
        configuredCapKbps: Int = configuredBitrateKbps,
    ) {
        videoWidth = width
        videoHeight = height
        videoTargetFps = targetFps
        videoBitrateKbps = bitrateKbps
        if (configuredCapKbps > 0) configuredBitrateKbps = configuredCapKbps
        videoCodecName = codec
        hdrActive = hdr
    }

    fun recordVideoSubmission(durationMs: Float) {
        lastSubmitMs = durationMs
    }

    fun recordInputBandwidth(kbps: Int, pps: Int) {
        inputKbps = kbps.coerceAtLeast(0)
        inputPps = pps.coerceAtLeast(0)
        if (inputKbps > inputPeakKbps) inputPeakKbps = inputKbps
    }

    /** Records an actual input packet sent over the active transport (Stream or Controller-Only). */
    fun recordInputPacketSent(wireBytes: Int) {
        val nowMs = try {
            android.os.SystemClock.elapsedRealtime()
        } catch (_: Throwable) {
            System.nanoTime() / 1_000_000L
        }
        val rolled = inputMeter.record(wireBytes, nowMs)
        if (rolled != null) {
            recordInputBandwidth(rolled.kbps, rolled.pps)
        } else if (inputKbps == 0 && inputPps == 0 && wireBytes > 0) {
            // Immediate first-window feedback so overlay never lags at 0 on initial bursts.
            recordInputBandwidth(
                kbps = ((wireBytes * 8L) / 500L).toInt().coerceAtLeast(1),
                pps = 2,
            )
        }
    }

    fun recordBbrEstimate(rtProp: Int, ratio: Float) {
        rtPropMs = rtProp.coerceAtLeast(0)
        rttRatio = if (ratio.isFinite()) ratio.coerceAtLeast(1.0f) else 1.0f
    }

    fun recordRenderedFrame() {
        val now = android.os.SystemClock.elapsedRealtime()
        lastRenderedAtMs = now
        if (frameWindowStartMs == 0L) {
            frameWindowStartMs = now
            frameWindowCount = 1
            return
        }
        frameWindowCount++
        val elapsed = now - frameWindowStartMs
        if (elapsed >= 1000L) {
            liveFps = ((frameWindowCount * 1000L) / elapsed).toInt()
            frameWindowStartMs = now
            frameWindowCount = 0
        }
    }

    fun lastFrameAgeMs(): Long {
        val last = lastRenderedAtMs
        if (last == 0L) return 0L
        return (android.os.SystemClock.elapsedRealtime() - last).coerceAtLeast(0L)
    }

    fun perfOverlayText(): String {
        val isLive = sessionState == "CONNECTED"
        val rttPacked = if (isLive) {
            try { MoonBridge.getEstimatedRttInfo() } catch (_: Throwable) { -1L }
        } else {
            -1L
        }
        val rttText = if (rttPacked >= 0L) {
            val rtt = (rttPacked ushr 32).toInt()
            val jitter = (rttPacked and 0xFFFF_FFFFL).toInt()
            "${rtt}ms (±${jitter}ms)"
        } else {
            "—"
        }
        val pending = if (isLive) {
            try { MoonBridge.getPendingVideoFrames() } catch (_: Throwable) { 0 }
        } else {
            0
        }
        val hdrTag = if (hdrActive) " HDR" else ""
        val survTag = if (survivalActive) " SURVIVAL" else ""
        val netTag = if (connectionPoor) " ⚠POOR" else ""
        val recTag = if (recoveringStatus.isNotEmpty()) " · ↻ $recoveringStatus" else ""
        val recentFps = if (android.os.SystemClock.elapsedRealtime() - lastRenderedAtMs > 1500) 0 else liveFps
        val fpsPart = if (videoTargetFps > 0) "$recentFps/$videoTargetFps FPS" else "$recentFps FPS"
        val resPart = if (videoWidth > 0) "${videoWidth}×${videoHeight}" else "—"
        val rateText = if (videoBitrateKbps in 1..999) {
            "${videoBitrateKbps} kbps"
        } else {
            "${"%.2f".format(videoBitrateKbps / 1000f)} Mbps"
        }
        val capText = if (configuredBitrateKbps > 0 && configuredBitrateKbps != videoBitrateKbps) {
            " (Cap: ${"%.1f".format(configuredBitrateKbps / 1000f)}M)"
        } else ""
        val next = if (nextBitrateKbps > 0 && nextBitrateKbps != videoBitrateKbps) {
            val nextFmt = if (nextBitrateKbps < 1000) "${nextBitrateKbps}k" else "${"%.2f".format(nextBitrateKbps / 1000f)}M"
            " · Next: $nextFmt"
        } else ""
        val nowMs = android.os.SystemClock.elapsedRealtime()
        inputMeter.snapshotIfRolled(nowMs)?.let { rolled ->
            recordInputBandwidth(rolled.kbps, rolled.pps)
        }
        val inputPart = "In: ${inputKbps}k (${inputPps}pps)"
        val bbrPart = if (rtPropMs > 0) " (min ${rtPropMs}ms ×${"%.2f".format(rttRatio)})" else ""
        return "$resPart · $fpsPart · $videoCodecName$hdrTag$survTag$netTag$recTag\n" +
            "Vid: $rateText$capText · $inputPart · RTT: $rttText$bbrPart · Sub: ${"%.1f".format(lastSubmitMs)}ms · Q: $pending · IDR: $idrRequests$next"
    }

    fun inc(counter: Counter, by: Long = 1L) {
        counters.getValue(counter).addAndGet(by)
    }

    fun get(counter: Counter): Long = counters.getValue(counter).get()

    fun reset() {
        counters.values.forEach { it.set(0) }
        transitions.clear()
        sessionState = "IDLE"
        audioTrackInfo = "none"
        videoWidth = 0
        videoHeight = 0
        videoTargetFps = 0
        videoBitrateKbps = 0
        configuredBitrateKbps = 0
        nextBitrateKbps = 0
        videoCodecName = "—"
        hdrActive = false
        connectionPoor = false
        survivalActive = false
        recoveringStatus = ""
        idrRequests = 0
        liveFps = 0
        lastSubmitMs = 0f
        inputMeter.reset()
        inputKbps = 0
        inputPeakKbps = 0
        inputPps = 0
        rtPropMs = 0
        rttRatio = 1.0f
        lastRenderedAtMs = 0L
        frameWindowStartMs = 0L
        frameWindowCount = 0
    }

    fun transition(state: String, detail: String = "") {
        sessionState = state
        inc(Counter.STATE_TRANSITIONS)
        val line = "${System.currentTimeMillis() % 100_000_000}ms $state ${detail}".trim()
        transitions.addLast(line)
        while (transitions.size > 40) transitions.pollFirst()
        Log.i(TAG, "session state -> $state $detail")
    }

    /** Logs at most once per [intervalMs] per [key] to keep Logcat usable under 1 kHz input. */
    fun warnRateLimited(key: String, message: String, intervalMs: Long = 2000L) {
        val now = System.currentTimeMillis()
        val prev = lastLogMs[key] ?: 0L
        if (now - prev >= intervalMs) {
            lastLogMs[key] = now
            Log.w(TAG, message)
        }
    }

    /** Native-side counters kept by `simplejni.c` / `callbacks.c`. Empty if the .so lacks them. */
    fun nativeSnapshot(): Map<String, Long> {
        return try {
            val raw = MoonBridge.getNativeDiagnostics()
            val names = arrayOf(
                "native input calls", "native input accepted (queued for network)",
                "native input rejected", "native audio packets decoded",
                "native audio decode failures", "native audio PCM callbacks",
                "native audio last decoded frame bytes",
            )
            names.indices.filter { it < raw.size }.associate { names[it] to raw[it] }
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    fun snapshotText(): String = buildString {
        appendLine("Session state: $sessionState")
        appendLine("AudioTrack: $audioTrackInfo")
        appendLine("-- Kotlin counters --")
        for (c in Counter.values()) appendLine("${c.label}: ${get(c)}")
        val nat = nativeSnapshot()
        if (nat.isNotEmpty()) {
            appendLine("-- Native counters --")
            for ((k, v) in nat) appendLine("$k: $v")
        }
        if (transitions.isNotEmpty()) {
            appendLine("-- Recent transitions --")
            transitions.forEach { appendLine(it) }
        }
    }

    fun dumpToLogcat(reason: String) {
        Log.i(TAG, "=== diagnostics ($reason) ===")
        snapshotText().lineSequence().filter { it.isNotBlank() }.forEach { Log.i(TAG, it) }
    }
}
