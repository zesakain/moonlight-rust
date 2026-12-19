package com.limelight.rust

import org.json.JSONArray
import org.json.JSONObject

/**
 * Conversion between the Kotlin UI model ([ControllerProfileSpec]) and the Rust profile schema
 * (`moonlight_controller_profile::ControllerProfile`, schema_version 1).
 *
 * The same JSON is used for (a) the live Rust input engine, (b) on-device persistence and
 * (c) import/export, so a saved profile is byte-for-byte what produces host input.
 * Unknown extra keys (`ui_kind`, `binding_summary`) are ignored by serde.
 */
object ControllerProfileJson {
    fun rustComponentType(kind: ComponentKind): String = when (kind) {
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
        // Triggers are driven as full-deflection presses (UI slider is visual only).
        ComponentKind.AnalogSlider -> "momentary_button"
        ComponentKind.LayerSwitchButton -> "layer_switch_button"
        ComponentKind.RadialMenu -> "radial_menu"
    }

    private fun kindFromRustType(type: String): ComponentKind = when (type) {
        "toggle_button" -> ComponentKind.ToggleButton
        "hold_button" -> ComponentKind.HoldButton
        "analog_joystick" -> ComponentKind.AnalogJoystick
        "keyboard_joystick" -> ComponentKind.KeyboardJoystick
        "directional_pad" -> ComponentKind.DirectionalPad
        "touchpad" -> ComponentKind.Touchpad
        "mouse_button" -> ComponentKind.MouseButton
        "scroll_button" -> ComponentKind.ScrollButton
        "keyboard_launcher" -> ComponentKind.KeyboardLauncher
        "modifier_key" -> ComponentKind.ModifierKey
        "combination_button" -> ComponentKind.CombinationButton
        "analog_slider" -> ComponentKind.AnalogSlider
        "layer_switch_button" -> ComponentKind.LayerSwitchButton
        "radial_menu" -> ComponentKind.RadialMenu
        else -> ComponentKind.MomentaryButton
    }

    private fun shapeName(s: ComponentShape) = when (s) {
        ComponentShape.Circle -> "circle"
        ComponentShape.RoundedRect -> "rounded_rect"
        ComponentShape.Capsule -> "capsule"
        ComponentShape.Diamond -> "diamond"
    }

    private fun shapeFrom(s: String) = when (s) {
        "rounded_rect" -> ComponentShape.RoundedRect
        "capsule" -> ComponentShape.Capsule
        "diamond" -> ComponentShape.Diamond
        else -> ComponentShape.Circle
    }

    /** The binding the engine will really use for [c] (explicit, else legacy inference). */
    fun effectiveBinding(c: VirtualComponentSpec): ComponentBinding {
        c.binding?.let { return it }
        return when (c.kind) {
            ComponentKind.KeyboardLauncher -> ComponentBinding.SoftKeyboard
            ComponentKind.Touchpad -> ComponentBinding.MouseMove()
            else -> LegacyBindingMigration.infer(c)
        }
    }

    fun toRustJson(profile: ControllerProfileSpec, leftHanded: Boolean = false): String {
        val comps = JSONArray()
        for (c in profile.components) {
            val cx = if (leftHanded) 1f - c.x else c.x
            val behavior = when {
                c.isToggle || c.kind == ComponentKind.ToggleButton -> "toggle"
                c.kind == ComponentKind.HoldButton -> "hold"
                else -> "momentary"
            }
            val binding = effectiveBinding(c)
            comps.put(
                JSONObject().apply {
                    put("id", c.id)
                    put("type", rustComponentType(c.kind))
                    put("ui_kind", c.kind.name)
                    put("x", cx.toDouble())
                    put("y", c.y.toDouble())
                    put("width", c.width.coerceIn(0.02f, 0.99f).toDouble())
                    put("height", c.height.coerceIn(0.02f, 0.99f).toDouble())
                    put("shape", shapeName(c.shape))
                    put("label", c.label)
                    put("binding", binding.toRustJson())
                    put("touch_behavior", behavior)
                    put("visible", true)
                    put("layer", c.layer)
                    put("haptic_feedback", c.hapticFeedback)
                },
            )
        }
        return JSONObject().apply {
            put("schema_version", 1)
            put("id", profile.id)
            put("name", profile.name)
            put("orientation", "landscape")
            put("layers", JSONArray(profile.layers))
            put("components", comps)
        }.toString()
    }

    /** Parses a profile produced by [toRustJson] (or a hand-written Rust-schema profile). */
    fun fromJson(json: String): ControllerProfileSpec {
        val root = JSONObject(json)
        require(root.optInt("schema_version", 0) == 1) { "Unsupported schema_version ${root.optInt("schema_version")}" }
        val arr = root.getJSONArray("components")
        val ids = HashSet<String>()
        val comps = ArrayList<VirtualComponentSpec>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.getString("id")
            require(ids.add(id)) { "Duplicate component id '$id'" }
            val w = o.getDouble("width").toFloat()
            val h = o.getDouble("height").toFloat()
            require(w > 0f && w <= 1f && h > 0f && h <= 1f) { "Component '$id' has invalid size" }
            val kind = o.optString("ui_kind").takeIf { it.isNotEmpty() }
                ?.let { runCatching { ComponentKind.valueOf(it) }.getOrNull() }
                ?: kindFromRustType(o.optString("type"))
            val binding = o.optJSONObject("binding")?.let { ComponentBinding.fromRustJson(it) }
            comps.add(
                VirtualComponentSpec(
                    id = id,
                    kind = kind,
                    label = o.optString("label", ""),
                    x = o.getDouble("x").toFloat(),
                    y = o.getDouble("y").toFloat(),
                    width = w,
                    height = h,
                    shape = shapeFrom(o.optString("shape")),
                    bindingSummary = binding?.summary ?: "",
                    layer = o.optString("layer", "default"),
                    isToggle = o.optString("touch_behavior") == "toggle",
                    hapticFeedback = o.optBoolean("haptic_feedback", true),
                    binding = binding,
                ),
            )
        }
        val layersArr = root.optJSONArray("layers")
        val layers = if (layersArr != null) (0 until layersArr.length()).map { layersArr.getString(it) } else listOf("default")
        return ControllerProfileSpec(
            id = root.getString("id"),
            name = root.optString("name", "Imported"),
            components = comps,
            layers = layers.ifEmpty { listOf("default") },
        )
    }
}

/**
 * Infers bindings for profiles saved before explicit bindings existed (component id / label
 * conventions). New components always carry an explicit [ComponentBinding].
 */
object LegacyBindingMigration {
    fun infer(c: VirtualComponentSpec): ComponentBinding {
        when (c.kind) {
            ComponentKind.KeyboardJoystick -> return ComponentBinding.Directional()
            ComponentKind.AnalogJoystick ->
                return ComponentBinding.PadStick(if (c.id == "left_stick") "left" else "right")
            ComponentKind.ScrollButton ->
                return ComponentBinding.Scroll("vertical", if (c.id.contains("up")) 120 else -120)
            else -> {}
        }
        when (c.id) {
            "lt" -> return ComponentBinding.PadTrigger("left")
            "rt" -> return ComponentBinding.PadTrigger("right")
            "btn_a" -> return ComponentBinding.PadButton("a")
            "btn_b" -> return ComponentBinding.PadButton("b")
            "btn_x" -> return ComponentBinding.PadButton("x")
            "btn_y" -> return ComponentBinding.PadButton("y")
            "lb" -> return ComponentBinding.PadButton("left_bumper")
            "rb" -> return ComponentBinding.PadButton("right_bumper")
            "view" -> return ComponentBinding.PadButton("back")
            "menu" -> return ComponentBinding.PadButton("start")
            "dpad_up", "dpad_down", "dpad_left", "dpad_right" -> return ComponentBinding.PadButton(c.id)
            "ls_click" -> return ComponentBinding.PadButton("left_stick_click")
            "rs_click" -> return ComponentBinding.PadButton("right_stick_click")
            "combo_ctrl1" -> return ComponentBinding.Combo(listOf("LEFT_CTRL", "KEY1"))
            "sprint" -> return ComponentBinding.Key("LEFT_SHIFT")
            "attack" -> return ComponentBinding.Key("F")
            "skill_1" -> return ComponentBinding.Key("KEY1")
            "inventory" -> return ComponentBinding.Key("I")
            "map" -> return ComponentBinding.Key("M")
        }
        val mouse = when {
            c.id == "lmb" || c.label.equals("LMB", true) -> "left"
            c.id == "rmb" || c.id == "cam_hold" || c.label.equals("RMB", true) -> "right"
            c.id == "mmb" || c.label.equals("MMB", true) -> "middle"
            else -> null
        }
        if (mouse != null) return ComponentBinding.Mouse(mouse)
        KeyCatalog.fromLabel(c.label)?.let { return ComponentBinding.Key(it) }
        return ComponentBinding.None
    }
}
