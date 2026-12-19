package com.limelight.ui.controller

import android.util.Log
import com.limelight.platform.InputProtocolConstants
import com.limelight.platform.StreamDiagnostics
import com.limelight.platform.StreamDiagnostics.Counter
import com.limelight.platform.StreamInputSink
import com.limelight.rust.ComponentBinding
import com.limelight.rust.ComponentKind
import com.limelight.rust.ControllerProfileJson
import com.limelight.rust.ControllerProfileSpec
import com.limelight.rust.DispatchPacket
import com.limelight.rust.KeyCatalog
import com.limelight.rust.RustBridge
import com.limelight.rust.VirtualComponentSpec
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Live input dispatcher backed by the native Rust `moonlight-input-engine` &
 * `moonlight-virtual-controller` crates via [RustBridge] JNI (`libmoonlight_android_bridge.so`).
 *
 * Falls back to a binding-driven Kotlin dispatcher only if the native library is unavailable for
 * the host ABI. The fallback is counted ([Counter.RUST_ENGINE_FALLBACKS]) and logged, never silent.
 *
 * Packets produced while the input sink is unavailable are counted as drops
 * ([Counter.SINK_UNAVAILABLE_DROPS]) and logged (rate-limited) instead of vanishing.
 */
class LiveInputDispatcher(
    private val connProvider: () -> StreamInputSink?,
    private val onInvokeKeyboard: () -> Unit,
) {
    private val stateLock = Any()
    private var rustHandle: Long = 0L
    private var rustProfileKey: String? = null
    private var viewportW = 1920f
    private var viewportH = 1080f
    private var fallbackLogged = false

    val isUsingRustEngine: Boolean
        get() = synchronized(stateLock) { RustBridge.isNativeLoaded && rustHandle != 0L }

    // Fallback Kotlin state (only used when native .so is unavailable)
    private val heldKeysBySource = mutableMapOf<String, MutableSet<Int>>()
    private val keyRefCounts = mutableMapOf<Int, Int>()
    private val heldMouseBySource = mutableMapOf<String, MutableSet<Byte>>()
    private val mouseRefCounts = mutableMapOf<Byte, Int>()
    private val toggledSources = mutableSetOf<String>()
    private var buttonFlags: Int = 0
    private var leftTrigger: Byte = 0
    private var rightTrigger: Byte = 0
    private var leftStickX: Short = 0
    private var leftStickY: Short = 0
    private var rightStickX: Short = 0
    private var rightStickY: Short = 0

    /** Tells the Rust engine the real canvas size in pixels (stick radius, touchpad scale). */
    fun setViewport(widthPx: Float, heightPx: Float) = synchronized(stateLock) {
        if (widthPx < 1f || heightPx < 1f) return@synchronized
        if (widthPx == viewportW && heightPx == viewportH) return@synchronized
        viewportW = widthPx
        viewportH = heightPx
        if (rustHandle != 0L) RustBridge.nativeSetViewport(rustHandle, widthPx, heightPx)
    }

    private fun ensureRustHandle(profile: ControllerProfileSpec, leftHanded: Boolean): Long {
        if (!RustBridge.isNativeLoaded) {
            noteFallback("libmoonlight_android_bridge.so not loaded for this ABI")
            return 0L
        }
        val key = "${profile.id}:${profile.components.hashCode()}:$leftHanded"
        if (rustHandle != 0L && rustProfileKey == key) {
            return rustHandle
        }
        if (rustHandle != 0L) {
            // Never leave a key/button held when the profile changes.
            dispatchPackets(RustBridge.parseDispatchPackets(RustBridge.nativeReleaseAll(rustHandle, 1920, 1080)))
            RustBridge.nativeDestroyController(rustHandle)
            rustHandle = 0L
        }
        val json = ControllerProfileJson.toRustJson(profile, leftHanded)
        val handle = RustBridge.nativeCreateController(json, viewportW, viewportH)
        if (handle != 0L) {
            rustHandle = handle
            rustProfileKey = key
            Log.i(TAG, "RustEngine ACTIVE via JNI (profile=${profile.id}, components=${profile.components.size}, viewport=${viewportW}x$viewportH)")
        } else {
            noteFallback("Rust rejected profile '${profile.id}' (invalid JSON/binding)")
        }
        return rustHandle
    }

    private fun noteFallback(reason: String) {
        StreamDiagnostics.inc(Counter.RUST_ENGINE_FALLBACKS)
        if (!fallbackLogged) {
            fallbackLogged = true
            Log.e(TAG, "Input falling back to Kotlin dispatcher: $reason")
        }
    }

    fun handleTouch(
        profile: ControllerProfileSpec,
        event: ControllerTouchEvent,
        leftHanded: Boolean = false,
    ) {
        StreamDiagnostics.inc(Counter.TOUCH_EVENTS)
        val rustPackets: List<DispatchPacket>? = synchronized(stateLock) {
            val handle = ensureRustHandle(profile, leftHanded)
            if (handle != 0L) {
                val json = when (event) {
                    is ControllerTouchEvent.Down ->
                        RustBridge.nativePointerDownComponent(handle, event.pointerId, event.componentId, event.normX, event.normY, 1920, 1080)
                    is ControllerTouchEvent.Move ->
                        RustBridge.nativePointerMove(handle, event.pointerId, event.normX, event.normY, 1920, 1080)
                    is ControllerTouchEvent.Up ->
                        RustBridge.nativePointerUp(handle, event.pointerId, event.normX, event.normY, 1920, 1080)
                }
                RustBridge.parseDispatchPackets(json)
            } else {
                null
            }
        }
        if (rustPackets != null) {
            StreamDiagnostics.inc(Counter.INPUT_EVENTS_GENERATED)
            dispatchPackets(rustPackets)
            return
        }

        val comp = profile.components.find { it.id == event.componentId } ?: return
        StreamDiagnostics.inc(Counter.INPUT_EVENTS_GENERATED)
        synchronized(stateLock) {
            when (event) {
                is ControllerTouchEvent.Down -> onDownFallback(comp, event.normX, event.normY, leftHanded)
                is ControllerTouchEvent.Move -> onMoveFallback(comp, event.normX, event.normY, event.deltaX, event.deltaY, leftHanded)
                is ControllerTouchEvent.Up -> onUpFallback(comp)
            }
        }
    }

    fun releaseAll() {
        val rustPackets: List<DispatchPacket>? = synchronized(stateLock) {
            if (rustHandle != 0L) {
                val json = RustBridge.nativeReleaseAll(rustHandle, 1920, 1080)
                RustBridge.parseDispatchPackets(json)
            } else {
                releaseAllFallback()
                null
            }
        }
        if (rustPackets != null) {
            dispatchPackets(rustPackets)
        }
    }

    fun destroy() {
        val rustPackets: List<DispatchPacket>? = synchronized(stateLock) {
            if (rustHandle != 0L) {
                val json = RustBridge.nativeReleaseAll(rustHandle, 1920, 1080)
                val packets = RustBridge.parseDispatchPackets(json)
                RustBridge.nativeDestroyController(rustHandle)
                rustHandle = 0L
                rustProfileKey = null
                packets
            } else {
                releaseAllFallback()
                null
            }
        }
        if (rustPackets != null) {
            dispatchPackets(rustPackets)
        }
    }

    private fun dispatchPackets(packets: List<DispatchPacket>) {
        if (packets.isEmpty()) return
        StreamDiagnostics.inc(Counter.RUST_PACKETS, packets.size.toLong())
        val conn = connProvider()
        if (conn == null) {
            // Surface (never hide) lost input: the engine believes these were delivered.
            val dropped = packets.count { it !is DispatchPacket.InvokeSoftwareKeyboard && it !is DispatchPacket.LayerSwitch }
            if (dropped > 0) {
                StreamDiagnostics.inc(Counter.SINK_UNAVAILABLE_DROPS, dropped.toLong())
                StreamDiagnostics.warnRateLimited(
                    "sink_null",
                    "Input DROPPED: sink unavailable (state=${StreamDiagnostics.sessionState}), $dropped packet(s)",
                )
            }
        } else {
            StreamDiagnostics.inc(Counter.SINK_AVAILABLE)
        }
        for (pkt in packets) {
            when (pkt) {
                is DispatchPacket.Keyboard ->
                    conn?.sendKeyboardInput(pkt.vkCode, pkt.action, pkt.modifiers, pkt.flags)
                is DispatchPacket.MouseMove ->
                    conn?.sendMouseMove(pkt.dx, pkt.dy)
                is DispatchPacket.MousePosition ->
                    conn?.sendMousePosition(pkt.x, pkt.y, pkt.refWidth, pkt.refHeight)
                is DispatchPacket.MouseButton -> {
                    if (pkt.action == InputProtocolConstants.MOUSE_PRESS) {
                        conn?.sendMouseButtonDown(pkt.button)
                    } else {
                        conn?.sendMouseButtonUp(pkt.button)
                    }
                }
                is DispatchPacket.MouseScrollVertical ->
                    conn?.sendMouseHighResScroll(pkt.amount)
                is DispatchPacket.MouseScrollHorizontal ->
                    conn?.sendMouseHighResHScroll(pkt.amount)
                is DispatchPacket.MultiController ->
                    conn?.sendControllerInput(
                        pkt.controllerNumber,
                        pkt.activeGamepadMask,
                        pkt.buttonFlags,
                        pkt.leftTrigger,
                        pkt.rightTrigger,
                        pkt.leftStickX,
                        pkt.leftStickY,
                        pkt.rightStickX,
                        pkt.rightStickY,
                    )
                is DispatchPacket.InvokeSoftwareKeyboard -> onInvokeKeyboard()
                is DispatchPacket.LayerSwitch ->
                    Log.i(TAG, "layer switch -> ${pkt.targetLayer} (engine-side; no host packet)")
            }
        }
    }

    // --- Kotlin fallback implementation (for ABIs without libmoonlight_android_bridge.so) ---
    // Driven by the same explicit ComponentBinding the Rust engine receives.

    private fun bindingOf(comp: VirtualComponentSpec): ComponentBinding = ControllerProfileJson.effectiveBinding(comp)

    private fun onDownFallback(comp: VirtualComponentSpec, normX: Float, normY: Float, leftHanded: Boolean) {
        when (val b = bindingOf(comp)) {
            is ComponentBinding.SoftKeyboard -> onInvokeKeyboard()
            is ComponentBinding.PadStick -> {
                val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
                updateStick(b.stick == "left", nx, ny)
            }
            is ComponentBinding.Directional -> {
                val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
                updateDirectional(comp.id, b, nx, ny)
            }
            is ComponentBinding.MouseMove, is ComponentBinding.None -> {}
            else -> {
                if (comp.isToggle || comp.kind == ComponentKind.ToggleButton) {
                    if (comp.id in toggledSources) {
                        toggledSources.remove(comp.id)
                        releaseDigitalFallback(comp, b)
                    } else {
                        toggledSources.add(comp.id)
                        pressDigitalFallback(comp, b)
                    }
                } else {
                    pressDigitalFallback(comp, b)
                }
            }
        }
    }

    private fun onMoveFallback(comp: VirtualComponentSpec, normX: Float, normY: Float, dx: Float, dy: Float, leftHanded: Boolean) {
        when (val b = bindingOf(comp)) {
            is ComponentBinding.PadStick -> {
                val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
                updateStick(b.stick == "left", nx, ny)
            }
            is ComponentBinding.Directional -> {
                val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
                updateDirectional(comp.id, b, nx, ny)
            }
            is ComponentBinding.MouseMove -> {
                val sx = (dx * b.sensitivity).roundToInt()
                val sy = (dy * b.sensitivity).roundToInt()
                if (sx != 0 || sy != 0) {
                    connProvider()?.sendMouseMove(sx.coerceIn(-32768, 32767).toShort(), sy.coerceIn(-32768, 32767).toShort())
                }
            }
            else -> {}
        }
    }

    private fun onUpFallback(comp: VirtualComponentSpec) {
        when (val b = bindingOf(comp)) {
            is ComponentBinding.PadStick -> updateStick(b.stick == "left", 0f, 0f)
            is ComponentBinding.Directional -> syncSourceKeys(comp.id, emptySet())
            is ComponentBinding.MouseMove, is ComponentBinding.SoftKeyboard, is ComponentBinding.None -> {}
            else -> if (!(comp.isToggle || comp.kind == ComponentKind.ToggleButton)) releaseDigitalFallback(comp, b)
        }
    }

    private fun gamepadFlag(name: String): Int = when (name) {
        "a" -> InputProtocolConstants.A_FLAG
        "b" -> InputProtocolConstants.B_FLAG
        "x" -> InputProtocolConstants.X_FLAG
        "y" -> InputProtocolConstants.Y_FLAG
        "left_bumper" -> InputProtocolConstants.LB_FLAG
        "right_bumper" -> InputProtocolConstants.RB_FLAG
        "back" -> InputProtocolConstants.BACK_FLAG
        "start" -> InputProtocolConstants.PLAY_FLAG
        "dpad_up" -> InputProtocolConstants.UP_FLAG
        "dpad_down" -> InputProtocolConstants.DOWN_FLAG
        "dpad_left" -> InputProtocolConstants.LEFT_FLAG
        "dpad_right" -> InputProtocolConstants.RIGHT_FLAG
        "left_stick_click" -> InputProtocolConstants.LS_CLK_FLAG
        "right_stick_click" -> InputProtocolConstants.RS_CLK_FLAG
        "special" -> InputProtocolConstants.SPECIAL_BUTTON_FLAG
        else -> 0
    }

    private fun mouseId(name: String): Byte = when (name) {
        "left" -> InputProtocolConstants.MOUSE_LEFT
        "middle" -> InputProtocolConstants.MOUSE_MIDDLE
        "right" -> InputProtocolConstants.MOUSE_RIGHT
        "x1" -> 0x04
        else -> 0x05
    }

    private fun pressDigitalFallback(comp: VirtualComponentSpec, b: ComponentBinding) {
        when (b) {
            is ComponentBinding.PadTrigger -> {
                if (b.trigger == "left") leftTrigger = 0xFF.toByte() else rightTrigger = 0xFF.toByte()
                sendGamepad()
            }
            is ComponentBinding.PadButton -> { buttonFlags = buttonFlags or gamepadFlag(b.button); sendGamepad() }
            is ComponentBinding.Mouse -> acquireMouse(comp.id, mouseId(b.button))
            is ComponentBinding.Key -> KeyCatalog.vk(b.key)?.let { acquireKey(comp.id, it) }
            is ComponentBinding.Combo -> b.keys.forEach { k -> KeyCatalog.vk(k)?.let { acquireKey(comp.id, it) } }
            is ComponentBinding.Scroll -> {
                val amt = b.delta.coerceIn(-32768, 32767).toShort()
                if (b.axis == "horizontal") connProvider()?.sendMouseHighResHScroll(amt) else connProvider()?.sendMouseHighResScroll(amt)
            }
            else -> {}
        }
    }

    private fun releaseDigitalFallback(comp: VirtualComponentSpec, b: ComponentBinding) {
        when (b) {
            is ComponentBinding.PadTrigger -> {
                if (b.trigger == "left") leftTrigger = 0 else rightTrigger = 0
                sendGamepad()
            }
            is ComponentBinding.PadButton -> { buttonFlags = buttonFlags and gamepadFlag(b.button).inv(); sendGamepad() }
            is ComponentBinding.Mouse -> releaseMouse(comp.id, mouseId(b.button))
            is ComponentBinding.Key, is ComponentBinding.Combo -> syncSourceKeys(comp.id, emptySet())
            else -> {}
        }
    }

    private fun releaseAllFallback() {
        val conn = connProvider()
        val allKeys = keyRefCounts.keys.toList()
        keyRefCounts.clear()
        heldKeysBySource.clear()
        for (vk in allKeys) conn?.sendKeyboardInput((0x8000 or vk).toShort(), InputProtocolConstants.KEY_UP, 0, 0)
        val allMouse = mouseRefCounts.keys.toList()
        mouseRefCounts.clear()
        heldMouseBySource.clear()
        for (btn in allMouse) conn?.sendMouseButtonUp(btn)
        toggledSources.clear()
        buttonFlags = 0; leftTrigger = 0; rightTrigger = 0
        leftStickX = 0; leftStickY = 0; rightStickX = 0; rightStickY = 0
        sendGamepad()
    }

    private fun updateStick(left: Boolean, nx: Float, ny: Float) {
        val sx = (nx.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
        val sy = ((-ny).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
        if (left) { leftStickX = sx; leftStickY = sy } else { rightStickX = sx; rightStickY = sy }
        sendGamepad()
    }

    private fun updateDirectional(sourceId: String, b: ComponentBinding.Directional, nx: Float, ny: Float) {
        val desired = mutableSetOf<Int>()
        val t = b.threshold
        if (ny < -t) KeyCatalog.vk(b.up)?.let(desired::add)
        if (ny > t) KeyCatalog.vk(b.down)?.let(desired::add)
        if (nx < -t) KeyCatalog.vk(b.left)?.let(desired::add)
        if (nx > t) KeyCatalog.vk(b.right)?.let(desired::add)
        syncSourceKeys(sourceId, desired)
    }

    private fun sendGamepad() {
        connProvider()?.sendControllerInput(0.toShort(), 1.toShort(), buttonFlags, leftTrigger, rightTrigger, leftStickX, leftStickY, rightStickX, rightStickY)
            ?: StreamDiagnostics.inc(Counter.SINK_UNAVAILABLE_DROPS)
    }

    private fun acquireKey(sourceId: String, vk: Int) {
        val set = heldKeysBySource.getOrPut(sourceId) { mutableSetOf() }
        if (set.add(vk)) {
            val c = (keyRefCounts[vk] ?: 0) + 1
            keyRefCounts[vk] = c
            if (c == 1) connProvider()?.sendKeyboardInput((0x8000 or vk).toShort(), InputProtocolConstants.KEY_DOWN, 0, 0)
        }
    }

    private fun releaseKey(vk: Int) {
        val next = ((keyRefCounts[vk] ?: return) - 1).coerceAtLeast(0)
        if (next == 0) {
            keyRefCounts.remove(vk)
            connProvider()?.sendKeyboardInput((0x8000 or vk).toShort(), InputProtocolConstants.KEY_UP, 0, 0)
        } else keyRefCounts[vk] = next
    }

    private fun syncSourceKeys(sourceId: String, desired: Set<Int>) {
        val cur = heldKeysBySource[sourceId]?.toSet() ?: emptySet()
        for (old in cur - desired) { heldKeysBySource[sourceId]?.remove(old); releaseKey(old) }
        for (add in desired - cur) acquireKey(sourceId, add)
    }

    private fun acquireMouse(sourceId: String, btn: Byte) {
        val set = heldMouseBySource.getOrPut(sourceId) { mutableSetOf() }
        if (set.add(btn)) {
            val c = (mouseRefCounts[btn] ?: 0) + 1
            mouseRefCounts[btn] = c
            if (c == 1) connProvider()?.sendMouseButtonDown(btn)
        }
    }

    private fun releaseMouse(sourceId: String, btn: Byte) {
        if (heldMouseBySource[sourceId]?.remove(btn) == true) {
            val next = ((mouseRefCounts[btn] ?: return) - 1).coerceAtLeast(0)
            if (next == 0) { mouseRefCounts.remove(btn); connProvider()?.sendMouseButtonUp(btn) }
            else mouseRefCounts[btn] = next
        }
    }

    /** Pixel-space circular deflection, identical to Rust `compute_stick_axes`. */
    private fun stickAxes(comp: VirtualComponentSpec, normX: Float, normY: Float, leftHanded: Boolean): Pair<Float, Float> {
        val cx = if (leftHanded) 1f - comp.x else comp.x
        val radius = (minOf(comp.width * viewportW, comp.height * viewportH) * 0.5f).coerceAtLeast(1f)
        var dx = (normX - cx) * viewportW / radius
        var dy = (normY - comp.y) * viewportH / radius
        val mag = hypot(dx, dy)
        if (mag > 1f) { dx /= mag; dy /= mag }
        return dx to dy
    }

    private companion object {
        const val TAG = "MoonlightRust"
    }
}
