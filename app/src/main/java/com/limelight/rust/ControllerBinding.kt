package com.limelight.rust

import org.json.JSONArray
import org.json.JSONObject

/**
 * What a virtual component does when touched. Mirrors `moonlight_input_engine::InputBinding`
 * (see `crates/input-engine/src/bindings.rs`) one-to-one so the JSON produced by [toRustJson]
 * is exactly what the Rust engine deserialises — no id/label guessing at dispatch time.
 */
sealed interface ComponentBinding {
    val summary: String
    fun toRustJson(): JSONObject

    data class Key(val key: String) : ComponentBinding {
        override val summary get() = "Key ${KeyCatalog.label(key)}"
        override fun toRustJson() = JSONObject().put("type", "keyboard").put("key", key)
    }

    /** Several keys pressed together, e.g. `LEFT_CTRL + KEY1` or `LEFT_ALT + TAB`. */
    data class Combo(val keys: List<String>) : ComponentBinding {
        override val summary get() = keys.joinToString(" + ") { KeyCatalog.label(it) }
        override fun toRustJson() = JSONObject().put("type", "combination").put("keys", JSONArray(keys))
    }

    /** `button` is `left`, `middle`, `right`, `x1` or `x2`. */
    data class Mouse(val button: String) : ComponentBinding {
        override val summary get() = "Mouse ${button.replaceFirstChar { it.uppercase() }}"
        override fun toRustJson() = JSONObject().put("type", "mouse_button").put("button", button)
    }

    data class Scroll(val axis: String, val delta: Int) : ComponentBinding {
        override val summary get() = "Scroll ${axis} ${if (delta >= 0) "+" else ""}$delta"
        override fun toRustJson() =
            JSONObject().put("type", "scroll").put("axis", axis).put("delta", delta)
    }

    /** `button` uses `GamepadButton` snake_case names (`a`, `left_bumper`, `dpad_up`, ...). */
    data class PadButton(val button: String) : ComponentBinding {
        override val summary get() = "Gamepad ${button.replace('_', ' ')}"
        override fun toRustJson() = JSONObject().put("type", "gamepad_button").put("button", button)
    }

    data class PadStick(val stick: String, val deadZone: Float = 0.12f, val sensitivity: Float = 1f) : ComponentBinding {
        override val summary get() = "Gamepad $stick stick"
        override fun toRustJson() = JSONObject().put("type", "gamepad_stick").put("stick", stick)
            .put("dead_zone", deadZone.toDouble()).put("sensitivity", sensitivity.toDouble())
    }

    data class PadTrigger(val trigger: String) : ComponentBinding {
        override val summary get() = "Gamepad $trigger trigger"
        override fun toRustJson() = JSONObject().put("type", "gamepad_trigger").put("trigger", trigger)
    }

    /** Stick/D-pad mapped onto four keyboard keys (WASD, arrows, ...). */
    data class Directional(
        val up: String = "W",
        val down: String = "S",
        val left: String = "A",
        val right: String = "D",
        val threshold: Float = 0.25f,
    ) : ComponentBinding {
        override val summary get() = listOf(up, left, down, right).joinToString(" / ") { KeyCatalog.label(it) }
        override fun toRustJson() = JSONObject().put("type", "keyboard_directional")
            .put("up", up).put("down", down).put("left", left).put("right", right)
            .put("threshold", threshold.toDouble())
    }

    data class MouseMove(val sensitivity: Float = 1.2f) : ComponentBinding {
        override val summary get() = "Mouse move (relative)"
        override fun toRustJson() = JSONObject().put("type", "mouse_move").put("mode", "relative")
            .put("sensitivity", sensitivity.toDouble())
    }

    data object SoftKeyboard : ComponentBinding {
        override val summary get() = "Software keyboard"
        override fun toRustJson() = JSONObject().put("type", "invoke_software_keyboard")
    }

    data object None : ComponentBinding {
        override val summary get() = "Unbound"
        override fun toRustJson() = JSONObject().put("type", "none")
    }

    companion object {
        fun fromRustJson(o: JSONObject): ComponentBinding = when (o.optString("type")) {
            "keyboard" -> Key(o.getString("key"))
            "combination" -> {
                val a = o.getJSONArray("keys")
                Combo((0 until a.length()).map { a.getString(it) })
            }
            "mouse_button" -> Mouse(o.getString("button"))
            "scroll" -> Scroll(o.optString("axis", "vertical"), o.optInt("delta", 120))
            "gamepad_button" -> PadButton(o.getString("button"))
            "gamepad_stick" -> PadStick(
                o.getString("stick"),
                o.optDouble("dead_zone", 0.12).toFloat(),
                o.optDouble("sensitivity", 1.0).toFloat(),
            )
            "gamepad_trigger" -> PadTrigger(o.getString("trigger"))
            "keyboard_directional" -> Directional(
                o.optString("up", "W"), o.optString("down", "S"),
                o.optString("left", "A"), o.optString("right", "D"),
                o.optDouble("threshold", 0.25).toFloat(),
            )
            "mouse_move" -> MouseMove(o.optDouble("sensitivity", 1.2).toFloat())
            "invoke_software_keyboard" -> SoftKeyboard
            else -> None
        }
    }
}

/** Selectable keyboard keys (serde names of `moonlight_core::KeyCode`) with Windows VK codes. */
object KeyCatalog {
    data class Entry(val name: String, val label: String, val vk: Int)

    val entries: List<Entry> = buildList {
        for (c in 'A'..'Z') add(Entry(c.toString(), c.toString(), 0x41 + (c - 'A')))
        for (d in 0..9) add(Entry("KEY$d", d.toString(), 0x30 + d))
        for (f in 1..12) add(Entry("F$f", "F$f", 0x6F + f))
        addAll(
            listOf(
                Entry("SPACE", "Space", 0x20), Entry("ENTER", "Enter", 0x0D), Entry("ESCAPE", "Esc", 0x1B),
                Entry("TAB", "Tab", 0x09), Entry("BACKSPACE", "Bksp", 0x08), Entry("CAPS_LOCK", "Caps", 0x14),
                Entry("LEFT_SHIFT", "Shift", 0xA0), Entry("RIGHT_SHIFT", "R-Shift", 0xA1),
                Entry("LEFT_CTRL", "Ctrl", 0xA2), Entry("RIGHT_CTRL", "R-Ctrl", 0xA3),
                Entry("LEFT_ALT", "Alt", 0xA4), Entry("RIGHT_ALT", "R-Alt", 0xA5),
                Entry("LEFT_META", "Win", 0x5B), Entry("RIGHT_META", "R-Win", 0x5C),
                Entry("UP", "↑", 0x26), Entry("DOWN", "↓", 0x28), Entry("LEFT", "←", 0x25), Entry("RIGHT", "→", 0x27),
                Entry("HOME", "Home", 0x24), Entry("END", "End", 0x23), Entry("PAGE_UP", "PgUp", 0x21),
                Entry("PAGE_DOWN", "PgDn", 0x22), Entry("INSERT", "Ins", 0x2D), Entry("DELETE", "Del", 0x2E),
                Entry("MINUS", "-", 0xBD), Entry("EQUALS", "=", 0xBB), Entry("LEFT_BRACKET", "[", 0xDB),
                Entry("RIGHT_BRACKET", "]", 0xDD), Entry("BACKSLASH", "\\", 0xDC), Entry("SEMICOLON", ";", 0xBA),
                Entry("QUOTE", "'", 0xDE), Entry("GRAVE", "`", 0xC0), Entry("COMMA", ",", 0xBC),
                Entry("PERIOD", ".", 0xBE), Entry("SLASH", "/", 0xBF), Entry("PRINT_SCREEN", "PrtSc", 0x2C),
                Entry("SCROLL_LOCK", "ScrLk", 0x91), Entry("PAUSE", "Pause", 0x13),
            ),
        )
    }

    private val byName = entries.associateBy { it.name }

    fun label(name: String): String = byName[name]?.label ?: name
    fun vk(name: String): Int? = byName[name]?.vk
    fun isModifier(name: String) = name.startsWith("LEFT_") && name != "LEFT_BRACKET" && name != "LEFT" ||
        name.startsWith("RIGHT_") && name != "RIGHT_BRACKET" && name != "RIGHT"

    /** Best-effort legacy label → key name (used to migrate profiles saved before bindings existed). */
    fun fromLabel(label: String): String? {
        val up = label.trim().uppercase()
        entries.firstOrNull { it.name == up || it.label.uppercase() == up }?.let { return it.name }
        return when (up) {
            "ESC" -> "ESCAPE"
            "SHIFT" -> "LEFT_SHIFT"
            "CTRL" -> "LEFT_CTRL"
            "ALT" -> "LEFT_ALT"
            else -> null
        }
    }
}

val GAMEPAD_BUTTON_NAMES = listOf(
    "a", "b", "x", "y", "left_bumper", "right_bumper", "start", "back",
    "dpad_up", "dpad_down", "dpad_left", "dpad_right",
    "left_stick_click", "right_stick_click", "special",
)
