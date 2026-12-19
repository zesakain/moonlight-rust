//! Moonlight Rust Companion Host Service for genuine Controller-Only Mode.
//!
//! Receives authenticated, ChaCha20-Poly1305 encrypted, replay-protected input frames
//! over UDP (no video, no audio) and injects keyboard/mouse/scroll events on the host,
//! automatically releasing all held inputs on client timeout or `ReleaseAll`.

use std::collections::{BTreeSet, HashMap};
use std::net::{SocketAddr, UdpSocket};
use std::time::{Duration, Instant};

use moonlight_core::MouseButton;
use moonlight_protocol::ControllerOnlyPayload;
use moonlight_transport::SecureChannel;

#[cfg(target_os = "linux")]
mod linux_uinput;

const DEFAULT_BIND: &str = "0.0.0.0:48099";
const CLIENT_TIMEOUT: Duration = Duration::from_secs(3);

/// Platform-independent host input injector.
pub trait HostInputInjector {
    fn key_event(&mut self, vk: u16, down: bool);
    fn mouse_move(&mut self, dx: i16, dy: i16);
    fn mouse_button(&mut self, button: MouseButton, down: bool);
    fn mouse_scroll(&mut self, dx: i16, dy: i16);
    #[allow(clippy::too_many_arguments)]
    fn gamepad_state(
        &mut self,
        _buttons: u32,
        _left_trigger: u8,
        _right_trigger: u8,
        _left_stick_x: i16,
        _left_stick_y: i16,
        _right_stick_x: i16,
        _right_stick_y: i16,
    ) {
    }
}

#[derive(Default)]
struct ClientSession {
    channel: Option<SecureChannel>,
    last_seen: Option<Instant>,
    held_keys: BTreeSet<u16>,
    held_mouse: BTreeSet<MouseButton>,
}

impl ClientSession {
    fn release_all(&mut self, injector: &mut dyn HostInputInjector) {
        let keys: Vec<u16> = self.held_keys.iter().copied().collect();
        self.held_keys.clear();
        for vk in keys {
            injector.key_event(vk, false);
        }
        let buttons: Vec<MouseButton> = self.held_mouse.iter().copied().collect();
        self.held_mouse.clear();
        for btn in buttons {
            injector.mouse_button(btn, false);
        }
        injector.gamepad_state(0, 0, 0, 0, 0, 0, 0);
    }
}

/// Logging/dry-run injector used when `--dry-run` is passed or on unsupported targets.
struct LoggingInjector;

impl HostInputInjector for LoggingInjector {
    fn key_event(&mut self, vk: u16, down: bool) {
        println!("[input] key vk=0x{vk:04X} down={down}");
    }
    fn mouse_move(&mut self, dx: i16, dy: i16) {
        println!("[input] mouse_move dx={dx} dy={dy}");
    }
    fn mouse_button(&mut self, button: MouseButton, down: bool) {
        println!("[input] mouse_button button={button:?} down={down}");
    }
    fn mouse_scroll(&mut self, dx: i16, dy: i16) {
        println!("[input] mouse_scroll dx={dx} dy={dy}");
    }
    fn gamepad_state(&mut self, buttons: u32, lt: u8, rt: u8, lx: i16, ly: i16, rx: i16, ry: i16) {
        println!(
            "[input] gamepad btn=0x{buttons:08X} lt={lt} rt={rt} ls=({lx},{ly}) rs=({rx},{ry})"
        );
    }
}

#[cfg(target_os = "windows")]
mod win32_injector {
    use super::*;
    use moonlight_core::GamepadButtons;
    use vigem_client::{Client, TargetId, XButtons, XGamepad, Xbox360Wired};

    const INPUT_MOUSE: u32 = 0;
    const INPUT_KEYBOARD: u32 = 1;
    const KEYEVENTF_KEYUP: u32 = 0x0002;
    const MOUSEEVENTF_MOVE: u32 = 0x0001;
    const MOUSEEVENTF_LEFTDOWN: u32 = 0x0002;
    const MOUSEEVENTF_LEFTUP: u32 = 0x0004;
    const MOUSEEVENTF_RIGHTDOWN: u32 = 0x0008;
    const MOUSEEVENTF_RIGHTUP: u32 = 0x0010;
    const MOUSEEVENTF_MIDDLEDOWN: u32 = 0x0020;
    const MOUSEEVENTF_MIDDLEUP: u32 = 0x0040;
    const MOUSEEVENTF_WHEEL: u32 = 0x0800;
    const MOUSEEVENTF_HWHEEL: u32 = 0x1000;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct MouseInput {
        dx: i32,
        dy: i32,
        mouse_data: u32,
        dw_flags: u32,
        time: u32,
        dw_extra_info: usize,
    }

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct KeybdInput {
        w_vk: u16,
        w_scan: u16,
        dw_flags: u32,
        time: u32,
        dw_extra_info: usize,
    }

    #[repr(C)]
    union InputUnion {
        mi: MouseInput,
        ki: KeybdInput,
    }

    #[repr(C)]
    struct Input {
        r#type: u32,
        u: InputUnion,
    }

    #[link(name = "user32")]
    unsafe extern "system" {
        fn SendInput(c_inputs: u32, p_inputs: *const Input, cb_size: i32) -> u32;
    }

    pub struct Win32Injector {
        gamepad: Option<Xbox360Wired<Client>>,
    }

    impl Win32Injector {
        pub fn new() -> Self {
            let gamepad = match Client::connect() {
                Ok(client) => {
                    let mut target = Xbox360Wired::new(client, TargetId::XBOX360_WIRED);
                    match target.plugin() {
                        Ok(()) => {
                            let _ = target.wait_ready();
                            println!(
                                "[vigem] Plugged in virtual Xbox 360 Controller via ViGEmBus (XInput ready)"
                            );
                            Some(target)
                        }
                        Err(err) => {
                            eprintln!(
                                "[vigem] Failed to plug in virtual Xbox 360 controller: {err:?}"
                            );
                            None
                        }
                    }
                }
                Err(err) => {
                    eprintln!(
                        "[vigem] ViGEmBus not available ({err:?}); keyboard/mouse only. Install ViGEmBus for virtual Xbox 360 controller."
                    );
                    None
                }
            };
            Self { gamepad }
        }

        fn send(input: Input) {
            // SAFETY: `input` is a properly initialized Win32 `INPUT` struct.
            unsafe {
                SendInput(
                    1,
                    &input as *const Input,
                    std::mem::size_of::<Input>() as i32,
                );
            }
        }
    }

    impl HostInputInjector for Win32Injector {
        fn key_event(&mut self, vk: u16, down: bool) {
            Self::send(Input {
                r#type: INPUT_KEYBOARD,
                u: InputUnion {
                    ki: KeybdInput {
                        w_vk: vk,
                        w_scan: 0,
                        dw_flags: if down { 0 } else { KEYEVENTF_KEYUP },
                        time: 0,
                        dw_extra_info: 0,
                    },
                },
            });
        }

        fn mouse_move(&mut self, dx: i16, dy: i16) {
            Self::send(Input {
                r#type: INPUT_MOUSE,
                u: InputUnion {
                    mi: MouseInput {
                        dx: dx as i32,
                        dy: dy as i32,
                        mouse_data: 0,
                        dw_flags: MOUSEEVENTF_MOVE,
                        time: 0,
                        dw_extra_info: 0,
                    },
                },
            });
        }

        fn mouse_button(&mut self, button: MouseButton, down: bool) {
            let flags = match (button, down) {
                (MouseButton::Left, true) => MOUSEEVENTF_LEFTDOWN,
                (MouseButton::Left, false) => MOUSEEVENTF_LEFTUP,
                (MouseButton::Right, true) => MOUSEEVENTF_RIGHTDOWN,
                (MouseButton::Right, false) => MOUSEEVENTF_RIGHTUP,
                (MouseButton::Middle, true) => MOUSEEVENTF_MIDDLEDOWN,
                (MouseButton::Middle, false) => MOUSEEVENTF_MIDDLEUP,
                _ => return,
            };
            Self::send(Input {
                r#type: INPUT_MOUSE,
                u: InputUnion {
                    mi: MouseInput {
                        dx: 0,
                        dy: 0,
                        mouse_data: 0,
                        dw_flags: flags,
                        time: 0,
                        dw_extra_info: 0,
                    },
                },
            });
        }

        fn mouse_scroll(&mut self, dx: i16, dy: i16) {
            if dy != 0 {
                Self::send(Input {
                    r#type: INPUT_MOUSE,
                    u: InputUnion {
                        mi: MouseInput {
                            dx: 0,
                            dy: 0,
                            mouse_data: dy as i32 as u32,
                            dw_flags: MOUSEEVENTF_WHEEL,
                            time: 0,
                            dw_extra_info: 0,
                        },
                    },
                });
            }
            if dx != 0 {
                Self::send(Input {
                    r#type: INPUT_MOUSE,
                    u: InputUnion {
                        mi: MouseInput {
                            dx: 0,
                            dy: 0,
                            mouse_data: dx as i32 as u32,
                            dw_flags: MOUSEEVENTF_HWHEEL,
                            time: 0,
                            dw_extra_info: 0,
                        },
                    },
                });
            }
        }

        fn gamepad_state(
            &mut self,
            buttons: u32,
            left_trigger: u8,
            right_trigger: u8,
            left_stick_x: i16,
            left_stick_y: i16,
            right_stick_x: i16,
            right_stick_y: i16,
        ) {
            let Some(target) = self.gamepad.as_mut() else {
                return;
            };
            let mut xbuttons = 0u16;
            let map: [(u32, u16); 15] = [
                (GamepadButtons::UP.bits(), XButtons::UP),
                (GamepadButtons::DOWN.bits(), XButtons::DOWN),
                (GamepadButtons::LEFT.bits(), XButtons::LEFT),
                (GamepadButtons::RIGHT.bits(), XButtons::RIGHT),
                (GamepadButtons::START.bits(), XButtons::START),
                (GamepadButtons::BACK.bits(), XButtons::BACK),
                (GamepadButtons::LEFT_STICK.bits(), XButtons::LTHUMB),
                (GamepadButtons::RIGHT_STICK.bits(), XButtons::RTHUMB),
                (GamepadButtons::LEFT_BUMPER.bits(), XButtons::LB),
                (GamepadButtons::RIGHT_BUMPER.bits(), XButtons::RB),
                (GamepadButtons::SPECIAL.bits(), XButtons::GUIDE),
                (GamepadButtons::A.bits(), XButtons::A),
                (GamepadButtons::B.bits(), XButtons::B),
                (GamepadButtons::X.bits(), XButtons::X),
                (GamepadButtons::Y.bits(), XButtons::Y),
            ];
            for (bit, xbtn) in map {
                if buttons & bit != 0 {
                    xbuttons |= xbtn;
                }
            }
            let state = XGamepad {
                buttons: XButtons(xbuttons),
                left_trigger,
                right_trigger,
                thumb_lx: left_stick_x,
                thumb_ly: left_stick_y,
                thumb_rx: right_stick_x,
                thumb_ry: right_stick_y,
            };
            if let Err(err) = target.update(&state) {
                eprintln!("[vigem] update failed: {err:?}");
            }
        }
    }
}

fn generate_secret() -> String {
    const CHARSET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789";
    let mut seed = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0x5EED_CAFE)
        ^ u64::from(std::process::id()).wrapping_mul(0x9E37_79B9_7F4A_7C15);
    let mut out = String::with_capacity(12);
    for _ in 0..12 {
        seed ^= seed << 13;
        seed ^= seed >> 7;
        seed ^= seed << 17;
        let idx = (seed as usize) % CHARSET.len();
        out.push(CHARSET[idx] as char);
    }
    out
}

fn pause_if_interactive(interactive: bool) {
    if interactive {
        use std::io::Write;
        print!("Press Enter to exit...");
        let _ = std::io::stdout().flush();
        let mut buf = String::new();
        let _ = std::io::stdin().read_line(&mut buf);
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let mut secret: Option<String> = None;
    let mut bind_addr = DEFAULT_BIND.to_string();
    let mut dry_run = false;

    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--secret" if i + 1 < args.len() => {
                secret = Some(args[i + 1].clone());
                i += 2;
            }
            "--bind" if i + 1 < args.len() => {
                bind_addr = args[i + 1].clone();
                i += 2;
            }
            "--dry-run" => {
                dry_run = true;
                i += 1;
            }
            _ => i += 1,
        }
    }

    let interactive = secret.is_none();
    let secret = if let Some(s) = secret {
        if s.len() < 8 {
            eprintln!("Refusing to start: --secret must be at least 8 characters.");
            eprintln!(
                "Usage: moonlight-controller-host --secret <min-8-char-secret> [--bind 0.0.0.0:48099] [--dry-run]"
            );
            std::process::exit(2);
        }
        s
    } else {
        use std::io::Write;
        println!("=== Moonlight Rust Controller-Only Host ===");
        print!("Enter pairing secret (min 8 chars, or press Enter to auto-generate): ");
        let _ = std::io::stdout().flush();
        let mut input = String::new();
        if std::io::stdin().read_line(&mut input).is_ok() {
            let trimmed = input.trim();
            if trimmed.is_empty() {
                generate_secret()
            } else if trimmed.len() >= 8 {
                trimmed.to_string()
            } else {
                eprintln!("Secret must be at least 8 characters.");
                pause_if_interactive(true);
                std::process::exit(2);
            }
        } else {
            eprintln!("Refusing to start unauthenticated host service.");
            eprintln!(
                "Usage: moonlight-controller-host --secret <min-8-char-secret> [--bind 0.0.0.0:48099] [--dry-run]"
            );
            std::process::exit(2);
        }
    };

    let socket = match UdpSocket::bind(&bind_addr) {
        Ok(s) => s,
        Err(err) => {
            eprintln!("Failed to bind UDP socket on {bind_addr}: {err}");
            pause_if_interactive(interactive);
            std::process::exit(1);
        }
    };
    socket
        .set_read_timeout(Some(Duration::from_millis(250)))
        .expect("set read timeout");

    let mut injector: Box<dyn HostInputInjector> = {
        #[cfg(target_os = "windows")]
        if !dry_run {
            Box::new(win32_injector::Win32Injector::new())
        } else {
            Box::new(LoggingInjector)
        }
        #[cfg(target_os = "linux")]
        if !dry_run {
            match linux_uinput::LinuxXboxUinputInjector::create() {
                Ok(dev) => {
                    println!(
                        "[uinput] Created virtual Xbox 360 Controller (\"Microsoft X-Box 360 pad\", 045e:028e)"
                    );
                    Box::new(dev)
                }
                Err(err) => {
                    eprintln!("[uinput] Failed to open /dev/uinput: {err}");
                    eprintln!(
                        "[uinput] Hint: run `sudo modprobe uinput` and grant access (e.g. `sudo usermod -aG input $USER` or run with sudo), or pass --dry-run."
                    );
                    std::process::exit(1);
                }
            }
        } else {
            Box::new(LoggingInjector)
        }
        #[cfg(not(any(target_os = "windows", target_os = "linux")))]
        {
            let _ = dry_run;
            Box::new(LoggingInjector)
        }
    };

    if interactive {
        println!("Pairing secret: {secret}");
    }
    println!(
        "Moonlight Rust Controller-Only Host listening on {bind_addr} (ChaCha20-Poly1305 authenticated, no video/audio)"
    );

    let mut sessions: HashMap<SocketAddr, ClientSession> = HashMap::new();
    let mut buf = [0u8; 4096];

    loop {
        match socket.recv_from(&mut buf) {
            Ok((len, peer)) if len >= 20 => {
                let session_id = u64::from_be_bytes(buf[4..12].try_into().unwrap());
                let entry = sessions.entry(peer).or_default();
                let needs_new_chan = entry
                    .channel
                    .as_ref()
                    .map(|c| c.session_id() != session_id)
                    .unwrap_or(true);
                if needs_new_chan {
                    entry.release_all(injector.as_mut());
                    entry.channel = Some(SecureChannel::new(&secret, session_id));
                }

                if let Some(chan) = entry.channel.as_mut() {
                    match chan.open(&buf[..len]) {
                        Ok(env) => {
                            entry.last_seen = Some(Instant::now());
                            apply_payload(entry, env.payload, injector.as_mut());
                        }
                        Err(err) => {
                            eprintln!("[security] rejected packet from {peer}: {err}");
                        }
                    }
                }
            }
            Ok(_) => {}
            Err(e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut => {}
            Err(e) => eprintln!("[udp] recv error: {e}"),
        }

        // Release all held inputs for any timed-out client so keys never stick
        let now = Instant::now();
        sessions.retain(|peer, sess| {
            if let Some(seen) = sess.last_seen
                && now.duration_since(seen) > CLIENT_TIMEOUT
            {
                println!("[session] client {peer} timed out; releasing all held inputs");
                sess.release_all(injector.as_mut());
                return false;
            }
            true
        });
    }
}

fn apply_payload(
    session: &mut ClientSession,
    payload: ControllerOnlyPayload,
    injector: &mut dyn HostInputInjector,
) {
    match payload {
        ControllerOnlyPayload::Heartbeat => {}
        ControllerOnlyPayload::ReleaseAll => session.release_all(injector),
        ControllerOnlyPayload::Key { vk, down, .. } => {
            if down {
                session.held_keys.insert(vk);
            } else {
                session.held_keys.remove(&vk);
            }
            injector.key_event(vk, down);
        }
        ControllerOnlyPayload::MouseButton { button, down } => {
            if down {
                session.held_mouse.insert(button);
            } else {
                session.held_mouse.remove(&button);
            }
            injector.mouse_button(button, down);
        }
        ControllerOnlyPayload::MouseMove { dx, dy } => injector.mouse_move(dx, dy),
        ControllerOnlyPayload::Scroll { dx, dy } => injector.mouse_scroll(dx, dy),
        ControllerOnlyPayload::Gamepad {
            buttons,
            left_trigger,
            right_trigger,
            left_stick_x,
            left_stick_y,
            right_stick_x,
            right_stick_y,
        } => {
            injector.gamepad_state(
                buttons,
                left_trigger,
                right_trigger,
                left_stick_x,
                left_stick_y,
                right_stick_x,
                right_stick_y,
            );
        }
    }
}
