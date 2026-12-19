package com.limelight.platform

import com.limelight.nvstream.jni.MoonBridge

/**
 * Shared client-side audio mute state (replaces legacy `AndroidAudioRenderer.clientAudioMuted`).
 */
object AudioMuteState {
    @Volatile
    var clientAudioMuted: Boolean = false
}

/**
 * GameStream input packet constants (replaces legacy Java `KeyboardPacket`, `MouseButtonPacket`, `ControllerPacket`).
 */
object InputProtocolConstants {
    const val KEY_DOWN: Byte = 0x03
    const val KEY_UP: Byte = 0x04

    const val MODIFIER_SHIFT: Byte = 0x01
    const val MODIFIER_CTRL: Byte = 0x02
    const val MODIFIER_ALT: Byte = 0x04
    const val MODIFIER_META: Byte = 0x08

    const val MOUSE_PRESS: Byte = 0x07
    const val MOUSE_RELEASE: Byte = 0x08
    const val MOUSE_LEFT: Byte = 0x01
    const val MOUSE_MIDDLE: Byte = 0x02
    const val MOUSE_RIGHT: Byte = 0x03

    const val A_FLAG = 0x1000
    const val B_FLAG = 0x2000
    const val X_FLAG = 0x4000
    const val Y_FLAG = 0x8000
    const val UP_FLAG = 0x0001
    const val DOWN_FLAG = 0x0002
    const val LEFT_FLAG = 0x0004
    const val RIGHT_FLAG = 0x0008
    const val PLAY_FLAG = 0x0010
    const val BACK_FLAG = 0x0020
    const val LS_CLK_FLAG = 0x0040
    const val RS_CLK_FLAG = 0x0080
    const val LB_FLAG = 0x0100
    const val RB_FLAG = 0x0200
    const val SPECIAL_BUTTON_FLAG = 0x0400
}

/**
 * Pure-Kotlin input dispatch sink replacing legacy Java `NvConnection` calls from UI overlays.
 */
interface StreamInputSink {
    fun sendKeyboardInput(keyCode: Short, keyAction: Byte, modifiers: Byte, flags: Byte)
    fun sendMouseMove(deltaX: Short, deltaY: Short)
    fun sendMousePosition(x: Short, y: Short, referenceWidth: Short, referenceHeight: Short)
    fun sendMouseButtonDown(mouseButton: Byte)
    fun sendMouseButtonUp(mouseButton: Byte)
    fun sendMouseHighResScroll(scrollAmount: Short)
    fun sendMouseHighResHScroll(scrollAmount: Short)
    fun sendControllerInput(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short,
    )

    /** Types literal text on the host (soft keyboard / IME commit). */
    fun sendUtf8Text(text: String)
}

/**
 * Direct native JNI sink dispatching immediately to `MoonBridge` without any legacy Java wrapper.
 * Every call is counted in [StreamDiagnostics]; exceptions are logged, never swallowed silently.
 */
object NativeMoonBridgeInputSink : StreamInputSink {
    // Conservative wire size estimates (payload + encryption + ENet/UDP/IP headers).
    private const val WIRE_BYTES_KEYBOARD = 64
    private const val WIRE_BYTES_MOUSE_MOVE = 56
    private const val WIRE_BYTES_MOUSE_POS = 68
    private const val WIRE_BYTES_MOUSE_BTN = 56
    private const val WIRE_BYTES_CONTROLLER = 96
    private const val WIRE_BYTES_UTF8_BASE = 48

    private inline fun jni(name: String, estimatedWireBytes: Int, block: () -> Unit) {
        StreamDiagnostics.inc(StreamDiagnostics.Counter.JNI_INPUT_CALLS)
        try {
            block()
            StreamDiagnostics.recordInputPacketSent(estimatedWireBytes)
        } catch (t: Throwable) {
            StreamDiagnostics.inc(StreamDiagnostics.Counter.JNI_INPUT_ERRORS)
            StreamDiagnostics.warnRateLimited("jni_$name", "JNI $name failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    override fun sendKeyboardInput(keyCode: Short, keyAction: Byte, modifiers: Byte, flags: Byte) =
        jni("sendKeyboardInput", WIRE_BYTES_KEYBOARD) { MoonBridge.sendKeyboardInput(keyCode, keyAction, modifiers, flags) }

    override fun sendMouseMove(deltaX: Short, deltaY: Short) =
        jni("sendMouseMove", WIRE_BYTES_MOUSE_MOVE) { MoonBridge.sendMouseMove(deltaX, deltaY) }

    override fun sendMousePosition(x: Short, y: Short, referenceWidth: Short, referenceHeight: Short) =
        jni("sendMousePosition", WIRE_BYTES_MOUSE_POS) { MoonBridge.sendMousePosition(x, y, referenceWidth, referenceHeight) }

    override fun sendMouseButtonDown(mouseButton: Byte) =
        jni("sendMouseButton", WIRE_BYTES_MOUSE_BTN) { MoonBridge.sendMouseButton(InputProtocolConstants.MOUSE_PRESS, mouseButton) }

    override fun sendMouseButtonUp(mouseButton: Byte) =
        jni("sendMouseButton", WIRE_BYTES_MOUSE_BTN) { MoonBridge.sendMouseButton(InputProtocolConstants.MOUSE_RELEASE, mouseButton) }

    override fun sendMouseHighResScroll(scrollAmount: Short) =
        jni("sendMouseHighResScroll", WIRE_BYTES_MOUSE_MOVE) { MoonBridge.sendMouseHighResScroll(scrollAmount) }

    override fun sendMouseHighResHScroll(scrollAmount: Short) =
        jni("sendMouseHighResHScroll", WIRE_BYTES_MOUSE_MOVE) { MoonBridge.sendMouseHighResHScroll(scrollAmount) }

    override fun sendControllerInput(
        controllerNumber: Short,
        activeGamepadMask: Short,
        buttonFlags: Int,
        leftTrigger: Byte,
        rightTrigger: Byte,
        leftStickX: Short,
        leftStickY: Short,
        rightStickX: Short,
        rightStickY: Short,
    ) = jni("sendMultiControllerInput", WIRE_BYTES_CONTROLLER) {
        MoonBridge.sendMultiControllerInput(
            controllerNumber,
            activeGamepadMask,
            buttonFlags,
            leftTrigger,
            rightTrigger,
            leftStickX,
            leftStickY,
            rightStickX,
            rightStickY,
        )
    }

    override fun sendUtf8Text(text: String) =
        jni("sendUtf8Text", WIRE_BYTES_UTF8_BASE + text.toByteArray(Charsets.UTF_8).size) {
            MoonBridge.sendUtf8Text(text)
        }
}