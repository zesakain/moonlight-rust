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
}
