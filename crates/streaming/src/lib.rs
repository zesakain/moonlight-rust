//! Rust RTP video & audio depacketization foundation (incremental replacement for `moonlight-common-c`).

pub mod latency;
pub mod recovery;
pub mod session_runner;

pub use latency::{
    BBR_CONFIRM_WINDOWS, BBR_RECOVERY_HEALTHY_WINDOWS, BBR_RTT_RATIO_CLEAN,
    BBR_RTT_RATIO_CLEAN_RECOVER, BBR_RTT_RATIO_ELEVATED, BTLBW_MIN_ACTIVE_KBPS,
    BTLBW_WINDOW_SAMPLES, BbrEstimator, RTPROP_WINDOW_MS,
};
pub use session_runner::{StreamRuntimeStats, UdpAudioReceiver, UdpVideoReceiver};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum StreamingError {
    #[error("RTP packet too short ({0} bytes)")]
    PacketTooShort(usize),
    #[error("unsupported RTP version {0}")]
    UnsupportedRtpVersion(u8),
    #[error("invalid RTP extension or padding")]
    InvalidRtpPayload,
    #[error("duplicate or stale RTP packet")]
    StalePacket,
}

/// Parsed RFC 3550 RTP fixed header (12 bytes).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct RtpHeader {
    pub version: u8,
    pub marker: bool,
    pub payload_type: u8,
    pub sequence_number: u16,
    pub timestamp: u32,
    pub ssrc: u32,
    pub header_len: usize,
    pub payload_end: usize,
}

impl RtpHeader {
    pub fn parse(packet: &[u8]) -> Result<Self, StreamingError> {
        if packet.len() < 12 {
            return Err(StreamingError::PacketTooShort(packet.len()));
        }
        let v = packet[0] >> 6;
        if v != 2 {
            return Err(StreamingError::UnsupportedRtpVersion(v));
        }
        let csrc_count = (packet[0] & 0x0F) as usize;
        let mut header_len = 12 + csrc_count * 4;
        if packet.len() < header_len {
            return Err(StreamingError::PacketTooShort(packet.len()));
        }
        if packet[0] & 0x10 != 0 {
            // RFC 3550 extension length is in 32-bit words, excluding its header.
            let extension = packet
                .get(header_len..header_len + 4)
                .ok_or(StreamingError::InvalidRtpPayload)?;
            let words = u16::from_be_bytes([extension[2], extension[3]]) as usize;
            header_len += 4 + words * 4;
        }
        let padding = if packet[0] & 0x20 != 0 {
            let count = *packet.last().unwrap_or(&0) as usize;
            if count == 0 {
                return Err(StreamingError::InvalidRtpPayload);
            }
            count
        } else {
            0
        };
        let payload_end = packet.len().saturating_sub(padding);
        if payload_end < header_len {
            return Err(StreamingError::InvalidRtpPayload);
        }
        let marker = (packet[1] & 0x80) != 0;
        let payload_type = packet[1] & 0x7F;
        let sequence_number = u16::from_be_bytes([packet[2], packet[3]]);
        let timestamp = u32::from_be_bytes([packet[4], packet[5], packet[6], packet[7]]);
        let ssrc = u32::from_be_bytes([packet[8], packet[9], packet[10], packet[11]]);

        Ok(Self {
            version: v,
            marker,
            payload_type,
            sequence_number,
            timestamp,
            ssrc,
            header_len,
            payload_end,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ReassembledFrame {
    pub timestamp: u32,
    pub is_idr: bool,
    pub data: Vec<u8>,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct StreamMetrics {
    pub packets_received: u64,
    pub packets_lost: u64,
    pub frames_completed: u64,
    pub stale_packets: u64,
    pub frames_dropped: u64,
}

// Never buffer indefinitely waiting for missing packets or a marker. This is
// the same per-frame size ceiling used by the current native compatibility path.
const MAX_VIDEO_FRAME_BYTES: usize = 32 * 1024 * 1024;

/// Reassembles multi-packet RTP video frames and tracks sequence gaps.
#[derive(Debug, Default)]
pub struct VideoDepacketizer {
    last_seq: Option<u16>,
    current_timestamp: Option<u32>,
    current_buf: Vec<u8>,
    frame_corrupted: bool,
    metrics: StreamMetrics,
}

impl VideoDepacketizer {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn metrics(&self) -> StreamMetrics {
        self.metrics
    }

    /// Feeds a raw RTP video packet. Returns `Ok(Some(ReassembledFrame))` when a complete
    /// frame (marked by RTP marker bit) is ready for MediaCodec submission.
    pub fn push_rtp_packet(
        &mut self,
        packet: &[u8],
    ) -> Result<Option<ReassembledFrame>, StreamingError> {
        let hdr = RtpHeader::parse(packet)?;
        self.metrics.packets_received += 1;

        let gap = if let Some(prev) = self.last_seq {
            let distance = hdr.sequence_number.wrapping_sub(prev);
            // Half-range ordering handles the 65535 -> 0 rollover without
            // accepting late/duplicate packets or rewinding the sequence state.
            if distance == 0 || distance >= 0x8000 {
                self.metrics.stale_packets += 1;
                return Ok(None);
            }
            u64::from(distance - 1)
        } else {
            0
        };
        self.last_seq = Some(hdr.sequence_number);
        self.metrics.packets_lost += gap;

        // New timestamp resets the accumulation buffer before evaluating packet loss for this frame
        if self.current_timestamp != Some(hdr.timestamp) {
            if self.current_timestamp.is_some() {
                self.metrics.frames_dropped += 1;
            }
            self.current_buf.clear();
            self.current_timestamp = Some(hdr.timestamp);
            self.frame_corrupted = false;
        }

        if gap != 0 {
            self.frame_corrupted = true;
        }

        let payload = &packet[hdr.header_len..hdr.payload_end];
        if !self.frame_corrupted {
            if payload.len() > MAX_VIDEO_FRAME_BYTES - self.current_buf.len() {
                self.frame_corrupted = true;
                self.current_buf.clear();
            } else {
                self.current_buf.extend_from_slice(payload);
            }
        }

        if hdr.marker {
            let corrupted = self.frame_corrupted;
            let data = std::mem::take(&mut self.current_buf);
            self.current_timestamp = None;
            self.frame_corrupted = false;
            if corrupted || data.is_empty() {
                self.metrics.frames_dropped += 1;
                return Ok(None);
            }
            let is_idr = detect_annex_b_idr(&data);
            self.metrics.frames_completed += 1;
            return Ok(Some(ReassembledFrame {
                timestamp: hdr.timestamp,
                is_idr,
                data,
            }));
        }

        Ok(None)
    }
}

/// Detects H.264/HEVC Annex-B IDR/SPS start code (`00 00 00 01` followed by IDR/SPS NAL unit).
fn detect_annex_b_idr(data: &[u8]) -> bool {
    if data.len() < 5 {
        return false;
    }
    if data[0..4] == [0, 0, 0, 1] {
        let h264_nal = data[4] & 0x1F;
        let hevc_nal = (data[4] >> 1) & 0x3F;
        return h264_nal == 5
            || h264_nal == 7
            || hevc_nal == 19
            || hevc_nal == 20
            || hevc_nal == 32;
    }
    false
}

/// Extracts Opus audio payloads from RTP audio packets.
#[derive(Debug, Default)]
pub struct AudioDepacketizer {
    last_seq: Option<u16>,
    pub packets_lost: u64,
}

impl AudioDepacketizer {
    pub fn push_rtp_packet<'a>(&mut self, packet: &'a [u8]) -> Result<&'a [u8], StreamingError> {
        let hdr = RtpHeader::parse(packet)?;
        if let Some(prev) = self.last_seq {
            let distance = hdr.sequence_number.wrapping_sub(prev);
            if distance == 0 || distance >= 0x8000 {
                return Err(StreamingError::StalePacket);
            }
            self.packets_lost += u64::from(distance - 1);
        }
        self.last_seq = Some(hdr.sequence_number);
        Ok(&packet[hdr.header_len..hdr.payload_end])
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_rtp(seq: u16, ts: u32, marker: bool, payload: &[u8]) -> Vec<u8> {
        let mut p = Vec::with_capacity(12 + payload.len());
        p.push(0x80); // V=2
        p.push(if marker { 0x80 | 96 } else { 96 });
        p.extend_from_slice(&seq.to_be_bytes());
        p.extend_from_slice(&ts.to_be_bytes());
        p.extend_from_slice(&0x1234_5678u32.to_be_bytes());
        p.extend_from_slice(payload);
        p
    }

    #[test]
    fn reassembles_idr_video_frame_and_tracks_loss() {
        let mut depkt = VideoDepacketizer::new();
        let p1 = make_rtp(1, 90000, false, &[0, 0, 0, 1, 0x65, 0xAA]);
        let p2 = make_rtp(2, 90000, true, &[0xBB, 0xCC]);

        assert!(depkt.push_rtp_packet(&p1).unwrap().is_none());
        let frame = depkt.push_rtp_packet(&p2).unwrap().expect("frame ready");
        assert!(frame.is_idr);
        assert_eq!(frame.data, vec![0, 0, 0, 1, 0x65, 0xAA, 0xBB, 0xCC]);
        assert_eq!(depkt.metrics().frames_completed, 1);
        assert_eq!(depkt.metrics().packets_lost, 0);

        // Simulate missing seq 3 -> seq 4 arrives -> frame dropped as corrupted
        let p4 = make_rtp(4, 93000, true, &[0x11, 0x22]);
        assert!(depkt.push_rtp_packet(&p4).unwrap().is_none());
        assert_eq!(depkt.metrics().packets_lost, 1);
    }

    #[test]
    fn duplicate_late_and_wrapped_packets_do_not_corrupt_frame() {
        let mut rx = VideoDepacketizer::new();
        let first = make_rtp(65535, 10, false, &[0, 0, 0, 1, 0x65]);
        assert!(rx.push_rtp_packet(&first).unwrap().is_none());
        assert!(rx.push_rtp_packet(&first).unwrap().is_none());
        let tail = make_rtp(0, 10, true, &[42]);
        assert_eq!(
            rx.push_rtp_packet(&tail).unwrap().unwrap().data,
            [0, 0, 0, 1, 0x65, 42]
        );
        assert!(rx.push_rtp_packet(&first).unwrap().is_none());
        assert_eq!(rx.metrics().stale_packets, 2);
        assert_eq!(rx.metrics().packets_lost, 0);
    }

    #[test]
    fn congestion_drops_incomplete_frame_and_resumes_at_new_timestamp() {
        let mut rx = VideoDepacketizer::new();
        assert!(
            rx.push_rtp_packet(&make_rtp(1, 10, false, &[1]))
                .unwrap()
                .is_none()
        );
        assert!(
            rx.push_rtp_packet(&make_rtp(3, 10, true, &[3]))
                .unwrap()
                .is_none()
        );
        assert_eq!(rx.metrics().frames_dropped, 1);
        assert_eq!(
            rx.push_rtp_packet(&make_rtp(4, 20, true, &[0, 0, 0, 1, 0x65]))
                .unwrap()
                .unwrap()
                .data,
            [0, 0, 0, 1, 0x65]
        );
    }

    #[test]
    fn rtp_extension_and_padding_are_not_audio_payload() {
        let mut packet = make_rtp(1, 10, true, &[]);
        packet[0] |= 0x30;
        packet.extend_from_slice(&[0xab, 0xcd, 0, 1, 1, 2, 3, 4]);
        packet.extend_from_slice(&[5, 6, 0, 2]);
        let mut audio = AudioDepacketizer::default();
        assert_eq!(audio.push_rtp_packet(&packet).unwrap(), &[5, 6]);
        assert!(matches!(
            audio.push_rtp_packet(&packet),
            Err(StreamingError::StalePacket)
        ));
        *packet.last_mut().unwrap() = 255;
        assert!(RtpHeader::parse(&packet).is_err());
    }

    #[test]
    fn oversized_frames_are_bounded() {
        let mut rx = VideoDepacketizer::new();
        rx.current_timestamp = Some(10);
        rx.current_buf.resize(MAX_VIDEO_FRAME_BYTES, 0);
        assert!(
            rx.push_rtp_packet(&make_rtp(1, 10, true, &[1]))
                .unwrap()
                .is_none()
        );
        assert_eq!(rx.metrics().frames_dropped, 1);
        assert!(rx.current_buf.is_empty());
    }
}
