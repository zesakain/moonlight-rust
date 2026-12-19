package com.limelight.rust

import org.json.JSONArray
import org.json.JSONObject

/**
 * Minimal JNI bridge to `libmoonlight_android_bridge.so`.
 *
 * Rust owns authoritative input state, profile validation, and editor history.
 * Compose/Canvas consumes presentation state and forwards raw touch events immediately.
 */
object RustBridge {
    @Volatile
    var isNativeLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("moonlight_android_bridge")
            isNativeLoaded = true
        } catch (_: UnsatisfiedLinkError) {
            isNativeLoaded = false
        }
    }

    external fun nativeCreateController(profileJson: String, width: Float, height: Float): Long
    external fun nativeVideoQueueLimit(fps: Int): Int
    external fun nativeVideoQueueRecoveryDue(fps: Int, pending: Int, overloadMs: Long, sinceRefreshMs: Long): Boolean
    external fun nativeIdrCooldownReady(sinceLastIdrMs: Long, degraded: Boolean): Boolean
    external fun nativeVideoQueueLimitForStream(
        fps: Int,
        width: Int,
        height: Int,
        bitrateKbps: Int,
        unstable: Boolean,
    ): Int
    external fun nativeVideoQueueRecoveryDueForStream(
        fps: Int,
        pending: Int,
        overloadMs: Long,
        sinceRefreshMs: Long,
        width: Int,
        height: Int,
        bitrateKbps: Int,
        unstable: Boolean,
    ): Boolean
    external fun nativeIdrCooldownReadyForStream(
        sinceLastIdrMs: Long,
        degraded: Boolean,
        width: Int,
        height: Int,
        bitrateKbps: Int,
    ): Boolean
    external fun nativeEvaluate1080pLowBwHint(
        outHint: IntArray,
        width: Int,
        height: Int,
        configuredFps: Int,
        activeKbps: Int,
        rttMs: Int,
        jitterMs: Int,
        poor: Boolean,
        badWindows: Int,
        goodWindows: Int,
    ): Boolean
    external fun nativeEvaluateSurvivalPlan(
        outPlan: IntArray,
        activeKbps: Int,
        rttMs: Int,
        jitterMs: Int,
        poor: Boolean,
        badWindows: Int,
        goodWindows: Int,
        manualSurvival: Boolean,
    ): Boolean
    external fun nativeRecommendedPacketSize(
        width: Int,
        height: Int,
        bitrateKbps: Int,
        isLan: Boolean,
        survival720p: Boolean,
    ): Int
    external fun nativeObserveCongestion(state: IntArray, activeKbps: Int, ceilingKbps: Int, rttMs: Int, poor: Boolean): Int
    external fun nativeRecoveryObserve(
        state: IntArray,
        dtMs: Long,
        rttMs: Int,
        jitterMs: Int,
        frameStallMs: Long,
        poor: Boolean,
    ): Int
    external fun nativeRecoveryOnTerminated(state: IntArray, errorCode: Int): Int
    external fun nativeRecoveryOnConnected(state: IntArray)
    external fun nativeDestroyController(handle: Long)
    external fun nativePointerDownComponent(handle: Long, pointerId: Int, componentId: String, x: Float, y: Float, refW: Short, refH: Short): String
    external fun nativePointerDown(handle: Long, pointerId: Int, x: Float, y: Float, refW: Short, refH: Short): String
    external fun nativePointerMove(handle: Long, pointerId: Int, x: Float, y: Float, refW: Short, refH: Short): String
    external fun nativePointerUp(handle: Long, pointerId: Int, x: Float, y: Float, refW: Short, refH: Short): String
    external fun nativeReleaseAll(handle: Long, refW: Short, refH: Short): String
    external fun nativeSetViewport(handle: Long, width: Float, height: Float)

    external fun nativePresetProfileJson(presetId: String): String
    external fun nativeCreateEditor(profileJson: String): Long
    external fun nativeDestroyEditor(handle: Long)
    external fun nativeEditorMove(handle: Long, componentId: String, x: Float, y: Float): String
    external fun nativeEditorUndo(handle: Long): String?
    external fun nativeEditorRedo(handle: Long): String?

    external fun nativeSendWol(mac: String, broadcastIp: String): Int
    external fun nativeParseAppListXml(xml: String): String
    external fun nativeFetchServerInfoHttp(host: String, port: Int): String
    external fun nativeDiscoverMdnsHosts(timeoutMs: Int): String
    external fun nativeProbeHost(address: String, timeoutMs: Int): String
    external fun nativeGeneratePairPin(): String
    external fun nativeLoadHostsJson(storePath: String): String
    external fun nativeUpsertHostFromProbe(storePath: String, probeJson: String): Int
    external fun nativeRemoveHost(storePath: String, uuid: String): Int
    external fun nativeUpdateHostEndpoints(
        storePath: String,
        uuid: String,
        localAddress: String,
        externalAddress: String,
    ): Int
    external fun nativeResolveBestHostEndpoint(
        localAddress: String,
        externalAddress: String,
        fallbackAddress: String,
        httpPort: Int,
        timeoutMs: Int,
    ): String
    external fun nativeTestHostConnectivity(host: String, httpPort: Int, httpsPort: Int): String
    external fun nativeRtspHandshake(host: String, rtspPort: Int): String
    external fun nativeEncodeMultiControllerPacket(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short,
    ): ByteArray
    external fun nativeInitIdentity(identityDir: String): String
    external fun nativePairHostMtls(
        identityDir: String,
        host: String,
        httpPort: Int,
        httpsPort: Int,
        pin: String,
    ): String
    external fun nativeFetchAppListMtls(identityDir: String, host: String, httpsPort: Int): String
    external fun nativeLaunchAppMtls(
        identityDir: String,
        host: String,
        httpsPort: Int,
        appId: Int,
        width: Int,
        height: Int,
        fps: Int,
        riKeyHex: String,
        riKeyId: Int,
        localAudio: Int,
        resume: Int,
    ): String
    external fun nativeCancelAppMtls(identityDir: String, host: String, httpsPort: Int): Int
    external fun nativeUnpairHostMtls(identityDir: String, host: String, httpPort: Int): Int

    // Genuine Controller-Only Mode (ChaCha20-Poly1305 encrypted UDP, zero video/audio)
    external fun nativeControllerOnlyConnect(host: String, port: Int, secret: String): Long
    external fun nativeControllerOnlyDisconnect(handle: Long)
    external fun nativeControllerOnlyHeartbeat(handle: Long): Int
    external fun nativeControllerOnlyReleaseAll(handle: Long): Int
    external fun nativeControllerOnlySendKey(handle: Long, vk: Int, down: Boolean, modifiers: Int): Int
    external fun nativeControllerOnlySendMouseMove(handle: Long, dx: Short, dy: Short): Int
    external fun nativeControllerOnlySendMouseButton(handle: Long, button: Byte, down: Boolean): Int
    external fun nativeControllerOnlySendScroll(handle: Long, dx: Short, dy: Short): Int
    external fun nativeControllerOnlySendGamepad(
        handle: Long,
        buttons: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short,
    ): Int

    fun parseDispatchPackets(json: String): List<DispatchPacket> {
        if (json.isBlank() || json == "[]") return emptyList()
        val array = JSONArray(json)
        val result = ArrayList<DispatchPacket>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            when (obj.optString("kind")) {
                "keyboard" -> result.add(
                    DispatchPacket.Keyboard(
                        vkCode = obj.getInt("vk_code").toShort(),
                        action = obj.getInt("action").toByte(),
                        modifiers = obj.getInt("modifiers").toByte(),
                        flags = obj.getInt("flags").toByte(),
                    )
                )
                "mouse_move" -> result.add(
                    DispatchPacket.MouseMove(
                        dx = obj.getInt("dx").toShort(),
                        dy = obj.getInt("dy").toShort(),
                    )
                )
                "mouse_position" -> result.add(
                    DispatchPacket.MousePosition(
                        x = obj.getInt("x").toShort(),
                        y = obj.getInt("y").toShort(),
                        refWidth = obj.getInt("ref_width").toShort(),
                        refHeight = obj.getInt("ref_height").toShort(),
                    )
                )
                "mouse_button" -> result.add(
                    DispatchPacket.MouseButton(
                        action = obj.getInt("action").toByte(),
                        button = obj.getInt("button").toByte(),
                    )
                )
                "mouse_scroll_vertical" -> result.add(
                    DispatchPacket.MouseScrollVertical(amount = obj.getInt("amount").toShort())
                )
                "mouse_scroll_horizontal" -> result.add(
                    DispatchPacket.MouseScrollHorizontal(amount = obj.getInt("amount").toShort())
                )
                "multi_controller" -> result.add(
                    DispatchPacket.MultiController(
                        controllerNumber = obj.getInt("controller_number").toShort(),
                        activeGamepadMask = obj.getInt("active_gamepad_mask").toShort(),
                        buttonFlags = obj.getInt("button_flags"),
                        leftTrigger = obj.getInt("left_trigger").toByte(),
                        rightTrigger = obj.getInt("right_trigger").toByte(),
                        leftStickX = obj.getInt("left_stick_x").toShort(),
                        leftStickY = obj.getInt("left_stick_y").toShort(),
                        rightStickX = obj.getInt("right_stick_x").toShort(),
                        rightStickY = obj.getInt("right_stick_y").toShort(),
                    )
                )
                "layer_switch" -> result.add(
                    DispatchPacket.LayerSwitch(targetLayer = obj.getString("target_layer"))
                )
                "invoke_software_keyboard" -> result.add(DispatchPacket.InvokeSoftwareKeyboard)
            }
        }
        return result
    }
}

sealed interface DispatchPacket {
    data class Keyboard(val vkCode: Short, val action: Byte, val modifiers: Byte, val flags: Byte) : DispatchPacket
    data class MouseMove(val dx: Short, val dy: Short) : DispatchPacket
    data class MousePosition(val x: Short, val y: Short, val refWidth: Short, val refHeight: Short) : DispatchPacket
    data class MouseButton(val action: Byte, val button: Byte) : DispatchPacket
    data class MouseScrollVertical(val amount: Short) : DispatchPacket
    data class MouseScrollHorizontal(val amount: Short) : DispatchPacket
    data class MultiController(
        val controllerNumber: Short,
        val activeGamepadMask: Short,
        val buttonFlags: Int,
        val leftTrigger: Byte,
        val rightTrigger: Byte,
        val leftStickX: Short,
        val leftStickY: Short,
        val rightStickX: Short,
        val rightStickY: Short,
    ) : DispatchPacket
    data class LayerSwitch(val targetLayer: String) : DispatchPacket
    data object InvokeSoftwareKeyboard : DispatchPacket
}
