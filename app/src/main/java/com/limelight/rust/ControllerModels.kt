package com.limelight.rust

import androidx.compose.runtime.Immutable

enum class OperatingMode(val label: String, val subtitle: String) {
    GameStreaming("Game Streaming", "Low-latency video, audio & controller"),
    RemoteDesktop("Remote Desktop", "Touchpad, pointer, scroll & shortcuts"),
    ControllerOnly("Controller Only", "Wireless input without video or audio"),
}

enum class ControllerMaterialPreset(val displayName: String) {
    Minimal("Minimal"),
    FrostedGlass("Frosted Glass"),
    Graphite("Graphite"),
    Transparent("Transparent"),
    Oled("OLED"),
    Custom("Custom"),
}

enum class ComponentKind {
    MomentaryButton,
    ToggleButton,
    HoldButton,
    AnalogJoystick,
    KeyboardJoystick,
    DirectionalPad,
    Touchpad,
    MouseButton,
    ScrollButton,
    KeyboardLauncher,
    ModifierKey,
    CombinationButton,
    AnalogSlider,
    LayerSwitchButton,
    RadialMenu,
}

enum class ComponentShape {
    Circle,
    RoundedRect,
    Capsule,
    Diamond,
}

@Immutable
data class VirtualComponentSpec(
    val id: String,
    val kind: ComponentKind,
    val label: String,
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val shape: ComponentShape = ComponentShape.Circle,
    val bindingSummary: String = "",
    val layer: String = "default",
    val isToggle: Boolean = false,
    val hapticFeedback: Boolean = true,
    /** Explicit input binding. 
ull only for legacy saved profiles; see [LegacyBindingMigration]. */
    val binding: ComponentBinding? = null,
)

@Immutable
data class ControllerProfileSpec(
    val id: String,
    val name: String,
    val components: List<VirtualComponentSpec>,
    val layers: List<String> = listOf("default"),
)

object BuiltinProfiles {
    fun xboxStandard(): ControllerProfileSpec = ControllerProfileSpec(
        id = "preset_xbox_standard",
        name = "Xbox Standard",
        components = listOf(
            VirtualComponentSpec("left_stick", ComponentKind.AnalogJoystick, "LS", 0.16f, 0.58f, 0.20f, 0.34f, bindingSummary = "Gamepad Left Stick", binding = ComponentBinding.PadStick("left")),
            VirtualComponentSpec("right_stick", ComponentKind.AnalogJoystick, "RS", 0.72f, 0.72f, 0.20f, 0.34f, bindingSummary = "Gamepad Right Stick", binding = ComponentBinding.PadStick("right")),
            VirtualComponentSpec("lt", ComponentKind.AnalogSlider, "LT", 0.10f, 0.16f, 0.09f, 0.10f, ComponentShape.Capsule, "Left Trigger", binding = ComponentBinding.PadTrigger("left")),
            VirtualComponentSpec("rt", ComponentKind.AnalogSlider, "RT", 0.90f, 0.16f, 0.09f, 0.10f, ComponentShape.Capsule, "Right Trigger", binding = ComponentBinding.PadTrigger("right")),
            VirtualComponentSpec("lb", ComponentKind.MomentaryButton, "LB", 0.10f, 0.30f, 0.09f, 0.08f, ComponentShape.Capsule, "Left Bumper", binding = ComponentBinding.PadButton("left_bumper")),
            VirtualComponentSpec("rb", ComponentKind.MomentaryButton, "RB", 0.90f, 0.30f, 0.09f, 0.08f, ComponentShape.Capsule, "Right Bumper", binding = ComponentBinding.PadButton("right_bumper")),
            VirtualComponentSpec("view", ComponentKind.MomentaryButton, "View", 0.42f, 0.16f, 0.09f, 0.08f, ComponentShape.Capsule, "Back / View", binding = ComponentBinding.PadButton("back")),
            VirtualComponentSpec("menu", ComponentKind.MomentaryButton, "Menu", 0.58f, 0.16f, 0.09f, 0.08f, ComponentShape.Capsule, "Start / Menu", binding = ComponentBinding.PadButton("start")),
            VirtualComponentSpec("btn_a", ComponentKind.MomentaryButton, "A", 0.84f, 0.62f, 0.08f, 0.14f, bindingSummary = "Gamepad A", binding = ComponentBinding.PadButton("a")),
            VirtualComponentSpec("btn_b", ComponentKind.MomentaryButton, "B", 0.91f, 0.50f, 0.08f, 0.14f, bindingSummary = "Gamepad B", binding = ComponentBinding.PadButton("b")),
            VirtualComponentSpec("btn_x", ComponentKind.MomentaryButton, "X", 0.77f, 0.50f, 0.08f, 0.14f, bindingSummary = "Gamepad X", binding = ComponentBinding.PadButton("x")),
            VirtualComponentSpec("btn_y", ComponentKind.MomentaryButton, "Y", 0.84f, 0.38f, 0.08f, 0.14f, bindingSummary = "Gamepad Y", binding = ComponentBinding.PadButton("y")),
            VirtualComponentSpec("dpad_up", ComponentKind.DirectionalPad, "â†‘", 0.28f, 0.68f, 0.07f, 0.12f, ComponentShape.RoundedRect, "D-Pad Up", binding = ComponentBinding.PadButton("dpad_up")),
            VirtualComponentSpec("dpad_down", ComponentKind.DirectionalPad, "â†“", 0.28f, 0.86f, 0.07f, 0.12f, ComponentShape.RoundedRect, "D-Pad Down", binding = ComponentBinding.PadButton("dpad_down")),
            VirtualComponentSpec("dpad_left", ComponentKind.DirectionalPad, "â†", 0.22f, 0.77f, 0.07f, 0.12f, ComponentShape.RoundedRect, "D-Pad Left", binding = ComponentBinding.PadButton("dpad_left")),
            VirtualComponentSpec("dpad_right", ComponentKind.DirectionalPad, "â†’", 0.34f, 0.77f, 0.07f, 0.12f, ComponentShape.RoundedRect, "D-Pad Right", binding = ComponentBinding.PadButton("dpad_right")),
        ),
    )

    fun nintendoSwitchLayout(): ControllerProfileSpec = xboxStandard().let { base ->
        base.copy(
            id = "preset_nintendo_switch_layout",
            name = "Nintendo Switch Layout",
            components = base.components.map { comp ->
                when (comp.id) {
                    "btn_a" -> comp.copy(label = "B")
                    "btn_b" -> comp.copy(label = "A")
                    "btn_x" -> comp.copy(label = "Y")
                    "btn_y" -> comp.copy(label = "X")
                    "view" -> comp.copy(label = "âˆ’")
                    "menu" -> comp.copy(label = "+")
                    "lb" -> comp.copy(label = "L")
                    "rb" -> comp.copy(label = "R")
                    "lt" -> comp.copy(label = "ZL")
                    "rt" -> comp.copy(label = "ZR")
                    else -> comp
                }
            },
        )
    }

    fun mmorpgCustom(): ControllerProfileSpec = ControllerProfileSpec(
        id = "preset_mmorpg_sample",
        name = "MMORPG Custom",
        components = listOf(
            VirtualComponentSpec("movement", ComponentKind.KeyboardJoystick, "WASD", 0.16f, 0.65f, 0.20f, 0.34f, bindingSummary = "W / A / S / D", binding = ComponentBinding.Directional()),
            VirtualComponentSpec("sprint", ComponentKind.ToggleButton, "Sprint", 0.08f, 0.34f, 0.09f, 0.14f, ComponentShape.Capsule, "Toggle Left Shift", isToggle = true, binding = ComponentBinding.Key("LEFT_SHIFT")),
            VirtualComponentSpec("camera_pad", ComponentKind.Touchpad, "Camera", 0.66f, 0.48f, 0.24f, 0.42f, ComponentShape.RoundedRect, "Mouse Relative", binding = ComponentBinding.MouseMove()),
            VirtualComponentSpec("attack", ComponentKind.MomentaryButton, "Attack", 0.88f, 0.72f, 0.09f, 0.15f, bindingSummary = "Key F", binding = ComponentBinding.Key("F")),
            VirtualComponentSpec("skill_1", ComponentKind.MomentaryButton, "1", 0.78f, 0.82f, 0.08f, 0.14f, bindingSummary = "Key 1", binding = ComponentBinding.Key("KEY1")),
            VirtualComponentSpec("combo_ctrl1", ComponentKind.CombinationButton, "Ctrl+1", 0.88f, 0.50f, 0.09f, 0.14f, ComponentShape.RoundedRect, "Ctrl + 1", binding = ComponentBinding.Combo(listOf("LEFT_CTRL", "KEY1"))),
            VirtualComponentSpec("inventory", ComponentKind.MomentaryButton, "Bag", 0.50f, 0.14f, 0.08f, 0.12f, ComponentShape.Capsule, "Key I", binding = ComponentBinding.Key("I")),
            VirtualComponentSpec("map", ComponentKind.MomentaryButton, "Map", 0.60f, 0.14f, 0.08f, 0.12f, ComponentShape.Capsule, "Key M", binding = ComponentBinding.Key("M")),
            VirtualComponentSpec("cam_hold", ComponentKind.MouseButton, "RMB", 0.90f, 0.28f, 0.09f, 0.12f, ComponentShape.Capsule, "Right Mouse", binding = ComponentBinding.Mouse("right")),
        ),
    )

    fun allPresets(): List<ControllerProfileSpec> = listOf(
        xboxStandard(),
        nintendoSwitchLayout(),
        mmorpgCustom(),
    )
}
