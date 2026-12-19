//! Rust RTP video & audio depacketization foundation (incremental replacement for `moonlight-common-c`).

pub mod session_runner;

pub use session_runner::{StreamRuntimeStats, UdpAudioReceiver, UdpVideoReceiver};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum StreamingError {
    #[error("RTP packet too short ({0} bytes)")]
    PacketTooShort(usize),
    #[error("unsupported RTP version {0}")]
    UnsupportedRtpVersion(u8),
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
        let header_len = 12 + csrc_count * 4;
        if packet.len() < header_len {
            return Err(StreamingError::PacketTooShort(packet.len()));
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
}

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

        // New timestamp resets the accumulation buffer before evaluating packet loss for this frame
        if self.current_timestamp != Some(hdr.timestamp) {
            self.current_buf.clear();
            self.current_timestamp = Some(hdr.timestamp);
            self.frame_corrupted = false;
        }

        if let Some(prev) = self.last_seq {
            let expected = prev.wrapping_add(1);
            if hdr.sequence_number != expected {
                let gap = hdr.sequence_number.wrapping_sub(expected) as u64;
                if gap < 1000 {
                    self.metrics.packets_lost += gap;
                    self.frame_corrupted = true;
                }
            }
        }
        self.last_seq = Some(hdr.sequence_number);

        let payload = &packet[hdr.header_len..];
        self.current_buf.extend_from_slice(payload);

        if hdr.marker {
            let corrupted = self.frame_corrupted;
            let data = std::mem::take(&mut self.current_buf);
            self.current_timestamp = None;
            self.frame_corrupted = false;
            if corrupted || data.is_empty() {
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
            let expected = prev.wrapping_add(1);
            if hdr.sequence_number != expected {
                let gap = hdr.sequence_number.wrapping_sub(expected) as u64;
                if gap < 1000 {
                    self.packets_lost += gap;
                }
            }
        }
        self.last_seq = Some(hdr.sequence_number);
        Ok(&packet[hdr.header_len..])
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
}
