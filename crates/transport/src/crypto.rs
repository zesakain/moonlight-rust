//! Authenticated ChaCha20-Poly1305 framing with monotonic replay protection.

use chacha20poly1305::aead::{Aead, KeyInit};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use moonlight_protocol::{
    CONTROLLER_ONLY_PROTOCOL_VERSION, ControllerOnlyEnvelope, ControllerOnlyPayload, ProtocolError,
    ReplayGuard,
};
use sha2::{Digest, Sha256};
use thiserror::Error;

/// Frame magic header `"MLRC"` (Moonlight Rust Controller).
pub const FRAME_MAGIC: [u8; 4] = *b"MLRC";

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("invalid frame header or truncated packet")]
    InvalidFrame,
    #[error("authentication/decryption failed (wrong pairing secret or tampered packet)")]
    AuthenticationFailed,
    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),
    #[error("serialization error: {0}")]
    Serialization(#[from] serde_json::Error),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
}

/// Derives a 256-bit ChaCha20-Poly1305 session key from a pairing secret + session ID.
pub fn derive_session_key(pairing_secret: &str, session_id: u64) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(b"moonlight-rust-controller-only-v1:");
    hasher.update(pairing_secret.as_bytes());
    hasher.update(session_id.to_be_bytes());
    hasher.finalize().into()
}

/// Authenticated, encrypted, replay-protected bidirectional channel for Controller-Only frames.
pub struct SecureChannel {
    cipher: ChaCha20Poly1305,
    session_id: u64,
    tx_seq: u64,
    replay_guard: ReplayGuard,
}

impl SecureChannel {
    pub fn new(pairing_secret: &str, session_id: u64) -> Self {
        let key = derive_session_key(pairing_secret, session_id);
        let cipher = ChaCha20Poly1305::new(&key.into());
        Self {
            cipher,
            session_id,
            tx_seq: 0,
            replay_guard: ReplayGuard::default(),
        }
    }

    pub fn session_id(&self) -> u64 {
        self.session_id
    }

    /// Encrypts a [`ControllerOnlyPayload`] into a wire datagram:
    /// `[4B magic "MLRC"][8B session_id BE][8B seq BE][AEAD ciphertext + 16B tag]`
    pub fn seal(&mut self, payload: ControllerOnlyPayload) -> Result<Vec<u8>, TransportError> {
        self.tx_seq = self.tx_seq.wrapping_add(1);
        let seq = self.tx_seq;
        let envelope = ControllerOnlyEnvelope {
            version: CONTROLLER_ONLY_PROTOCOL_VERSION,
            session_id: self.session_id,
            seq,
            payload,
        };
        let plaintext = serde_json::to_vec(&envelope)?;
        let nonce_bytes = build_nonce(self.session_id, seq);
        let ciphertext = self
            .cipher
            .encrypt(Nonce::from_slice(&nonce_bytes), plaintext.as_ref())
            .map_err(|_| TransportError::AuthenticationFailed)?;

        let mut frame = Vec::with_capacity(20 + ciphertext.len());
        frame.extend_from_slice(&FRAME_MAGIC);
        frame.extend_from_slice(&self.session_id.to_be_bytes());
        frame.extend_from_slice(&seq.to_be_bytes());
        frame.extend_from_slice(&ciphertext);
        Ok(frame)
    }

    /// Authenticates, decrypts, and replay-checks a wire datagram.
    pub fn open(&mut self, frame: &[u8]) -> Result<ControllerOnlyEnvelope, TransportError> {
        if frame.len() < 20 + 16 || frame[0..4] != FRAME_MAGIC {
            return Err(TransportError::InvalidFrame);
        }
        let session_id = u64::from_be_bytes(frame[4..12].try_into().unwrap());
        let seq = u64::from_be_bytes(frame[12..20].try_into().unwrap());
        if session_id != self.session_id {
            return Err(TransportError::AuthenticationFailed);
        }
        let nonce_bytes = build_nonce(session_id, seq);
        let plaintext = self
            .cipher
            .decrypt(Nonce::from_slice(&nonce_bytes), &frame[20..])
            .map_err(|_| TransportError::AuthenticationFailed)?;

        let env: ControllerOnlyEnvelope = serde_json::from_slice(&plaintext)?;
        if env.version != CONTROLLER_ONLY_PROTOCOL_VERSION {
            return Err(TransportError::Protocol(ProtocolError::UnsupportedVersion(
                env.version,
            )));
        }
        self.replay_guard.check_and_advance(env.seq)?;
        Ok(env)
    }
}

fn build_nonce(session_id: u64, seq: u64) -> [u8; 12] {
    let mut nonce = [0u8; 12];
    nonce[0..4].copy_from_slice(&((session_id & 0xFFFF_FFFF) as u32).to_be_bytes());
    nonce[4..12].copy_from_slice(&seq.to_be_bytes());
    nonce
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seal_open_and_reject_replay_and_wrong_key() {
        let mut client = SecureChannel::new("pair-secret-1234", 42);
        let mut host = SecureChannel::new("pair-secret-1234", 42);
        let mut attacker = SecureChannel::new("wrong-secret", 42);

        let pkt = client
            .seal(ControllerOnlyPayload::MouseMove { dx: 15, dy: -8 })
            .unwrap();

        // Wrong secret fails authentication
        assert!(matches!(
            attacker.open(&pkt),
            Err(TransportError::AuthenticationFailed)
        ));

        // Legitimate host decrypts cleanly
        let decoded = host.open(&pkt).unwrap();
        assert_eq!(decoded.seq, 1);
        assert_eq!(
            decoded.payload,
            ControllerOnlyPayload::MouseMove { dx: 15, dy: -8 }
        );

        // Replaying the exact same datagram is rejected
        assert!(matches!(
            host.open(&pkt),
            Err(TransportError::Protocol(
                ProtocolError::ReplayDetected { .. }
            ))
        ));
    }
}
