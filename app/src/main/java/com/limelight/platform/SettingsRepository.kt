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

    data class StreamConfig(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateKbps: Int,
        val videoCodec: String,
        val playAudioOnHost: Boolean,
        val enableHdr: Boolean = false,
        val enablePerfOverlay: Boolean = false,
    )

    fun readStreamConfig(): StreamConfig {
        val res = prefs.getString("list_resolution", "1920x1080") ?: "1920x1080"
        val parts = res.split('x')
        val width = parts.getOrNull(0)?.toIntOrNull() ?: 1920
        val height = parts.getOrNull(1)?.toIntOrNull() ?: 1080
        val fps = prefs.getString("list_fps", "60")?.toIntOrNull() ?: 60
        val bitrateKbps = prefs.getInt("seekbar_bitrate_kbps", 20_000)
        val videoCodec = prefs.getString("video_format", "auto") ?: "auto"
        val playAudioOnHost = prefs.getBoolean("checkbox_host_audio", false)
        val enableHdr = prefs.getBoolean("checkbox_enable_hdr", false)
        val enablePerfOverlay = prefs.getBoolean("checkbox_enable_perf_overlay", false)
        return StreamConfig(
            width = width,
            height = height,
            fps = fps,
            bitrateKbps = bitrateKbps,
            videoCodec = videoCodec,
            playAudioOnHost = playAudioOnHost,
            enableHdr = enableHdr,
            enablePerfOverlay = enablePerfOverlay,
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
            .apply()
    }
}
