//! Physical Android gamepad state normalizer in Rust (Phase 3 replacement for `ControllerHandler.java`).

use crate::engine::GamepadState;
use moonlight_core::GamepadButtons;

/// Normalizes a raw `[-1.0, 1.0]` analog stick pair with radial deadzone into signed 16-bit
/// GameStream axis coordinates (`-32768..=32767`).
pub fn normalize_stick(x: f32, y: f32, deadzone: f32) -> (i16, i16) {
    let mag = (x * x + y * y).sqrt();
    if mag <= deadzone || !mag.is_finite() {
        return (0, 0);
    }
    let clamped_mag = mag.min(1.0);
    let scaled = ((clamped_mag - deadzone) / (1.0 - deadzone).max(0.001)).clamp(0.0, 1.0);
    let nx = (x / mag) * scaled;
    let ny = (y / mag) * scaled;
    (
        (nx * i16::MAX as f32).round() as i16,
        (ny * i16::MAX as f32).round() as i16,
    )
}

/// Normalizes a raw `[0.0, 1.0]` trigger into `0..=255`.
pub fn normalize_trigger(value: f32, deadzone: f32) -> u8 {
    if value <= deadzone || !value.is_finite() {
        return 0;
    }
    let scaled = ((value.min(1.0) - deadzone) / (1.0 - deadzone).max(0.001)).clamp(0.0, 1.0);
    (scaled * 255.0).round() as u8
}

/// Maps standard Android `KeyEvent.KEYCODE_BUTTON_*` codes into [`GamepadButtons`].
pub fn android_keycode_to_gamepad_button(android_keycode: i32) -> Option<GamepadButtons> {
    match android_keycode {
        96 => Some(GamepadButtons::A),             // KEYCODE_BUTTON_A
        97 => Some(GamepadButtons::B),             // KEYCODE_BUTTON_B
        99 => Some(GamepadButtons::X),             // KEYCODE_BUTTON_X
        100 => Some(GamepadButtons::Y),            // KEYCODE_BUTTON_Y
        102 => Some(GamepadButtons::LEFT_BUMPER),  // KEYCODE_BUTTON_L1
        103 => Some(GamepadButtons::RIGHT_BUMPER), // KEYCODE_BUTTON_R1
        106 => Some(GamepadButtons::LEFT_STICK),   // KEYCODE_BUTTON_THUMBL
        107 => Some(GamepadButtons::RIGHT_STICK),  // KEYCODE_BUTTON_THUMBR
        108 => Some(GamepadButtons::START),        // KEYCODE_BUTTON_START
        109 => Some(GamepadButtons::BACK),         // KEYCODE_BUTTON_SELECT
        110 => Some(GamepadButtons::SPECIAL),      // KEYCODE_BUTTON_MODE
        19 => Some(GamepadButtons::UP),            // KEYCODE_DPAD_UP
        20 => Some(GamepadButtons::DOWN),          // KEYCODE_DPAD_DOWN
        21 => Some(GamepadButtons::LEFT),          // KEYCODE_DPAD_LEFT
        22 => Some(GamepadButtons::RIGHT),         // KEYCODE_DPAD_RIGHT
        _ => None,
    }
}

/// Applies an Android gamepad key press/release to [`GamepadState`].
pub fn apply_android_gamepad_key(
    state: &mut GamepadState,
    android_keycode: i32,
    pressed: bool,
) -> bool {
    let Some(btn) = android_keycode_to_gamepad_button(android_keycode) else {
        return false;
    };
    if pressed {
        state.buttons.insert(btn);
    } else {
        state.buttons.remove(btn);
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_physical_gamepad_axes_and_buttons() {
        assert_eq!(normalize_stick(0.05, -0.05, 0.12), (0, 0));
        let (lx, ly) = normalize_stick(1.0, 0.0, 0.10);
        assert_eq!(lx, i16::MAX);
        assert_eq!(ly, 0);
        assert_eq!(normalize_trigger(0.02, 0.05), 0);
        assert_eq!(normalize_trigger(1.0, 0.05), 255);

        let mut gp = GamepadState::default();
        assert!(apply_android_gamepad_key(&mut gp, 96, true));
        assert!(gp.buttons.contains(GamepadButtons::A));
        assert!(apply_android_gamepad_key(&mut gp, 96, false));
        assert!(!gp.buttons.contains(GamepadButtons::A));
    }
}
