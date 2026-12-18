//! Binary GameStream / Sunshine input packet wire encoder
//! (matching `moonlight-common-c/src/InputStream.c` packet magic & endianness).

use crate::GameStreamInputPacket;

const MAGIC_KEYBOARD: u32 = 0x0000_0003;
const MAGIC_MOUSE_MOVE_REL: u32 = 0x0000_0007;
const MAGIC_MOUSE_MOVE_ABS: u32 = 0x0000_0005;
const MAGIC_MOUSE_BUTTON: u32 = 0x0000_0008;
const MAGIC_SCROLL_V: u32 = 0x0000_0009;
const MAGIC_SCROLL_H: u32 = 0x5500_0001;
const MAGIC_MULTI_CONTROLLER: u32 = 0x0000_000C;

/// Encodes a [`GameStreamInputPacket`] into Sunshine/GameStream ENet binary payload bytes.
pub fn encode_gamestream_input(pkt: &GameStreamInputPacket) -> Vec<u8> {
    let mut buf = Vec::with_capacity(32);
    match pkt {
        GameStreamInputPacket::Keyboard {
            vk_code,
            action,
            modifiers,
            flags,
        } => {
            buf.extend_from_slice(&14u32.to_be_bytes());
            buf.extend_from_slice(&MAGIC_KEYBOARD.to_le_bytes());
            buf.push(*flags);
            buf.extend_from_slice(&vk_code.to_le_bytes());
            buf.push(*modifiers);
            buf.push(*action);
            buf.extend_from_slice(&[0u8; 5]);
        }
        GameStreamInputPacket::MouseMove { dx, dy } => {
            buf.extend_from_slice(&8u32.to_be_bytes());
            buf.extend_from_slice(&MAGIC_MOUSE_MOVE_REL.to_le_bytes());
            buf.extend_from_slice(&dx.to_be_bytes());
            buf.extend_from_slice(&dy.to_be_bytes());
        }
        GameStreamInputPacket::MousePosition {
            x,
            y,
            ref_width,
            ref_height,
        } => {
            buf.extend_from_slice(&14u32.to_be_bytes());
            buf.extend_from_slice(&MAGIC_MOUSE_MOVE_ABS.to_le_bytes());
            buf.extend_from_slice(&x.to_be_bytes());
            buf.extend_from_slice(&y.to_be_bytes());
            buf.extend_from_slice(&0u16.to_be_bytes());
            buf.extend_from_slice(&ref_width.to_be_bytes());
            buf.extend_from_slice(&ref_height.to_be_bytes());
        }
        GameStreamInputPacket::MouseButton { action, button } => {
            buf.extend_from_slice(&5u32.to_be_bytes());
            buf.extend_from_slice(&MAGIC_MOUSE_BUTTON.to_le_bytes());
            buf.push(*action);
            buf.push(*button);
        }
        GameStreamInputPacket::MouseScrollVertical { amount } => {
            buf.extend_from_slice(&10u32.to_be_bytes());
            buf.extend_from_slice(&MAGIC_SCROLL_V.to_le_bytes());
            buf.extend_from_slice(&amount.to_be_bytes());
            buf.extend_from_slice(&amount.to_be_bytes());
            buf.extend_from_slice(&0u16.to_be_bytes());
        }
        GameStreamInputPacket::MouseScrollHorizontal { amount } => {
            buf.extend_from_slice(&6u32.to_be_bytes());
            buf.extend_from_slice(&MAGIC_SCROLL_H.to_le_bytes());
            buf.extend_from_slice(&amount.to_be_bytes());
        }
        GameStreamInputPacket::MultiController {
            controller_number,
            active_gamepad_mask,
            button_flags,
            left_trigger,
            right_trigger,
            left_stick_x,
            left_stick_y,
            right_stick_x,
            right_stick_y,
        } => {
            buf.extend_from_slice(&30u32.to_be_bytes());
            buf.extend_from_slice(&MAGIC_MULTI_CONTROLLER.to_le_bytes());
            buf.extend_from_slice(&0x001Au16.to_le_bytes()); // headerA
            buf.extend_from_slice(&controller_number.to_le_bytes());
            buf.extend_from_slice(&active_gamepad_mask.to_le_bytes());
            buf.extend_from_slice(&0x0014u16.to_le_bytes()); // midB
            buf.extend_from_slice(&((*button_flags & 0xFFFF) as u16).to_le_bytes());
            buf.push(*left_trigger);
            buf.push(*right_trigger);
            buf.extend_from_slice(&left_stick_x.to_le_bytes());
            buf.extend_from_slice(&left_stick_y.to_le_bytes());
            buf.extend_from_slice(&right_stick_x.to_le_bytes());
            buf.extend_from_slice(&right_stick_y.to_le_bytes());
            buf.extend_from_slice(&0u32.to_le_bytes()); // tailA
            buf.extend_from_slice(&((*button_flags >> 16) as u16).to_le_bytes()); // extended buttons
        }
    }
    buf
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_mouse_move_and_multicontroller_packets() {
        let mv = encode_gamestream_input(&GameStreamInputPacket::MouseMove { dx: 12, dy: -5 });
        assert_eq!(mv.len(), 12);
        assert_eq!(&mv[0..4], &8u32.to_be_bytes());

        let gp = encode_gamestream_input(&GameStreamInputPacket::MultiController {
            controller_number: 0,
            active_gamepad_mask: 1,
            button_flags: 0x1000,
            left_trigger: 255,
            right_trigger: 0,
            left_stick_x: 1000,
            left_stick_y: -1000,
            right_stick_x: 0,
            right_stick_y: 0,
        });
        assert_eq!(gp.len(), 34);
    }
}
