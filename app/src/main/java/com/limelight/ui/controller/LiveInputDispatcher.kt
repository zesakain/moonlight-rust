package com.limelight.ui.controller

import android.util.Log
import com.limelight.platform.InputProtocolConstants
import com.limelight.platform.StreamInputSink
import com.limelight.rust.ComponentKind
import com.limelight.rust.ComponentShape
import com.limelight.rust.ControllerProfileSpec
import com.limelight.rust.DispatchPacket
import com.limelight.rust.RustBridge
import com.limelight.rust.VirtualComponentSpec
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Live input dispatcher backed by the native Rust `moonlight-input-engine` &
 * `moonlight-virtual-controller` crates via [RustBridge] JNI (`libmoonlight_android_bridge.so`).
 *
 * Falls back to the Kotlin dispatcher only if the native library is unavailable for the host ABI.
 */
class LiveInputDispatcher(
    private val connProvider: () -> StreamInputSink?,
    private val onInvokeKeyboard: () -> Unit,
) {
    private var rustHandle: Long = 0L
    private var rustProfileKey: String? = null

    val isUsingRustEngine: Boolean
        get() = RustBridge.isNativeLoaded && rustHandle != 0L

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

    private fun ensureRustHandle(profile: ControllerProfileSpec, leftHanded: Boolean): Long {
        if (!RustBridge.isNativeLoaded) return 0L
        val key = "${profile.id}:${profile.components.hashCode()}:$leftHanded"
        if (rustHandle != 0L && rustProfileKey == key) {
            return rustHandle
        }
        if (rustHandle != 0L) {
            val cleanupJson = RustBridge.nativeReleaseAll(rustHandle, 1920, 1080)
            dispatchPackets(RustBridge.parseDispatchPackets(cleanupJson))
            RustBridge.nativeDestroyController(rustHandle)
            rustHandle = 0L
        }
        val json = serializeProfileForRust(profile, leftHanded)
        val handle = RustBridge.nativeCreateController(json, 1920f, 1080f)
        if (handle != 0L) {
            rustHandle = handle
            rustProfileKey = key
            Log.i("MoonlightRust", "RustEngine ACTIVE via JNI (profile=${profile.id}, components=${profile.components.size})")
        } else {
            Log.w("MoonlightRust", "RustEngine failed to parse profile ${profile.id}; using fallback")
        }
        return rustHandle
    }

    fun handleTouch(
        profile: ControllerProfileSpec,
        event: ControllerTouchEvent,
        leftHanded: Boolean = false,
    ) {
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
            dispatchPackets(RustBridge.parseDispatchPackets(json))
            return
        }

        // Kotlin fallback if native .so not loaded
        val comp = profile.components.find { it.id == event.componentId } ?: return
        when (event) {
            is ControllerTouchEvent.Down -> onDownFallback(comp, event.normX, event.normY, leftHanded)
            is ControllerTouchEvent.Move -> onMoveFallback(comp, event.normX, event.normY, event.deltaX, event.deltaY, leftHanded)
            is ControllerTouchEvent.Up -> onUpFallback(comp)
        }
    }

    fun releaseAll() {
        if (rustHandle != 0L) {
            val json = RustBridge.nativeReleaseAll(rustHandle, 1920, 1080)
            dispatchPackets(RustBridge.parseDispatchPackets(json))
            return
        }
        releaseAllFallback()
    }

    fun destroy() {
        if (rustHandle != 0L) {
            val json = RustBridge.nativeReleaseAll(rustHandle, 1920, 1080)
            dispatchPackets(RustBridge.parseDispatchPackets(json))
            RustBridge.nativeDestroyController(rustHandle)
            rustHandle = 0L
            rustProfileKey = null
        } else {
            releaseAllFallback()
        }
    }

    private fun dispatchPackets(packets: List<DispatchPacket>) {
        val conn = connProvider()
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
                is DispatchPacket.LayerSwitch -> {}
            }
        }
    }

    private fun serializeProfileForRust(profile: ControllerProfileSpec, leftHanded: Boolean): String {
        val compsArr = JSONArray()
        for (c in profile.components) {
            val cx = if (leftHanded) 1f - c.x else c.x
            compsArr.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("type", rustComponentType(c.kind))
                    put("x", cx.toDouble())
                    put("y", c.y.toDouble())
                    put("width", c.width.coerceIn(0.02f, 0.99f).toDouble())
                    put("height", c.height.coerceIn(0.02f, 0.99f).toDouble())
                    put("shape", rustShape(c.shape))
                    put("label", c.label)
                    put("binding", rustBindingJson(c))
                    put("touch_behavior", if (c.isToggle) "toggle" else "momentary")
                    put("visible", true)
                    put("layer", c.layer)
                }
            )
        }
        return JSONObject().apply {
            put("schema_version", 1)
            put("id", profile.id)
            put("name", profile.name)
            put("orientation", "landscape")
            put("layers", JSONArray(profile.layers))
            put("components", compsArr)
        }.toString()
    }

    private fun rustComponentType(kind: ComponentKind): String = when (kind) {
        ComponentKind.MomentaryButton -> "momentary_button"
        ComponentKind.ToggleButton -> "toggle_button"
        ComponentKind.HoldButton -> "hold_button"
        ComponentKind.AnalogJoystick -> "analog_joystick"
        ComponentKind.KeyboardJoystick -> "keyboard_joystick"
        ComponentKind.DirectionalPad -> "directional_pad"
        ComponentKind.Touchpad -> "touchpad"
        ComponentKind.MouseButton -> "mouse_button"
        ComponentKind.ScrollButton -> "scroll_button"
        ComponentKind.KeyboardLauncher -> "keyboard_launcher"
        ComponentKind.ModifierKey -> "modifier_key"
        ComponentKind.CombinationButton -> "combination_button"
        ComponentKind.AnalogSlider -> "momentary_button"
        ComponentKind.LayerSwitchButton -> "layer_switch_button"
        ComponentKind.RadialMenu -> "radial_menu"
    }

    private fun rustShape(shape: ComponentShape): String = when (shape) {
        ComponentShape.Circle -> "circle"
        ComponentShape.RoundedRect -> "rounded_rect"
        ComponentShape.Capsule -> "capsule"
        ComponentShape.Diamond -> "diamond"
    }

    private fun rustBindingJson(c: VirtualComponentSpec): JSONObject {
        when (c.kind) {
            ComponentKind.KeyboardLauncher -> return JSONObject().put("type", "invoke_software_keyboard")
            ComponentKind.Touchpad -> return JSONObject().put("type", "mouse_move").put("mode", "relative").put("sensitivity", 1.2)
            ComponentKind.KeyboardJoystick -> return JSONObject()
                .put("type", "keyboard_directional")
                .put("up", "W").put("down", "S").put("left", "A").put("right", "D")
                .put("threshold", 0.25)
            ComponentKind.AnalogJoystick -> return JSONObject()
                .put("type", "gamepad_stick")
                .put("stick", if (c.id == "left_stick") "left" else "right")
                .put("dead_zone", 0.12)
                .put("sensitivity", 1.0)
            ComponentKind.ScrollButton -> return JSONObject()
                .put("type", "scroll")
                .put("axis", "vertical")
                .put("delta", if (c.id.contains("up")) 120 else -120)
            else -> {}
        }

        if (c.id == "lt") return JSONObject().put("type", "gamepad_trigger").put("trigger", "left")
        if (c.id == "rt") return JSONObject().put("type", "gamepad_trigger").put("trigger", "right")

        val gpBtn = when (c.id) {
            "btn_a" -> "a"
            "btn_b" -> "b"
            "btn_x" -> "x"
            "btn_y" -> "y"
            "lb" -> "left_bumper"
            "rb" -> "right_bumper"
            "view" -> "back"
            "menu" -> "start"
            "dpad_up" -> "dpad_up"
            "dpad_down" -> "dpad_down"
            "dpad_left" -> "dpad_left"
            "dpad_right" -> "dpad_right"
            "ls_click" -> "left_stick_click"
            "rs_click" -> "right_stick_click"
            else -> null
        }
        if (gpBtn != null) {
            return JSONObject().put("type", "gamepad_button").put("button", gpBtn)
        }

        val mouseBtn = when {
            c.id == "lmb" || c.label.equals("LMB", ignoreCase = true) -> "left"
            c.id == "rmb" || c.id == "cam_hold" || c.label.equals("RMB", ignoreCase = true) -> "right"
            c.id == "mmb" || c.label.equals("MMB", ignoreCase = true) -> "middle"
            else -> null
        }
        if (mouseBtn != null) {
            return JSONObject().put("type", "mouse_button").put("button", mouseBtn)
        }

        if (c.id == "combo_ctrl1") {
            return JSONObject().put("type", "combination").put("keys", JSONArray(listOf("LEFT_CTRL", "KEY1")))
        }

        val keyName = when (c.id) {
            "sprint" -> "LEFT_SHIFT"
            "attack" -> "F"
            "skill_1" -> "KEY1"
            "inventory" -> "I"
            "map" -> "M"
            else -> when (c.label.uppercase()) {
                "SPACE" -> "SPACE"
                "ESC" -> "ESCAPE"
                "TAB" -> "TAB"
                "SHIFT" -> "LEFT_SHIFT"
                "CTRL" -> "LEFT_CTRL"
                "ENTER" -> "ENTER"
                else -> {
                    val ch = c.label.uppercase().singleOrNull()
                    when {
                        ch != null && ch in 'A'..'Z' -> ch.toString()
                        ch != null && ch in '0'..'9' -> "KEY$ch"
                        else -> null
                    }
                }
            }
        }
        return if (keyName != null) {
            JSONObject().put("type", "keyboard").put("key", keyName)
        } else {
            JSONObject().put("type", "none")
        }
    }

    // --- Kotlin fallback implementation (for non-arm64 emulators without .so) ---

    private fun onDownFallback(comp: VirtualComponentSpec, normX: Float, normY: Float, leftHanded: Boolean) {
        if (comp.kind == ComponentKind.KeyboardLauncher) {
            onInvokeKeyboard()
            return
        }
        if (comp.kind == ComponentKind.AnalogJoystick) {
            val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
            updateStick(comp.id, nx, ny)
            return
        }
        if (comp.kind == ComponentKind.KeyboardJoystick) {
            val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
            updateWasd(comp.id, nx, ny)
            return
        }
        if (comp.kind == ComponentKind.Touchpad) return
        if (comp.isToggle) {
            if (comp.id in toggledSources) {
                toggledSources.remove(comp.id)
                releaseDigitalFallback(comp)
            } else {
                toggledSources.add(comp.id)
                pressDigitalFallback(comp)
            }
        } else {
            pressDigitalFallback(comp)
        }
    }

    private fun onMoveFallback(comp: VirtualComponentSpec, normX: Float, normY: Float, dx: Float, dy: Float, leftHanded: Boolean) {
        when (comp.kind) {
            ComponentKind.AnalogJoystick -> {
                val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
                updateStick(comp.id, nx, ny)
            }
            ComponentKind.KeyboardJoystick -> {
                val (nx, ny) = stickAxes(comp, normX, normY, leftHanded)
                updateWasd(comp.id, nx, ny)
            }
            ComponentKind.Touchpad -> {
                connProvider()?.sendMouseMove((dx * 1.2f).roundToInt().toShort(), (dy * 1.2f).roundToInt().toShort())
            }
            else -> {}
        }
    }

    private fun onUpFallback(comp: VirtualComponentSpec) {
        when (comp.kind) {
            ComponentKind.AnalogJoystick -> updateStick(comp.id, 0f, 0f)
            ComponentKind.KeyboardJoystick -> syncSourceKeys(comp.id, emptySet())
            else -> if (!comp.isToggle) releaseDigitalFallback(comp)
        }
    }

    private fun pressDigitalFallback(comp: VirtualComponentSpec) {
        if (comp.id == "lt") { leftTrigger = 0xFF.toByte(); sendGamepad(); return }
        if (comp.id == "rt") { rightTrigger = 0xFF.toByte(); sendGamepad(); return }
        gamepadFlagFor(comp.id)?.let { flag -> buttonFlags = buttonFlags or flag; sendGamepad(); return }
        mouseButtonFor(comp)?.let { btn -> acquireMouse(comp.id, btn); return }
        for (vk in keyboardVksFor(comp)) acquireKey(comp.id, vk)
    }

    private fun releaseDigitalFallback(comp: VirtualComponentSpec) {
        if (comp.id == "lt") { leftTrigger = 0; sendGamepad(); return }
        if (comp.id == "rt") { rightTrigger = 0; sendGamepad(); return }
        gamepadFlagFor(comp.id)?.let { flag -> buttonFlags = buttonFlags and flag.inv(); sendGamepad(); return }
        mouseButtonFor(comp)?.let { btn -> releaseMouse(comp.id, btn); return }
        syncSourceKeys(comp.id, emptySet())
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

    private fun updateStick(id: String, nx: Float, ny: Float) {
        val sx = (nx.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
        val sy = ((-ny).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
        if (id == "left_stick") { leftStickX = sx; leftStickY = sy } else { rightStickX = sx; rightStickY = sy }
        sendGamepad()
    }

    private fun updateWasd(sourceId: String, nx: Float, ny: Float) {
        val desired = mutableSetOf<Int>()
        if (ny < -0.28f) desired.add(0x57)
        if (ny > 0.28f) desired.add(0x53)
        if (nx < -0.28f) desired.add(0x41)
        if (nx > 0.28f) desired.add(0x44)
        syncSourceKeys(sourceId, desired)
    }

    private fun sendGamepad() {
        connProvider()?.sendControllerInput(0.toShort(), 1.toShort(), buttonFlags, leftTrigger, rightTrigger, leftStickX, leftStickY, rightStickX, rightStickY)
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

    private fun stickAxes(comp: VirtualComponentSpec, normX: Float, normY: Float, leftHanded: Boolean): Pair<Float, Float> {
        val cx = if (leftHanded) 1f - comp.x else comp.x
        var dx = (normX - cx) / (comp.width * 0.5f).coerceAtLeast(0.01f)
        var dy = (normY - comp.y) / (comp.height * 0.5f).coerceAtLeast(0.01f)
        val mag = hypot(dx, dy)
        if (mag > 1f) { dx /= mag; dy /= mag }
        return if (mag < 0.10f) 0f to 0f else dx to dy
    }

    private fun gamepadFlagFor(id: String): Int? = when (id) {
        "btn_a" -> InputProtocolConstants.A_FLAG
        "btn_b" -> InputProtocolConstants.B_FLAG
        "btn_x" -> InputProtocolConstants.X_FLAG
        "btn_y" -> InputProtocolConstants.Y_FLAG
        "lb" -> InputProtocolConstants.LB_FLAG
        "rb" -> InputProtocolConstants.RB_FLAG
        "view" -> InputProtocolConstants.BACK_FLAG
        "menu" -> InputProtocolConstants.PLAY_FLAG
        "dpad_up" -> InputProtocolConstants.UP_FLAG
        "dpad_down" -> InputProtocolConstants.DOWN_FLAG
        "dpad_left" -> InputProtocolConstants.LEFT_FLAG
        "dpad_right" -> InputProtocolConstants.RIGHT_FLAG
        else -> null
    }

    private fun mouseButtonFor(comp: VirtualComponentSpec): Byte? = when {
        comp.id == "lmb" || comp.label.equals("LMB", ignoreCase = true) -> InputProtocolConstants.MOUSE_LEFT
        comp.id == "rmb" || comp.id == "cam_hold" || comp.label.equals("RMB", ignoreCase = true) -> InputProtocolConstants.MOUSE_RIGHT
        comp.id == "mmb" || comp.label.equals("MMB", ignoreCase = true) -> InputProtocolConstants.MOUSE_MIDDLE
        else -> null
    }

    private fun keyboardVksFor(comp: VirtualComponentSpec): List<Int> = when (comp.id) {
        "sprint" -> listOf(0xA0)
        "attack" -> listOf(0x46)
        "skill_1" -> listOf(0x31)
        "combo_ctrl1" -> listOf(0xA2, 0x31)
        "inventory" -> listOf(0x49)
        "map" -> listOf(0x4D)
        else -> emptyList()
    }
}
