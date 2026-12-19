//! Pure-Rust mDNS discovery for Sunshine / GameStream hosts (`_nvstream._tcp.local`).
//!
//! Replaces legacy Java `MdnsDiscoveryAgent.java` / `JmDNS` with a lightweight,
//! zero-dependency RFC 6762 / RFC 1035 UDP multicast implementation.

use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::time::{Duration, Instant};
use thiserror::Error;

pub const MDNS_MULTICAST_V4: Ipv4Addr = Ipv4Addr::new(224, 0, 0, 251);
pub const MDNS_PORT: u16 = 5353;
pub const NVSTREAM_SERVICE: &str = "_nvstream._tcp.local";

#[derive(Debug, Error)]
pub enum MdnsError {
    #[error("mDNS I/O error: {0}")]
    Io(#[from] std::io::Error),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscoveredHost {
    pub hostname: String,
    pub address: String,
    pub port: u16,
}

/// Encodes an RFC 1035 / RFC 6762 mDNS PTR query for `_nvstream._tcp.local`.
pub fn build_ptr_query(service_name: &str) -> Vec<u8> {
    let mut pkt = Vec::with_capacity(64);
    // Transaction ID = 0, Flags = 0 (standard query)
    pkt.extend_from_slice(&[0x00, 0x00, 0x00, 0x00]);
    // QDCOUNT = 1, ANCOUNT = 0, NSCOUNT = 0, ARCOUNT = 0
    pkt.extend_from_slice(&[0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]);
    // QNAME
    for label in service_name.trim_end_matches('.').split('.') {
        let bytes = label.as_bytes();
        pkt.push(bytes.len() as u8);
        pkt.extend_from_slice(bytes);
    }
    pkt.push(0x00);
    // QTYPE = PTR (12), QCLASS = IN (1) | unicast-response bit (0x8000)
    pkt.extend_from_slice(&12u16.to_be_bytes());
    pkt.extend_from_slice(&0x8001u16.to_be_bytes());
    pkt
}

/// Parses an mDNS response packet and extracts any GameStream host records (SRV + A).
pub fn parse_mdns_response(packet: &[u8]) -> Vec<DiscoveredHost> {
    if packet.len() < 12 {
        return Vec::new();
    }
    let flags = u16::from_be_bytes([packet[2], packet[3]]);
    // Must be a response (QR bit = 1)
    if (flags & 0x8000) == 0 {
        return Vec::new();
    }
    let qdcount = u16::from_be_bytes([packet[4], packet[5]]) as usize;
    let ancount = u16::from_be_bytes([packet[6], packet[7]]) as usize;
    let nscount = u16::from_be_bytes([packet[8], packet[9]]) as usize;
    let arcount = u16::from_be_bytes([packet[10], packet[11]]) as usize;

    let mut offset = 12usize;
    for _ in 0..qdcount {
        let Some((_, next)) = decode_dns_name(packet, offset, 0) else {
            return Vec::new();
        };
        offset = next.saturating_add(4);
        if offset > packet.len() {
            return Vec::new();
        }
    }

    // Collect SRV (service -> (target_host, port)) and A (host -> ipv4) records.
    let mut srv_records: Vec<(String, String, u16)> = Vec::new();
    let mut a_records: HashMap<String, String> = HashMap::new();

    let total_rr = ancount.saturating_add(nscount).saturating_add(arcount);
    for _ in 0..total_rr {
        let Some((name, next)) = decode_dns_name(packet, offset, 0) else {
            break;
        };
        if next + 10 > packet.len() {
            break;
        }
        let rtype = u16::from_be_bytes([packet[next], packet[next + 1]]);
        let rdlength = u16::from_be_bytes([packet[next + 8], packet[next + 9]]) as usize;
        let rdata_start = next + 10;
        let rdata_end = rdata_start.saturating_add(rdlength);
        if rdata_end > packet.len() {
            break;
        }

        match rtype {
            // A record (IPv4)
            1 if rdlength == 4 => {
                let ip = Ipv4Addr::new(
                    packet[rdata_start],
                    packet[rdata_start + 1],
                    packet[rdata_start + 2],
                    packet[rdata_start + 3],
                );
                a_records.insert(name.to_ascii_lowercase(), ip.to_string());
            }
            // SRV record: priority(2), weight(2), port(2), target(name)
            33 if rdlength >= 7 => {
                let port = u16::from_be_bytes([packet[rdata_start + 4], packet[rdata_start + 5]]);
                if let Some((target, _)) = decode_dns_name(packet, rdata_start + 6, 0) {
                    srv_records.push((name, target, port));
                }
            }
            _ => {}
        }

        offset = rdata_end;
    }

    let mut hosts = Vec::new();
    for (service_instance, target, port) in srv_records {
        let key = target.to_ascii_lowercase();
        if let Some(ip) = a_records.get(&key) {
            let clean_name = service_instance
                .split("._nvstream.")
                .next()
                .unwrap_or(&target)
                .trim_end_matches(".local")
                .to_string();
            hosts.push(DiscoveredHost {
                hostname: clean_name,
                address: ip.clone(),
                port,
            });
        }
    }
    hosts
}

fn decode_dns_name(packet: &[u8], mut offset: usize, depth: u8) -> Option<(String, usize)> {
    if depth > 10 || offset >= packet.len() {
        return None;
    }
    let mut labels = Vec::new();

    let next_offset = loop {
        if offset >= packet.len() {
            return None;
        }
        let len = packet[offset];
        if len == 0 {
            break offset + 1;
        }
        if (len & 0xC0) == 0xC0 {
            if offset + 1 >= packet.len() {
                return None;
            }
            let ptr = (((len & 0x3F) as usize) << 8) | (packet[offset + 1] as usize);
            let (suffix, _) = decode_dns_name(packet, ptr, depth + 1)?;
            if !suffix.is_empty() {
                labels.push(suffix);
            }
            break offset + 2;
        }
        let label_start = offset + 1;
        let label_end = label_start + (len as usize);
        if label_end > packet.len() {
            return None;
        }
        labels.push(String::from_utf8_lossy(&packet[label_start..label_end]).into_owned());
        offset = label_end;
    };

    Some((labels.join("."), next_offset))
}

/// Sends an mDNS query for `_nvstream._tcp.local` and collects unique responding hosts
/// until `timeout` elapses.
pub fn discover_gamestream_hosts(timeout: Duration) -> Result<Vec<DiscoveredHost>, MdnsError> {
    let socket = UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, 0))?;
    socket.set_read_timeout(Some(Duration::from_millis(150)))?;
    let _ = socket.set_multicast_ttl_v4(255);

    let query = build_ptr_query(NVSTREAM_SERVICE);
    let dest = SocketAddrV4::new(MDNS_MULTICAST_V4, MDNS_PORT);
    socket.send_to(&query, dest)?;

    let deadline = Instant::now() + timeout;
    let mut seen: HashMap<String, DiscoveredHost> = HashMap::new();
    let mut buf = [0u8; 4096];

    while Instant::now() < deadline {
        match socket.recv_from(&mut buf) {
            Ok((len, _)) => {
                for host in parse_mdns_response(&buf[..len]) {
                    seen.entry(host.address.clone()).or_insert(host);
                }
            }
            Err(e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut =>
            {
                continue;
            }
            Err(_) => break,
        }
    }

    Ok(seen.into_values().collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode_name(name: &str) -> Vec<u8> {
        let mut out = Vec::new();
        for part in name.split('.') {
            out.push(part.len() as u8);
            out.extend_from_slice(part.as_bytes());
        }
        out.push(0);
        out
    }

    #[test]
    fn encodes_valid_mdns_ptr_query() {
        let q = build_ptr_query(NVSTREAM_SERVICE);
        assert_eq!(&q[0..4], &[0, 0, 0, 0]);
        assert_eq!(u16::from_be_bytes([q[4], q[5]]), 1);
        assert!(q.windows(9).any(|w| w == b"_nvstream"));
        let len = q.len();
        assert_eq!(u16::from_be_bytes([q[len - 4], q[len - 3]]), 12); // PTR
    }

    #[test]
    fn parses_srv_and_a_records_from_mdns_response() {
        let mut pkt = Vec::new();
        // Header: ID=0, Flags=0x8400 (response), QD=0, AN=2, NS=0, AR=0
        pkt.extend_from_slice(&[0x00, 0x00, 0x84, 0x00, 0, 0, 0, 2, 0, 0, 0, 0]);

        // Answer 1: SRV record for ELERA._nvstream._tcp.local -> elera.local:47989
        pkt.extend_from_slice(&encode_name("ELERA._nvstream._tcp.local"));
        pkt.extend_from_slice(&33u16.to_be_bytes()); // SRV
        pkt.extend_from_slice(&1u16.to_be_bytes()); // IN
        pkt.extend_from_slice(&120u32.to_be_bytes()); // TTL
        let target = encode_name("elera.local");
        let srv_rdlen = (6 + target.len()) as u16;
        pkt.extend_from_slice(&srv_rdlen.to_be_bytes());
        pkt.extend_from_slice(&0u16.to_be_bytes()); // priority
        pkt.extend_from_slice(&0u16.to_be_bytes()); // weight
        pkt.extend_from_slice(&47989u16.to_be_bytes()); // port
        pkt.extend_from_slice(&target);

        // Answer 2: A record for elera.local -> 192.168.100.5
        pkt.extend_from_slice(&encode_name("elera.local"));
        pkt.extend_from_slice(&1u16.to_be_bytes()); // A
        pkt.extend_from_slice(&1u16.to_be_bytes()); // IN
        pkt.extend_from_slice(&120u32.to_be_bytes()); // TTL
        pkt.extend_from_slice(&4u16.to_be_bytes()); // RDLENGTH
        pkt.extend_from_slice(&[192, 168, 100, 5]);

        let hosts = parse_mdns_response(&pkt);
        assert_eq!(hosts.len(), 1);
        assert_eq!(hosts[0].hostname, "ELERA");
        assert_eq!(hosts[0].address, "192.168.100.5");
        assert_eq!(hosts[0].port, 47989);
    }
}
