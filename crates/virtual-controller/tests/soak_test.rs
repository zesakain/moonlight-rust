//! Long-session soak test for `VirtualControllerRuntime`:
//! simulates thousands of rapid multi-touch cycles (analog sticks + face buttons + pause/release_all)
//! and asserts bounded state with zero stuck inputs or panics.

use moonlight_controller_profile::presets;
use moonlight_input_engine::DispatchEvent;
use moonlight_virtual_controller::VirtualControllerRuntime;

#[test]
fn soak_virtual_controller_thousands_of_multitouch_cycles() {
    let profile = presets::xbox_standard();
    let mut rt = VirtualControllerRuntime::new(profile, 2400.0, 1080.0);

    let mut total_events = 0usize;
    for cycle in 0..5_000usize {
        let angle = (cycle as f32) * 0.05;
        let sx = 0.18 + angle.cos() * 0.08;
        let sy = 0.68 + angle.sin() * 0.08;

        if cycle == 0 {
            total_events += rt.pointer_down_component(1, "left_stick", sx, sy).len();
        } else {
            total_events += rt.pointer_move(1, sx, sy).len();
        }

        if cycle % 10 == 0 {
            total_events += rt.pointer_down_component(2, "btn_a", 0.85, 0.72).len();
        } else if cycle % 10 == 5 {
            total_events += rt.pointer_up(2, 0.85, 0.72).len();
        }

        // Periodic lifecycle pause / network hiccup simulation
        if cycle % 1_000 == 999 {
            let released = rt.release_all();
            total_events += released.len();
            // Re-press stick after resume
            total_events += rt.pointer_down_component(1, "left_stick", sx, sy).len();
        }
    }

    let final_release = rt.release_all();
    assert!(total_events > 5_000);
    // Final release must zero out gamepad axes/buttons cleanly.
    assert!(
        final_release.iter().any(|ev| matches!(
            ev,
            DispatchEvent::GamepadState(state)
                if state.buttons.is_empty()
                    && state.left_stick_x == 0
                    && state.left_stick_y == 0
                    && state.right_stick_x == 0
                    && state.right_stick_y == 0
        )),
        "release_all() must emit neutral gamepad state"
    );
}
