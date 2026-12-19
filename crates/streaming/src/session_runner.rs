//! Live UDP RTP video/audio receiver pipeline in Rust (Phase 3–4 replacement for `RtpVideoQueue` / `RtpAudioQueue`).

use std::net::{Ipv4Addr, SocketAddrV4, UdpSocket};
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::time::Duration;

use crate::{AudioDepacketizer, ReassembledFrame, VideoDepacketizer};

#[derive(Debug, Default)]
pub struct StreamRuntimeStats {
    pub video_packets: AtomicU64,
    pub video_frames: AtomicU64,
    pub video_bytes: AtomicU64,
    pub audio_packets: AtomicU64,
}

pub struct UdpVideoReceiver {
    socket: UdpSocket,
    depacketizer: VideoDepacketizer,
    stop: Arc<AtomicBool>,
    stats: Arc<StreamRuntimeStats>,
}

impl UdpVideoReceiver {
    pub fn bind(
        local_port: u16,
        stop: Arc<AtomicBool>,
        stats: Arc<StreamRuntimeStats>,
    ) -> std::io::Result<Self> {
        let socket = UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, local_port))?;
        socket.set_read_timeout(Some(Duration::from_millis(50)))?;
        Ok(Self {
            socket,
            depacketizer: VideoDepacketizer::new(),
            stop,
            stats,
        })
    }

    pub fn local_port(&self) -> std::io::Result<u16> {
        Ok(self.socket.local_addr()?.port())
    }

    /// Runs the receive loop until `stop` is set, invoking `on_frame` for each reassembled
    /// complete video access unit ready for Android `MediaCodec`.
    pub fn run<F>(&mut self, mut on_frame: F)
    where
        F: FnMut(ReassembledFrame),
    {
        let mut buf = [0u8; 2048];
        while !self.stop.load(Ordering::Relaxed) {
            match self.socket.recv_from(&mut buf) {
                Ok((len, _)) => {
                    self.stats.video_packets.fetch_add(1, Ordering::Relaxed);
                    self.stats
                        .video_bytes
                        .fetch_add(len as u64, Ordering::Relaxed);
                    if let Ok(Some(frame)) = self.depacketizer.push_rtp_packet(&buf[..len]) {
                        self.stats.video_frames.fetch_add(1, Ordering::Relaxed);
                        on_frame(frame);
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
    }
}

pub struct UdpAudioReceiver {
    socket: UdpSocket,
    depacketizer: AudioDepacketizer,
    stop: Arc<AtomicBool>,
    stats: Arc<StreamRuntimeStats>,
}

impl UdpAudioReceiver {
    pub fn bind(
        local_port: u16,
        stop: Arc<AtomicBool>,
        stats: Arc<StreamRuntimeStats>,
    ) -> std::io::Result<Self> {
        let socket = UdpSocket::bind(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, local_port))?;
        socket.set_read_timeout(Some(Duration::from_millis(50)))?;
        Ok(Self {
            socket,
            depacketizer: AudioDepacketizer::default(),
            stop,
            stats,
        })
    }

    pub fn run<F>(&mut self, mut on_payload: F)
    where
        F: FnMut(&[u8]),
    {
        let mut buf = [0u8; 2048];
        while !self.stop.load(Ordering::Relaxed) {
            match self.socket.recv_from(&mut buf) {
                Ok((len, _)) => {
                    self.stats.audio_packets.fetch_add(1, Ordering::Relaxed);
                    if let Ok(payload) = self.depacketizer.push_rtp_packet(&buf[..len]) {
                        on_payload(payload);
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
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::thread;

    #[test]
    fn receives_and_reassembles_udp_rtp_video_frame() {
        let stop = Arc::new(AtomicBool::new(false));
        let stats = Arc::new(StreamRuntimeStats::default());
        let mut rx = UdpVideoReceiver::bind(0, stop.clone(), stats.clone()).unwrap();
        let port = rx.local_port().unwrap();

        let stop_sender = stop.clone();
        let handle = thread::spawn(move || {
            let mut frames = 0u32;
            rx.run(|frame| {
                assert_eq!(frame.data, vec![0x00, 0x00, 0x00, 0x01, 0x65]);
                assert!(frame.is_idr);
                frames += 1;
                stop_sender.store(true, Ordering::Relaxed);
            });
            frames
        });

        let tx = UdpSocket::bind("127.0.0.1:0").unwrap();
        let mut rtp = vec![0x80, 0x80 | 96, 0, 1, 0, 0, 0, 90, 0, 0, 0, 1];
        rtp.extend_from_slice(&[0x00, 0x00, 0x00, 0x01, 0x65]);
        tx.send_to(&rtp, ("127.0.0.1", port)).unwrap();

        let delivered = handle.join().unwrap();
        assert_eq!(delivered, 1);
        assert_eq!(stats.video_frames.load(Ordering::Relaxed), 1);
    }
}
