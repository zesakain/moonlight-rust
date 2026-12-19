//! Live TCP RTSP/1.0 handshake client for GameStream / Sunshine sessions
//! (Phase 3–4 replacement for `moonlight-common-c` `RtspConnection.c`).

use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::Duration;

use moonlight_protocol::rtsp::{RtspError, RtspMethod, RtspRequest, RtspResponse};
use serde::{Deserialize, Serialize};
use thiserror::Error;

pub const DEFAULT_RTSP_PORT: u16 = 48010;

#[derive(Debug, Error)]
pub enum RtspClientError {
    #[error("RTSP I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("RTSP protocol error: {0}")]
    Protocol(#[from] RtspError),
    #[error("RTSP server returned status {status_code}: {reason}")]
    ServerStatus { status_code: u16, reason: String },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RtspNegotiatedSession {
    pub host: String,
    pub rtsp_port: u16,
    pub session_id: String,
    pub video_port: u16,
    pub audio_port: u16,
    pub control_port: u16,
}

/// Runs a complete Sunshine / GameStream RTSP handshake:
/// `OPTIONS -> DESCRIBE -> SETUP(audio) -> SETUP(video) -> SETUP(control) -> PLAY`.
pub fn perform_rtsp_handshake(
    host: &str,
    port: u16,
    timeout: Duration,
) -> Result<RtspNegotiatedSession, RtspClientError> {
    let addr = format!("{host}:{port}")
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| {
            std::io::Error::new(std::io::ErrorKind::NotFound, "RTSP host resolution failed")
        })?;

    let mut stream = TcpStream::connect_timeout(&addr, timeout)?;
    stream.set_read_timeout(Some(timeout))?;
    stream.set_write_timeout(Some(timeout))?;

    let base_uri = format!("rtsp://{host}:{port}");
    let mut cseq = 1u32;

    // 1. OPTIONS
    let _ = send_rtsp(
        &mut stream,
        &RtspRequest::new(RtspMethod::Options, &base_uri, cseq).header("X-GS-ClientVersion", "14"),
    )?;
    cseq += 1;

    // 2. DESCRIBE
    let _ = send_rtsp(
        &mut stream,
        &RtspRequest::new(RtspMethod::Describe, &base_uri, cseq)
            .header("Accept", "application/sdp")
            .header("If-Modified-Since", "Thu, 01 Jan 1970 00:00:00 GMT"),
    )?;
    cseq += 1;

    // 3. SETUP audio
    let audio_resp = send_rtsp(
        &mut stream,
        &RtspRequest::new(RtspMethod::Setup, "streamid=audio/0/0", cseq)
            .header("Transport", "unicast;X-GS-ClientPort=50000-50001")
            .header("If-Modified-Since", "Thu, 01 Jan 1970 00:00:00 GMT"),
    )?;
    let session_id = audio_resp.session_id().unwrap_or("DEADBEEF").to_string();
    let audio_port = parse_server_port(audio_resp.headers.get("transport")).unwrap_or(48000);
    cseq += 1;

    // 4. SETUP video
    let video_resp = send_rtsp(
        &mut stream,
        &RtspRequest::new(RtspMethod::Setup, "streamid=video/0/0", cseq)
            .header("Session", &session_id)
            .header("Transport", "unicast;X-GS-ClientPort=50002-50003"),
    )?;
    let video_port = parse_server_port(video_resp.headers.get("transport")).unwrap_or(47998);
    cseq += 1;

    // 5. SETUP control
    let ctrl_resp = send_rtsp(
        &mut stream,
        &RtspRequest::new(RtspMethod::Setup, "streamid=control/13/0", cseq)
            .header("Session", &session_id)
            .header("Transport", "unicast;X-GS-ClientPort=50004-50005"),
    )?;
    let control_port = parse_server_port(ctrl_resp.headers.get("transport")).unwrap_or(47999);
    cseq += 1;

    // 6. PLAY
    let _ = send_rtsp(
        &mut stream,
        &RtspRequest::new(RtspMethod::Play, "/", cseq).header("Session", &session_id),
    )?;

    Ok(RtspNegotiatedSession {
        host: host.to_string(),
        rtsp_port: port,
        session_id,
        video_port,
        audio_port,
        control_port,
    })
}

fn send_rtsp(stream: &mut TcpStream, req: &RtspRequest) -> Result<RtspResponse, RtspClientError> {
    stream.write_all(&req.encode())?;
    stream.flush()?;

    let mut raw = Vec::with_capacity(1024);
    let mut byte = [0u8; 1];
    let mut header_end = None;
    while raw.len() < 16_384 {
        let n = stream.read(&mut byte)?;
        if n == 0 {
            break;
        }
        raw.push(byte[0]);
        if raw.ends_with(b"\r\n\r\n") {
            header_end = Some(raw.len());
            break;
        }
    }
    let head_len = header_end.ok_or(RtspError::Malformed("incomplete RTSP response header"))?;
    let head_str = String::from_utf8_lossy(&raw[..head_len]);
    let content_len = head_str
        .lines()
        .find_map(|line| {
            let (k, v) = line.split_once(':')?;
            if k.trim().eq_ignore_ascii_case("content-length") {
                v.trim().parse::<usize>().ok()
            } else {
                None
            }
        })
        .unwrap_or(0);

    if content_len > 0 {
        let mut body = vec![0u8; content_len];
        stream.read_exact(&mut body)?;
        raw.extend_from_slice(&body);
    }

    let text = String::from_utf8_lossy(&raw);
    let resp = RtspResponse::parse(&text)?;
    if resp.status_code != 200 {
        return Err(RtspClientError::ServerStatus {
            status_code: resp.status_code,
            reason: resp.reason,
        });
    }
    Ok(resp)
}

fn parse_server_port(transport: Option<&String>) -> Option<u16> {
    let header = transport?;
    for part in header.split(';') {
        if let Some(val) = part.trim().strip_prefix("server_port=") {
            let first = val.split('-').next().unwrap_or(val);
            if let Ok(port) = first.parse::<u16>() {
                return Some(port);
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn performs_full_rtsp_handshake_over_loopback() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            let responses = [
                "RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n",
                "RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Length: 5\r\n\r\nv=0\r\n",
                "RTSP/1.0 200 OK\r\nCSeq: 3\r\nSession: SUNSHINE99\r\nTransport: server_port=48000\r\n\r\n",
                "RTSP/1.0 200 OK\r\nCSeq: 4\r\nSession: SUNSHINE99\r\nTransport: server_port=47998\r\n\r\n",
                "RTSP/1.0 200 OK\r\nCSeq: 5\r\nSession: SUNSHINE99\r\nTransport: server_port=47999\r\n\r\n",
                "RTSP/1.0 200 OK\r\nCSeq: 6\r\nSession: SUNSHINE99\r\n\r\n",
            ];
            let mut buf = [0u8; 1024];
            for resp in responses {
                let _ = sock.read(&mut buf).unwrap();
                sock.write_all(resp.as_bytes()).unwrap();
            }
        });

        let session = perform_rtsp_handshake("127.0.0.1", port, Duration::from_secs(2)).unwrap();
        server.join().unwrap();
        assert_eq!(session.session_id, "SUNSHINE99");
        assert_eq!(session.audio_port, 48000);
        assert_eq!(session.video_port, 47998);
        assert_eq!(session.control_port, 47999);
    }
}
