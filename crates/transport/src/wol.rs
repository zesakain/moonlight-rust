//! Wake-on-LAN magic packet builder and UDP broadcast sender (replaces Java `WakeOnLanSender.java`).

use std::net::{SocketAddr, UdpSocket};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum WolError {
    #[error("invalid MAC address '{0}' (expected 6 hex octets)")]
    InvalidMac(String),
    #[error("UDP send error: {0}")]
    Io(#[from] std::io::Error),
}

pub fn parse_mac_address(mac: &str) -> Result<[u8; 6], WolError> {
    let parts: Vec<&str> = mac.split([':', '-']).filter(|s| !s.is_empty()).collect();
    if parts.len() != 6 {
        return Err(WolError::InvalidMac(mac.to_string()));
    }
    let mut out = [0u8; 6];
    for (i, part) in parts.iter().enumerate() {
        out[i] = u8::from_str_radix(part, 16).map_err(|_| WolError::InvalidMac(mac.to_string()))?;
    }
    Ok(out)
}

pub fn build_wol_magic_packet(mac: [u8; 6]) -> [u8; 102] {
    let mut packet = [0xFFu8; 102];
    for i in 0..16 {
        let offset = 6 + i * 6;
        packet[offset..offset + 6].copy_from_slice(&mac);
    }
    packet
}

/// Sends a Wake-on-LAN magic packet to the target broadcast address (ports 9 and 47999).
pub fn send_wol_packet(mac_str: &str, broadcast_ip: &str) -> Result<(), WolError> {
    let mac = parse_mac_address(mac_str)?;
    let packet = build_wol_magic_packet(mac);
    let socket = UdpSocket::bind("0.0.0.0:0")?;
    socket.set_broadcast(true)?;
    for port in [9u16, 47999u16] {
        let addr: SocketAddr = format!("{broadcast_ip}:{port}")
            .parse()
            .map_err(|_| WolError::InvalidMac(broadcast_ip.to_string()))?;
        let _ = socket.send_to(&packet, addr);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_valid_102_byte_magic_packet() {
        let mac = parse_mac_address("AA:BB:CC:DD:EE:FF").unwrap();
        let pkt = build_wol_magic_packet(mac);
        assert_eq!(&pkt[0..6], &[0xFF; 6]);
        assert_eq!(&pkt[6..12], &[0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]);
        assert_eq!(&pkt[96..102], &[0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF]);
    }
}
