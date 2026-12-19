//! Contract test: the exact JSON shape produced by Kotlin `ControllerProfileJson.toRustJson`
//! must parse in the Rust engine and produce the expected GameStream packets.
//!
//! Regression for "input largely nonfunctional": a profile that fails to parse makes the Android
//! `LiveInputDispatcher` silently fall back, and a binding that is mis-named silently does nothing.

use moonlight_controller_profile::ControllerProfile;
use moonlight_input_engine::DispatchEvent;
use moonlight_protocol::GameStreamInputPacket;
use moonlight_virtual_controller::VirtualControllerRuntime;

#[allow(clippy::too_many_arguments)]
fn comp(
    id: &str,
    ty: &str,
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    binding: &str,
    behavior: &str,
) -> String {
    format!(
        r#"{{"id":"{id}","type":"{ty}","ui_kind":"X","x":{x},"y":{y},"width":{w},"height":{h},
        "shape":"circle","label":"L","binding":{binding},"touch_behavior":"{behavior}",
        "visible":true,"layer":"default","haptic_feedback":true}}"#
    )
}

fn profile(components: &[String]) -> String {
    format!(
        r#"{{"schema_version":1,"id":"kt","name":"Kotlin","orientation":"landscape",
        "layers":["default"],"components":[{}]}}"#,
        components.join(",")
    )
}

fn runtime(components: &[String]) -> VirtualControllerRuntime {
    let p = ControllerProfile::from_json_str(&profile(components)).expect("kotlin JSON must parse");
    VirtualControllerRuntime::new(p, 1920.0, 1080.0)
}

fn pkts(events: &[DispatchEvent]) -> Vec<GameStreamInputPacket> {
    events
        .iter()
        .filter_map(|e| GameStreamInputPacket::from_dispatch_event(e, 1920, 1080))
        .collect()
}

#[test]
fn gamepad_button_a_sets_and_clears_flag_with_controller_zero() {
    let mut rt = runtime(&[comp(
        "btn_a",
        "momentary_button",
        0.8,
        0.6,
        0.08,
        0.14,
        r#"{"type":"gamepad_button","button":"a"}"#,
        "momentary",
    )]);
    let down = pkts(&rt.pointer_down_component(1, "btn_a", 0.8, 0.6));
    assert!(
        matches!(
            down.as_slice(),
            [GameStreamInputPacket::MultiController {
                controller_number: 0,
                active_gamepad_mask: 1,
                button_flags: 0x1000,
                ..
            }]
        ),
        "{down:?}"
    );
    let up = pkts(&rt.pointer_up(1, 0.8, 0.6));
    assert!(
        matches!(
            up.as_slice(),
            [GameStreamInputPacket::MultiController {
                button_flags: 0,
                ..
            }]
        ),
        "{up:?}"
    );
}

#[test]
fn two_simultaneous_gamepad_buttons_are_both_held() {
    let mut rt = runtime(&[
        comp(
            "a",
            "momentary_button",
            0.8,
            0.6,
            0.08,
            0.14,
            r#"{"type":"gamepad_button","button":"a"}"#,
            "momentary",
        ),
        comp(
            "b",
            "momentary_button",
            0.9,
            0.5,
            0.08,
            0.14,
            r#"{"type":"gamepad_button","button":"b"}"#,
            "momentary",
        ),
    ]);
    rt.pointer_down_component(1, "a", 0.8, 0.6);
    let both = pkts(&rt.pointer_down_component(2, "b", 0.9, 0.5));
    assert!(
        matches!(
            both.last(),
            Some(GameStreamInputPacket::MultiController {
                button_flags: 0x3000,
                ..
            })
        ),
        "{both:?}"
    );
}

#[test]
fn left_stick_full_right_and_up() {
    let mut rt = runtime(&[comp(
        "left_stick",
        "analog_joystick",
        0.2,
        0.6,
        0.2,
        0.34,
        r#"{"type":"gamepad_stick","stick":"left","dead_zone":0.12,"sensitivity":1.0}"#,
        "momentary",
    )]);
    // Far right of the stick circle (radius = min(384, 367.2)/2 px = 183.6 px) => full +X.
    let ev = pkts(&rt.pointer_down_component(1, "left_stick", 0.2 + 0.2, 0.6));
    match ev.last() {
        Some(GameStreamInputPacket::MultiController {
            left_stick_x,
            left_stick_y,
            ..
        }) => {
            assert!(*left_stick_x > 30000, "x={left_stick_x}");
            assert!(left_stick_y.abs() < 500, "y={left_stick_y}");
        }
        other => panic!("unexpected {other:?}"),
    }
    // Finger moved UP on screen => positive Y (XInput/Sunshine convention).
    let ev = pkts(&rt.pointer_move(1, 0.2, 0.6 - 0.3));
    match ev.last() {
        Some(GameStreamInputPacket::MultiController { left_stick_y, .. }) => {
            assert!(*left_stick_y > 30000, "y={left_stick_y}");
        }
        other => panic!("unexpected {other:?}"),
    }
    // Lift => centred.
    let ev = pkts(&rt.pointer_up(1, 0.2, 0.6));
    assert!(
        matches!(
            ev.last(),
            Some(GameStreamInputPacket::MultiController {
                left_stick_x: 0,
                left_stick_y: 0,
                ..
            })
        ),
        "{ev:?}"
    );
}

#[test]
fn diagonal_stick_never_exceeds_full_deflection() {
    let mut rt = runtime(&[comp(
        "left_stick",
        "analog_joystick",
        0.2,
        0.6,
        0.2,
        0.34,
        r#"{"type":"gamepad_stick","stick":"left","dead_zone":0.0,"sensitivity":1.0}"#,
        "momentary",
    )]);
    let ev = pkts(&rt.pointer_down_component(1, "left_stick", 0.4, 0.3));
    if let Some(GameStreamInputPacket::MultiController {
        left_stick_x,
        left_stick_y,
        ..
    }) = ev.last()
    {
        let mag = ((*left_stick_x as f32).powi(2) + (*left_stick_y as f32).powi(2)).sqrt();
        assert!(mag <= 32768.0 * 1.01, "magnitude {mag}");
    } else {
        panic!("no controller packet: {ev:?}");
    }
}

#[test]
fn trigger_press_is_full_deflection() {
    let mut rt = runtime(&[comp(
        "lt",
        "momentary_button",
        0.1,
        0.16,
        0.09,
        0.1,
        r#"{"type":"gamepad_trigger","trigger":"left"}"#,
        "momentary",
    )]);
    let ev = pkts(&rt.pointer_down_component(1, "lt", 0.1, 0.16));
    assert!(
        matches!(
            ev.last(),
            Some(GameStreamInputPacket::MultiController {
                left_trigger: 255,
                right_trigger: 0,
                ..
            })
        ),
        "{ev:?}"
    );
}

#[test]
fn wasd_directional_emits_key_down_and_up_with_gfe_prefix() {
    let mut rt = runtime(&[comp(
        "move",
        "keyboard_joystick",
        0.16,
        0.65,
        0.2,
        0.34,
        r#"{"type":"keyboard_directional","up":"W","down":"S","left":"A","right":"D","threshold":0.25}"#,
        "momentary",
    )]);
    // Touch above centre => W.
    let down = pkts(&rt.pointer_down_component(1, "move", 0.16, 0.65 - 0.14));
    assert!(down.iter().any(|p| matches!(
        p,
        GameStreamInputPacket::Keyboard { vk_code, action: 0x03, .. } if (*vk_code as u16) == 0x8057
    )), "{down:?}");
    let up = pkts(&rt.pointer_up(1, 0.16, 0.65));
    assert!(up.iter().any(|p| matches!(
        p,
        GameStreamInputPacket::Keyboard { vk_code, action: 0x04, .. } if (*vk_code as u16) == 0x8057
    )), "{up:?}");
}

#[test]
fn arbitrary_key_toggle_stays_held_until_second_tap() {
    let mut rt = runtime(&[comp(
        "sprint",
        "toggle_button",
        0.08,
        0.34,
        0.09,
        0.14,
        r#"{"type":"keyboard","key":"LEFT_SHIFT"}"#,
        "toggle",
    )]);
    let d1 = pkts(&rt.pointer_down_component(1, "sprint", 0.08, 0.34));
    assert!(
        matches!(
            d1.as_slice(),
            [GameStreamInputPacket::Keyboard { action: 0x03, .. }]
        ),
        "{d1:?}"
    );
    let u1 = pkts(&rt.pointer_up(1, 0.08, 0.34));
    assert!(
        u1.is_empty(),
        "toggle must stay held after finger lift: {u1:?}"
    );
    let d2 = pkts(&rt.pointer_down_component(2, "sprint", 0.08, 0.34));
    assert!(
        matches!(
            d2.as_slice(),
            [GameStreamInputPacket::Keyboard { action: 0x04, .. }]
        ),
        "{d2:?}"
    );
}

#[test]
fn combination_ctrl_1_presses_both_and_releases_both() {
    let mut rt = runtime(&[comp(
        "combo",
        "combination_button",
        0.88,
        0.5,
        0.09,
        0.14,
        r#"{"type":"combination","keys":["LEFT_CTRL","KEY1"]}"#,
        "momentary",
    )]);
    let down = pkts(&rt.pointer_down_component(1, "combo", 0.88, 0.5));
    let vks: Vec<u16> = down
        .iter()
        .filter_map(|p| match p {
            GameStreamInputPacket::Keyboard {
                vk_code,
                action: 0x03,
                ..
            } => Some(*vk_code as u16),
            _ => None,
        })
        .collect();
    assert!(vks.contains(&0x80A2) && vks.contains(&0x8031), "{vks:x?}");
    let up = pkts(&rt.pointer_up(1, 0.88, 0.5));
    assert_eq!(
        up.iter()
            .filter(|p| matches!(p, GameStreamInputPacket::Keyboard { action: 0x04, .. }))
            .count(),
        2
    );
}

#[test]
fn mouse_buttons_left_right_middle_use_protocol_ids() {
    for (name, id) in [("left", 1u8), ("middle", 2), ("right", 3)] {
        let mut rt = runtime(&[comp(
            "m",
            "mouse_button",
            0.9,
            0.3,
            0.09,
            0.12,
            &format!(r#"{{"type":"mouse_button","button":"{name}"}}"#),
            "momentary",
        )]);
        let d = pkts(&rt.pointer_down_component(1, "m", 0.9, 0.3));
        assert_eq!(
            d,
            vec![GameStreamInputPacket::MouseButton {
                action: 0x07,
                button: id
            }]
        );
        let u = pkts(&rt.pointer_up(1, 0.9, 0.3));
        assert_eq!(
            u,
            vec![GameStreamInputPacket::MouseButton {
                action: 0x08,
                button: id
            }]
        );
    }
}

#[test]
fn touchpad_relative_drag_produces_mouse_move() {
    let mut rt = runtime(&[comp(
        "pad",
        "touchpad",
        0.66,
        0.48,
        0.24,
        0.42,
        r#"{"type":"mouse_move","mode":"relative","sensitivity":1.2}"#,
        "momentary",
    )]);
    rt.pointer_down_component(1, "pad", 0.6, 0.4);
    let mv = pkts(&rt.pointer_move(1, 0.61, 0.41));
    assert!(
        mv.iter().any(
            |p| matches!(p, GameStreamInputPacket::MouseMove { dx, dy } if *dx > 0 && *dy > 0)
        ),
        "{mv:?}"
    );
}

#[test]
fn scroll_button_emits_vertical_scroll() {
    let mut rt = runtime(&[comp(
        "scroll_up",
        "scroll_button",
        0.95,
        0.4,
        0.06,
        0.1,
        r#"{"type":"scroll","axis":"vertical","delta":120}"#,
        "momentary",
    )]);
    let d = pkts(&rt.pointer_down_component(1, "scroll_up", 0.95, 0.4));
    assert_eq!(
        d,
        vec![GameStreamInputPacket::MouseScrollVertical { amount: 120 }]
    );
}

#[test]
fn soft_keyboard_binding_requests_ime() {
    let mut rt = runtime(&[comp(
        "kb",
        "keyboard_launcher",
        0.5,
        0.1,
        0.08,
        0.1,
        r#"{"type":"invoke_software_keyboard"}"#,
        "momentary",
    )]);
    let ev = rt.pointer_down_component(1, "kb", 0.5, 0.1);
    assert!(ev.contains(&DispatchEvent::InvokeSoftwareKeyboard));
}

#[test]
fn release_all_clears_every_held_input() {
    let mut rt = runtime(&[
        comp(
            "a",
            "momentary_button",
            0.8,
            0.6,
            0.08,
            0.14,
            r#"{"type":"gamepad_button","button":"a"}"#,
            "momentary",
        ),
        comp(
            "k",
            "momentary_button",
            0.5,
            0.5,
            0.08,
            0.14,
            r#"{"type":"keyboard","key":"E"}"#,
            "momentary",
        ),
        comp(
            "m",
            "mouse_button",
            0.9,
            0.3,
            0.09,
            0.12,
            r#"{"type":"mouse_button","button":"left"}"#,
            "momentary",
        ),
    ]);
    rt.pointer_down_component(1, "a", 0.8, 0.6);
    rt.pointer_down_component(2, "k", 0.5, 0.5);
    rt.pointer_down_component(3, "m", 0.9, 0.3);
    let rel = pkts(&rt.release_all());
    assert!(
        rel.iter()
            .any(|p| matches!(p, GameStreamInputPacket::Keyboard { action: 0x04, .. }))
    );
    assert!(
        rel.iter()
            .any(|p| matches!(p, GameStreamInputPacket::MouseButton { action: 0x08, .. }))
    );
    assert!(rel.iter().any(|p| matches!(
        p,
        GameStreamInputPacket::MultiController {
            button_flags: 0,
            ..
        }
    )));
}

#[test]
fn all_catalog_key_names_parse() {
    // Every name in Kotlin `KeyCatalog` must be a valid serde `KeyCode`.
    let names = [
        "A",
        "Z",
        "KEY0",
        "KEY9",
        "F1",
        "F12",
        "SPACE",
        "ENTER",
        "ESCAPE",
        "TAB",
        "BACKSPACE",
        "CAPS_LOCK",
        "LEFT_SHIFT",
        "RIGHT_SHIFT",
        "LEFT_CTRL",
        "RIGHT_CTRL",
        "LEFT_ALT",
        "RIGHT_ALT",
        "LEFT_META",
        "RIGHT_META",
        "UP",
        "DOWN",
        "LEFT",
        "RIGHT",
        "HOME",
        "END",
        "PAGE_UP",
        "PAGE_DOWN",
        "INSERT",
        "DELETE",
        "MINUS",
        "EQUALS",
        "LEFT_BRACKET",
        "RIGHT_BRACKET",
        "BACKSLASH",
        "SEMICOLON",
        "QUOTE",
        "GRAVE",
        "COMMA",
        "PERIOD",
        "SLASH",
        "PRINT_SCREEN",
        "SCROLL_LOCK",
        "PAUSE",
    ];
    for n in names {
        let json = profile(&[comp(
            "k",
            "momentary_button",
            0.5,
            0.5,
            0.1,
            0.1,
            &format!(r#"{{"type":"keyboard","key":"{n}"}}"#),
            "momentary",
        )]);
        ControllerProfile::from_json_str(&json).unwrap_or_else(|e| panic!("key {n} rejected: {e}"));
    }
}

#[test]
fn all_gamepad_button_names_parse() {
    for n in [
        "a",
        "b",
        "x",
        "y",
        "left_bumper",
        "right_bumper",
        "start",
        "back",
        "dpad_up",
        "dpad_down",
        "dpad_left",
        "dpad_right",
        "left_stick_click",
        "right_stick_click",
        "special",
    ] {
        let json = profile(&[comp(
            "g",
            "momentary_button",
            0.5,
            0.5,
            0.1,
            0.1,
            &format!(r#"{{"type":"gamepad_button","button":"{n}"}}"#),
            "momentary",
        )]);
        ControllerProfile::from_json_str(&json)
            .unwrap_or_else(|e| panic!("button {n} rejected: {e}"));
    }
}
