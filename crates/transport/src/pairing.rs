//! GameStream / Sunshine pairing primitives in Rust (Phase 2 replacement for Java `PairingManager.java`).
//!
//! Provides OS-random 4-digit PIN generation, SHA-256 salt+PIN key derivation,
//! and pairing XML response parsing.

use chacha20poly1305::aead::OsRng;
use chacha20poly1305::aead::rand_core::RngCore;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairStepResponse {
    pub paired: bool,
    pub plaincert_hex: Option<String>,
    pub challenge_response_hex: Option<String>,
    pub pairing_secret_hex: Option<String>,
}

/// Generates a cryptographically random 4-digit pairing PIN (`0000`..`9999`).
pub fn generate_pin() -> String {
    let mut bytes = [0u8; 4];
    OsRng.fill_bytes(&mut bytes);
    let val = u32::from_le_bytes(bytes) % 10_000;
    format!("{val:04}")
}

/// Derives the 16-byte AES-128 pairing key from the 16-byte salt and 4-digit PIN
/// using SHA-256 (`SHA256(salt || pin_ascii)[0..16]`), matching Sunshine & Gen5+ GameStream.
pub fn derive_pairing_aes_key(salt: &[u8; 16], pin: &str) -> [u8; 16] {
    let mut hasher = Sha256::new();
    hasher.update(salt);
    hasher.update(pin.as_bytes());
    let digest = hasher.finalize();
    let mut key = [0u8; 16];
    key.copy_from_slice(&digest[..16]);
    key
}

/// Parses a Sunshine `/pair` XML step response.
pub fn parse_pair_response(xml: &str) -> PairStepResponse {
    PairStepResponse {
        paired: extract_tag(xml, "paired").as_deref() == Some("1"),
        plaincert_hex: extract_tag(xml, "plaincert"),
        challenge_response_hex: extract_tag(xml, "challengeresponse"),
        pairing_secret_hex: extract_tag(xml, "pairingsecret"),
    }
}

fn extract_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&close)? + start;
    let value = xml[start..end].trim();
    if value.is_empty() {
        None
    } else {
        Some(value.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn generates_four_digit_numeric_pin() {
        for _ in 0..32 {
            let pin = generate_pin();
            assert_eq!(pin.len(), 4);
            assert!(pin.chars().all(|c| c.is_ascii_digit()));
        }
    }

    #[test]
    fn derives_deterministic_sha256_pairing_key() {
        let salt = [0x11u8; 16];
        let k1 = derive_pairing_aes_key(&salt, "1234");
        let k2 = derive_pairing_aes_key(&salt, "1234");
        let k3 = derive_pairing_aes_key(&salt, "9999");
        assert_eq!(k1, k2);
        assert_ne!(k1, k3);
    }

    #[test]
    fn parses_sunshine_pair_xml() {
        let xml = r#"<root status_code="200"><paired>1</paired><plaincert>ABCD1234</plaincert><challengeresponse>DEAD</challengeresponse><pairingsecret>BEEF</pairingsecret></root>"#;
        let parsed = parse_pair_response(xml);
        assert!(parsed.paired);
        assert_eq!(parsed.plaincert_hex.as_deref(), Some("ABCD1234"));
        assert_eq!(parsed.challenge_response_hex.as_deref(), Some("DEAD"));
        assert_eq!(parsed.pairing_secret_hex.as_deref(), Some("BEEF"));
    }
}
