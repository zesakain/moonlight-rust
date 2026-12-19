//! Zero-dependency Linux `/dev/uinput` virtual **Xbox 360 Controller** (`045e:028e`).
//!
//! Creates an `evdev` input device matching the standard Linux `xpad` descriptor:
//! - Name: `Microsoft X-Box 360 pad`
//! - `BUS_USB`, Vendor `0x045E`, Product `0x028E`, Version `0x0110`
//!
//! Works statically under both `musl` and `glibc` with no external crates.

use std::fs::{File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::io::AsRawFd;

use moonlight_core::{GamepadButtons, MouseButton};

use crate::HostInputInjector;

// Linux `input-event-codes.h` constants
const EV_SYN: u16 = 0x00;
const EV_KEY: u16 = 0x01;
const EV_ABS: u16 = 0x03;

const SYN_REPORT: u16 = 0x00;

const BUS_USB: u16 = 0x03;
const XBOX360_VENDOR: u16 = 0x045E;
const XBOX360_PRODUCT: u16 = 0x028E;
const XBOX360_VERSION: u16 = 0x0110;

// Xbox 360 digital buttons (`xpad` layout)
const BTN_SOUTH: u16 = 0x130; // A
const BTN_EAST: u16 = 0x131; // B
const BTN_NORTH: u16 = 0x133; // X
const BTN_WEST: u16 = 0x134; // Y
const BTN_TL: u16 = 0x136; // LB
const BTN_TR: u16 = 0x137; // RB
const BTN_SELECT: u16 = 0x13A; // Back / View
const BTN_START: u16 = 0x13B; // Start / Menu
const BTN_MODE: u16 = 0x13C; // Xbox Guide
const BTN_THUMBL: u16 = 0x13D; // L3
const BTN_THUMBR: u16 = 0x13E; // R3

const ALL_BUTTONS: [u16; 11] = [
    BTN_SOUTH, BTN_EAST, BTN_NORTH, BTN_WEST, BTN_TL, BTN_TR, BTN_SELECT, BTN_START, BTN_MODE,
    BTN_THUMBL, BTN_THUMBR,
];

// Xbox 360 analog axes (`xpad` layout)
const ABS_X: u16 = 0x00;
const ABS_Y: u16 = 0x01;
const ABS_Z: u16 = 0x02; // Left Trigger (0..=255)
const ABS_RX: u16 = 0x03;
const ABS_RY: u16 = 0x04;
const ABS_RZ: u16 = 0x05; // Right Trigger (0..=255)
const ABS_HAT0X: u16 = 0x10; // D-pad X (-1..=1)
const ABS_HAT0Y: u16 = 0x11; // D-pad Y (-1..=1)

const ALL_AXES: [u16; 8] = [
    ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ, ABS_HAT0X, ABS_HAT0Y,
];

// Linux `uinput.h` ioctl numbers (`_IO` / `_IOW` for type 'U' = 0x55)
const UI_DEV_CREATE: u64 = 0x5501;
const UI_DEV_DESTROY: u64 = 0x5502;
const UI_SET_EVBIT: u64 = 0x4004_5564;
const UI_SET_KEYBIT: u64 = 0x4004_5565;
const UI_SET_ABSBIT: u64 = 0x4004_5567;

const ABS_CNT: usize = 64;
const UINPUT_MAX_NAME_SIZE: usize = 80;

#[repr(C)]
#[derive(Clone, Copy)]
struct InputId {
    bustype: u16,
    vendor: u16,
    product: u16,
    version: u16,
}

#[repr(C)]
struct UinputUserDev {
    name: [u8; UINPUT_MAX_NAME_SIZE],
    id: InputId,
    ff_effects_max: u32,
    absmax: [i32; ABS_CNT],
    absmin: [i32; ABS_CNT],
    absfuzz: [i32; ABS_CNT],
    absflat: [i32; ABS_CNT],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct InputEvent {
    tv_sec: isize,
    tv_usec: isize,
    type_: u16,
    code: u16,
    value: i32,
}

unsafe extern "C" {
    fn ioctl(fd: i32, request: u64, ...) -> i32;
}

fn ioctl_int(fd: i32, req: u64, val: u16) -> io::Result<()> {
    // SAFETY: valid open `/dev/uinput` fd with standard Linux integer ioctl.
    let rc = unsafe { ioctl(fd, req, i32::from(val)) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn ioctl_none(fd: i32, req: u64) -> io::Result<()> {
    // SAFETY: valid open `/dev/uinput` fd with parameterless uinput ioctl.
    let rc = unsafe { ioctl(fd, req) };
    if rc < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

pub struct LinuxXboxUinputInjector {
    file: File,
    prev_buttons: u32,
}

impl LinuxXboxUinputInjector {
    pub fn create() -> io::Result<Self> {
        let mut file = OpenOptions::new()
            .read(true)
            .write(true)
            .open("/dev/uinput")?;
        let fd = file.as_raw_fd();

        ioctl_int(fd, UI_SET_EVBIT, EV_KEY)?;
        ioctl_int(fd, UI_SET_EVBIT, EV_ABS)?;

        for &btn in &ALL_BUTTONS {
            ioctl_int(fd, UI_SET_KEYBIT, btn)?;
        }
        for &axis in &ALL_AXES {
            ioctl_int(fd, UI_SET_ABSBIT, axis)?;
        }

        let mut dev = UinputUserDev {
            name: [0u8; UINPUT_MAX_NAME_SIZE],
            id: InputId {
                bustype: BUS_USB,
                vendor: XBOX360_VENDOR,
                product: XBOX360_PRODUCT,
                version: XBOX360_VERSION,
            },
            ff_effects_max: 0,
            absmax: [0; ABS_CNT],
            absmin: [0; ABS_CNT],
            absfuzz: [0; ABS_CNT],
            absflat: [0; ABS_CNT],
        };

        let label = b"Microsoft X-Box 360 pad";
        dev.name[..label.len()].copy_from_slice(label);

        for &stick in &[ABS_X, ABS_Y, ABS_RX, ABS_RY] {
            let idx = stick as usize;
            dev.absmin[idx] = -32_768;
            dev.absmax[idx] = 32_767;
            dev.absfuzz[idx] = 16;
            dev.absflat[idx] = 128;
        }
        for &trig in &[ABS_Z, ABS_RZ] {
            let idx = trig as usize;
            dev.absmin[idx] = 0;
            dev.absmax[idx] = 255;
        }
        for &hat in &[ABS_HAT0X, ABS_HAT0Y] {
            let idx = hat as usize;
            dev.absmin[idx] = -1;
            dev.absmax[idx] = 1;
        }

        // SAFETY: `UinputUserDev` is `#[repr(C)]` plain old data matching kernel ABI.
        let bytes = unsafe {
            std::slice::from_raw_parts(
                (&dev as *const UinputUserDev).cast::<u8>(),
                std::mem::size_of::<UinputUserDev>(),
            )
        };
        file.write_all(bytes)?;
        ioctl_none(fd, UI_DEV_CREATE)?;

        Ok(Self {
            file,
            prev_buttons: 0,
        })
    }

    fn emit_events(&mut self, events: &[InputEvent]) {
        if events.is_empty() {
            return;
        }
        // SAFETY: `InputEvent` is `#[repr(C)]` plain old data matching kernel `struct input_event`.
        let bytes = unsafe {
            std::slice::from_raw_parts(events.as_ptr().cast::<u8>(), std::mem::size_of_val(events))
        };
        if let Err(err) = self.file.write_all(bytes) {
            eprintln!("[uinput] write failed: {err}");
        }
    }

    #[inline]
    fn ev(type_: u16, code: u16, value: i32) -> InputEvent {
        InputEvent {
            tv_sec: 0,
            tv_usec: 0,
            type_,
            code,
            value,
        }
    }
}

impl Drop for LinuxXboxUinputInjector {
    fn drop(&mut self) {
        let _ = ioctl_none(self.file.as_raw_fd(), UI_DEV_DESTROY);
    }
}

impl HostInputInjector for LinuxXboxUinputInjector {
    fn key_event(&mut self, _vk: u16, _down: bool) {
        // Dedicated virtual Xbox 360 device only; avoids breaking SDL/Steam gamepad classification.
    }

    fn mouse_move(&mut self, _dx: i16, _dy: i16) {}

    fn mouse_button(&mut self, _button: MouseButton, _down: bool) {}

    fn mouse_scroll(&mut self, _dx: i16, _dy: i16) {}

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
        let mut out = [Self::ev(0, 0, 0); 24];
        let mut n = 0usize;

        let changed = buttons ^ self.prev_buttons;
        self.prev_buttons = buttons;

        let mappings: [(u32, u16); 11] = [
            (GamepadButtons::A.bits(), BTN_SOUTH),
            (GamepadButtons::B.bits(), BTN_EAST),
            (GamepadButtons::X.bits(), BTN_NORTH),
            (GamepadButtons::Y.bits(), BTN_WEST),
            (GamepadButtons::LEFT_BUMPER.bits(), BTN_TL),
            (GamepadButtons::RIGHT_BUMPER.bits(), BTN_TR),
            (GamepadButtons::BACK.bits(), BTN_SELECT),
            (GamepadButtons::START.bits(), BTN_START),
            (GamepadButtons::SPECIAL.bits(), BTN_MODE),
            (GamepadButtons::LEFT_STICK.bits(), BTN_THUMBL),
            (GamepadButtons::RIGHT_STICK.bits(), BTN_THUMBR),
        ];
        for (bit, code) in mappings {
            if changed & bit != 0 {
                let down = i32::from(buttons & bit != 0);
                out[n] = Self::ev(EV_KEY, code, down);
                n += 1;
            }
        }

        // D-pad mapped to standard Xbox HAT0X / HAT0Y axes.
        let hat_x = i32::from(buttons & GamepadButtons::RIGHT.bits() != 0)
            - i32::from(buttons & GamepadButtons::LEFT.bits() != 0);
        let hat_y = i32::from(buttons & GamepadButtons::DOWN.bits() != 0)
            - i32::from(buttons & GamepadButtons::UP.bits() != 0);

        // GameStream stick Y axis is inverted relative to Linux evdev ABS_Y / ABS_RY.
        out[n] = Self::ev(EV_ABS, ABS_X, i32::from(left_stick_x));
        n += 1;
        out[n] = Self::ev(EV_ABS, ABS_Y, -i32::from(left_stick_y));
        n += 1;
        out[n] = Self::ev(EV_ABS, ABS_Z, i32::from(left_trigger));
        n += 1;
        out[n] = Self::ev(EV_ABS, ABS_RX, i32::from(right_stick_x));
        n += 1;
        out[n] = Self::ev(EV_ABS, ABS_RY, -i32::from(right_stick_y));
        n += 1;
        out[n] = Self::ev(EV_ABS, ABS_RZ, i32::from(right_trigger));
        n += 1;
        out[n] = Self::ev(EV_ABS, ABS_HAT0X, hat_x);
        n += 1;
        out[n] = Self::ev(EV_ABS, ABS_HAT0Y, hat_y);
        n += 1;
        out[n] = Self::ev(EV_SYN, SYN_REPORT, 0);
        n += 1;

        self.emit_events(&out[..n]);
    }
}
