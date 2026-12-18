//! UDP client for genuine Controller-Only sessions (no video, no audio).

use std::net::{SocketAddr, UdpSocket};

use moonlight_protocol::ControllerOnlyPayload;

use crate::crypto::{SecureChannel, TransportError};

pub struct ControllerOnlyClient {
    socket: UdpSocket,
    remote: SocketAddr,
    channel: SecureChannel,
}

impl ControllerOnlyClient {
    pub fn connect(
        remote: SocketAddr,
        pairing_secret: &str,
        session_id: u64,
    ) -> Result<Self, TransportError> {
        let socket = UdpSocket::bind("0.0.0.0:0")?;
        socket.set_nonblocking(true)?;
        Ok(Self {
            socket,
            remote,
            channel: SecureChannel::new(pairing_secret, session_id),
        })
    }

    pub fn send(&mut self, payload: ControllerOnlyPayload) -> Result<(), TransportError> {
        let frame = self.channel.seal(payload)?;
        self.socket.send_to(&frame, self.remote)?;
        Ok(())
    }

    pub fn send_heartbeat(&mut self) -> Result<(), TransportError> {
        self.send(ControllerOnlyPayload::Heartbeat)
    }

    pub fn send_release_all(&mut self) -> Result<(), TransportError> {
        self.send(ControllerOnlyPayload::ReleaseAll)
    }
}
