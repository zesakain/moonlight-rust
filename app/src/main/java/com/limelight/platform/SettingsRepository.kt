package com.limelight.platform

import android.content.Context
import android.content.SharedPreferences

/**
 * Pure-Kotlin settings repository replacing legacy Java `PreferenceConfiguration.java`
 * while preserving full key compatibility with existing user preferences.
 */
class SettingsRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("${context.packageName}_preferences", Context.MODE_PRIVATE)
    private val bandwidthPrefs =
        context.getSharedPreferences("moonlight_adaptive_bandwidth", Context.MODE_PRIVATE)

    data class StreamConfig(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateKbps: Int,
        val videoCodec: String,
        val playAudioOnHost: Boolean,
        val enableHdr: Boolean = false,
        val enablePerfOverlay: Boolean = false,
        val adaptiveBitrate: Boolean = true,
    )

    fun readStreamConfig(): StreamConfig {
        val res = prefs.getString("list_resolution", "1280x720") ?: "1280x720"
        val parts = res.split('x')
        val width = parts.getOrNull(0)?.toIntOrNull() ?: 1280
        val height = parts.getOrNull(1)?.toIntOrNull() ?: 720
        val fps = prefs.getString("list_fps", "60")?.toIntOrNull() ?: 60
        val bitrateKbps = prefs.getInt("seekbar_bitrate_kbps", 5_000).coerceIn(500, 150_000)
        val videoCodec = prefs.getString("video_format", "auto") ?: "auto"
        val playAudioOnHost = prefs.getBoolean("checkbox_host_audio", false)
        val enableHdr = prefs.getBoolean("checkbox_enable_hdr", false)
        val enablePerfOverlay = prefs.getBoolean("checkbox_enable_perf_overlay", false)
        val adaptiveBitrate = prefs.getBoolean("adaptive_bitrate", true)
        return StreamConfig(
            width = width,
            height = height,
            fps = fps,
            bitrateKbps = bitrateKbps,
            videoCodec = videoCodec,
            playAudioOnHost = playAudioOnHost,
            enableHdr = enableHdr,
            enablePerfOverlay = enablePerfOverlay,
            adaptiveBitrate = adaptiveBitrate,
        )
    }

    fun writeStreamConfig(config: StreamConfig) {
        prefs.edit()
            .putString("list_resolution", "${config.width}x${config.height}")
            .putString("list_fps", config.fps.toString())
            .putBoolean("checkbox_unlock_fps", config.fps > 60)
            .putInt("seekbar_bitrate_kbps", config.bitrateKbps)
            .putString("video_format", config.videoCodec)
            .putBoolean("checkbox_host_audio", config.playAudioOnHost)
            .putBoolean("checkbox_enable_hdr", config.enableHdr)
            .putBoolean("checkbox_enable_perf_overlay", config.enablePerfOverlay)
            .putBoolean("adaptive_bitrate", config.adaptiveBitrate)
            .apply()
    }

    private fun bandwidthKey(host: String, config: StreamConfig): String =
        "$host|${config.width}x${config.height}|${config.fps}|${config.videoCodec}|${config.enableHdr}|${config.bitrateKbps}"

    fun learnedBitrate(host: String, config: StreamConfig): Int {
        if (!config.adaptiveBitrate) return config.bitrateKbps
        val key = bandwidthKey(host, config)
        val age = System.currentTimeMillis() - bandwidthPrefs.getLong("$key:time", 0)
        if (age !in 0..86_400_000L) return config.bitrateKbps
        return bandwidthPrefs.getInt(key, config.bitrateKbps).coerceIn(500, config.bitrateKbps)
    }

    fun saveLearnedBitrate(host: String, config: StreamConfig, bitrate: Int) {
        if (!prefs.getBoolean("adaptive_bitrate", true)) return
        val key = bandwidthKey(host, config)
        bandwidthPrefs.edit()
            .putInt(key, bitrate.coerceIn(500, config.bitrateKbps))
            .putLong("$key:time", System.currentTimeMillis())
            .apply()
    }

    fun setAdaptiveBitrate(enabled: Boolean, reset: Boolean = false) {
        prefs.edit().putBoolean("adaptive_bitrate", enabled).apply()
        if (!enabled || reset) bandwidthPrefs.edit().clear().apply()
    }

    /**
     * Adaptive FPS step-down (e.g. 60 -> 30) learned ONLY for unstable 1080p <10 Mbps links.
     * High-bandwidth (>=10 Mbps) or non-1080p configs always return `config.fps` untouched.
     */
    fun learnedLowBw1080pFps(host: String, config: StreamConfig): Int {
        if (!config.adaptiveBitrate || config.bitrateKbps >= 10_000 || config.width < 1920) {
            return config.fps
        }
        val key = "${bandwidthKey(host, config)}:fps"
        val age = System.currentTimeMillis() - bandwidthPrefs.getLong("$key:time", 0)
        if (age !in 0..86_400_000L) return config.fps
        return bandwidthPrefs.getInt(key, config.fps).coerceIn(30, config.fps)
    }

    fun saveLowBw1080pFps(host: String, config: StreamConfig, targetFps: Int) {
        if (!prefs.getBoolean("adaptive_bitrate", true)) return
        val key = "${bandwidthKey(host, config)}:fps"
        if (targetFps <= 0 || targetFps >= config.fps) {
            bandwidthPrefs.edit().remove(key).remove("$key:time").apply()
        } else {
            bandwidthPrefs.edit()
                .putInt(key, targetFps.coerceIn(30, config.fps))
                .putLong("$key:time", System.currentTimeMillis())
                .apply()
        }
    }

    /**
     * Temporary 720p reconnect fallback learned ONLY when 1080p is persistently stalled <5 Mbps.
     * Automatically expires after 24h or clears when the link recovers.
     */
    fun shouldSuggest720pFallback(host: String, config: StreamConfig): Boolean {
        if (!config.adaptiveBitrate || config.bitrateKbps >= 10_000 || config.width < 1920) {
            return false
        }
        val key = "${bandwidthKey(host, config)}:downscale720p"
        val age = System.currentTimeMillis() - bandwidthPrefs.getLong("$key:time", 0)
        if (age !in 0..86_400_000L) return false
        return bandwidthPrefs.getBoolean(key, false)
    }

    fun save720pFallbackHint(host: String, config: StreamConfig, suggest: Boolean) {
        if (!prefs.getBoolean("adaptive_bitrate", true)) return
        val key = "${bandwidthKey(host, config)}:downscale720p"
        if (!suggest) {
            bandwidthPrefs.edit().remove(key).remove("$key:time").apply()
        } else {
            bandwidthPrefs.edit()
                .putBoolean(key, true)
                .putLong("$key:time", System.currentTimeMillis())
                .apply()
        }
    }
}
