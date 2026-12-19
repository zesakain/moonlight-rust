package com.limelight.platform

import android.util.Log
import com.limelight.platform.StreamDiagnostics.Counter
import com.limelight.rust.RustBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Genuine Controller-Only Mode [StreamInputSink] backed by Rust `ControllerOnlyClient`
 * (ChaCha20-Poly1305 authenticated, replay-protected UDP frames; zero video, zero audio).
 *
 * Maintains a 1-second background heartbeat so the companion host (`moonlight-controller-host`)
 * keeps the session alive and automatically releases all held inputs on timeout or [close].
 */
class ControllerOnlyInputSink(
    private val host: String,
    private val port: Int,
    private val secret: String,
) : StreamInputSink {
    @Volatile
    private var handle: Long = 0L
    private val closed = AtomicBoolean(false)
    private var heartbeatThread: Thread? = null

    val isConnected: Boolean
        get() = handle != 0L && !closed.get()

    fun connect(): Boolean {
        if (!RustBridge.isNativeLoaded) {
            Log.e(TAG, "Cannot connect Controller-Only: libmoonlight_android_bridge.so not loaded")
            return false
        }
        val h = RustBridge.nativeControllerOnlyConnect(host, port, secret)
        if (h == 0L) {
            Log.e(TAG, "Controller-Only connect failed for $host:$port (check host address & secret >= 8 chars)")
            return false
        }
        handle = h
        closed.set(false)
        StreamDiagnostics.transition("CONNECTED", "mode=controller_only udp=$host:$port")
        heartbeatThread = Thread({
            while (!closed.get() && handle != 0L) {
                try {
                    Thread.sleep(1000L)
                    val cur = handle
                    if (!closed.get() && cur != 0L) {
                        RustBridge.nativeControllerOnlyHeartbeat(cur)
                    }
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "ControllerOnlyHeartbeat").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun releaseAll() {
        val h = handle
        if (h != 0L) {
            RustBridge.nativeControllerOnlyReleaseAll(h)
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        heartbeatThread?.interrupt()
        heartbeatThread = null
        val h = handle
        handle = 0L
        if (h != 0L) {
            RustBridge.nativeControllerOnlyDisconnect(h)
        }
        StreamDiagnostics.transition("STOPPING", "mode=controller_only")
    }

    private inline fun send(name: String, block: (Long) -> Int) {
        val h = handle
        if (h == 0L || closed.get()) {
            StreamDiagnostics.inc(Counter.SINK_UNAVAILABLE_DROPS)
            return
        }
        StreamDiagnostics.inc(Counter.JNI_INPUT_CALLS)
        val rc = block(h)
        if (rc != 0) {
            StreamDiagnostics.inc(Counter.JNI_INPUT_ERRORS)
            StreamDiagnostics.warnRateLimited("co_$name", "Controller-Only $name failed (rc=$rc)")
        }
    }

    override fun sendKeyboardInput(keyCode: Short, keyAction: Byte, modifiers: Byte, flags: Byte) {
        val down = keyAction == InputProtocolConstants.KEY_DOWN
        send("key") { h ->
            RustBridge.nativeControllerOnlySendKey(h, keyCode.toInt() and 0x7FFF, down, modifiers.toInt() and 0xFF)
        }
    }

    override fun sendMouseMove(deltaX: Short, deltaY: Short) {
        send("mouse_move") { h -> RustBridge.nativeControllerOnlySendMouseMove(h, deltaX, deltaY) }
    }

    override fun sendMousePosition(x: Short, y: Short, referenceWidth: Short, referenceHeight: Short) {
        // Companion host uses relative mouse movement.
    }

    override fun sendMouseButtonDown(mouseButton: Byte) {
        send("mouse_down") { h -> RustBridge.nativeControllerOnlySendMouseButton(h, mouseButton, true) }
    }

    override fun sendMouseButtonUp(mouseButton: Byte) {
        send("mouse_up") { h -> RustBridge.nativeControllerOnlySendMouseButton(h, mouseButton, false) }
    }

    override fun sendMouseHighResScroll(scrollAmount: Short) {
        send("scroll_v") { h -> RustBridge.nativeControllerOnlySendScroll(h, 0, scrollAmount) }
    }

    override fun sendMouseHighResHScroll(scrollAmount: Short) {
        send("scroll_h") { h -> RustBridge.nativeControllerOnlySendScroll(h, scrollAmount, 0) }
    }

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
    ) {
        send("gamepad") { h ->
            RustBridge.nativeControllerOnlySendGamepad(
                h,
                buttonFlags,
                leftTrigger,
                rightTrigger,
                leftStickX,
                leftStickY,
                rightStickX,
                rightStickY,
            )
        }
    }

    override fun sendUtf8Text(text: String) {
        for (ch in text) {
            val pair = KeyEventTranslator.shiftedBaseKey(ch) ?: continue
            val (vk, shift) = pair
            val mod = if (shift) InputProtocolConstants.MODIFIER_SHIFT else 0.toByte()
            sendKeyboardInput((0x8000 or vk).toShort(), InputProtocolConstants.KEY_DOWN, mod, 0)
            sendKeyboardInput((0x8000 or vk).toShort(), InputProtocolConstants.KEY_UP, mod, 0)
        }
    }

    private companion object {
        const val TAG = "MoonlightRust"
    }
}
