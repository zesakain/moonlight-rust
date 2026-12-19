package com.limelight.rust

import org.json.JSONObject

/**
 * Thin Kotlin streaming client delegating RTSP handshake and binary GameStream
 * input packet encoding to Rust (`crates/transport`, `crates/protocol`, `crates/streaming`).
 *
 * Phase 3–4 of ADR-0003 (Zero-Java migration).
 */
object RustStreamingClient {
    data class NegotiatedSession(
        val host: String,
        val rtspPort: Int,
        val sessionId: String,
        val videoPort: Int,
        val audioPort: Int,
        val controlPort: Int,
    )

    fun performRtspHandshake(host: String, rtspPort: Int = 48010): NegotiatedSession? {
        if (!RustBridge.isNativeLoaded) return null
        val raw = RustBridge.nativeRtspHandshake(host, rtspPort)
        if (raw.isBlank()) return null
        return try {
            val obj = JSONObject(raw)
            NegotiatedSession(
                host = obj.getString("host"),
                rtspPort = obj.optInt("rtsp_port", rtspPort),
                sessionId = obj.getString("session_id"),
                videoPort = obj.optInt("video_port", 47998),
                audioPort = obj.optInt("audio_port", 48000),
                controlPort = obj.optInt("control_port", 47999),
            )
        } catch (_: Exception) {
            null
        }
    }

    fun encodeMultiControllerWire(packet: DispatchPacket.MultiController): ByteArray {
        if (!RustBridge.isNativeLoaded) return ByteArray(0)
        return RustBridge.nativeEncodeMultiControllerPacket(
            controllerNumber = packet.controllerNumber,
            activeGamepadMask = packet.activeGamepadMask,
            buttonFlags = packet.buttonFlags,
            leftTrigger = packet.leftTrigger,
            rightTrigger = packet.rightTrigger,
            leftStickX = packet.leftStickX,
            leftStickY = packet.leftStickY,
            rightStickX = packet.rightStickX,
            rightStickY = packet.rightStickY,
        )
    }
}
