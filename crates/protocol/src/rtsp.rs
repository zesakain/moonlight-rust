//! RTSP/1.0 request/response codec for GameStream / Sunshine session handshake.

use std::collections::BTreeMap;

use thiserror::Error;

#[derive(Debug, Error)]
pub enum RtspError {
    #[error("malformed RTSP message: {0}")]
    Malformed(&'static str),
    #[error("invalid RTSP status code")]
    InvalidStatusCode,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RtspMethod {
    Options,
    Describe,
    Setup,
    Announce,
    Play,
    Teardown,
}

impl RtspMethod {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Options => "OPTIONS",
            Self::Describe => "DESCRIBE",
            Self::Setup => "SETUP",
            Self::Announce => "ANNOUNCE",
            Self::Play => "PLAY",
            Self::Teardown => "TEARDOWN",
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RtspRequest {
    pub method: RtspMethod,
    pub uri: String,
    pub cseq: u32,
    pub headers: BTreeMap<String, String>,
    pub body: String,
}

impl RtspRequest {
    pub fn new(method: RtspMethod, uri: impl Into<String>, cseq: u32) -> Self {
        Self {
            method,
            uri: uri.into(),
            cseq,
            headers: BTreeMap::new(),
            body: String::new(),
        }
    }

    pub fn header(mut self, key: impl Into<String>, value: impl Into<String>) -> Self {
        self.headers.insert(key.into(), value.into());
        self
    }

    pub fn body(mut self, body: impl Into<String>) -> Self {
        self.body = body.into();
        self
    }

    pub fn encode(&self) -> Vec<u8> {
        let mut out = format!(
            "{} {} RTSP/1.0\r\nCSeq: {}\r\n",
            self.method.as_str(),
            self.uri,
            self.cseq
        );
        for (k, v) in &self.headers {
            out.push_str(&format!("{k}: {v}\r\n"));
        }
        if !self.body.is_empty() {
            out.push_str(&format!("Content-Length: {}\r\n", self.body.len()));
        }
        out.push_str("\r\n");
        out.push_str(&self.body);
        out.into_bytes()
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RtspResponse {
    pub status_code: u16,
    pub reason: String,
    pub headers: BTreeMap<String, String>,
    pub body: String,
}

impl RtspResponse {
    pub fn parse(raw: &str) -> Result<Self, RtspError> {
        let (head, body) = raw
            .split_once("\r\n\r\n")
            .ok_or(RtspError::Malformed("missing header/body separator"))?;
        let mut lines = head.split("\r\n");
        let status_line = lines
            .next()
            .ok_or(RtspError::Malformed("missing status line"))?;
        let mut parts = status_line.splitn(3, ' ');
        let proto = parts
            .next()
            .ok_or(RtspError::Malformed("missing protocol"))?;
        if !proto.starts_with("RTSP/") {
            return Err(RtspError::Malformed("invalid protocol prefix"));
        }
        let status_code = parts
            .next()
            .ok_or(RtspError::InvalidStatusCode)?
            .parse::<u16>()
            .map_err(|_| RtspError::InvalidStatusCode)?;
        let reason = parts.next().unwrap_or_default().to_string();

        let mut headers = BTreeMap::new();
        for line in lines {
            if let Some((k, v)) = line.split_once(':') {
                headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
            }
        }

        Ok(Self {
            status_code,
            reason,
            headers,
            body: body.to_string(),
        })
    }

    pub fn session_id(&self) -> Option<&str> {
        self.headers
            .get("session")
            .map(|s| s.split(';').next().unwrap_or(s).trim())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_and_parses_rtsp_handshake() {
        let req = RtspRequest::new(RtspMethod::Options, "rtsp://192.168.100.5:48010", 1)
            .header("X-GS-ClientVersion", "14");
        let wire = String::from_utf8(req.encode()).unwrap();
        assert!(wire.starts_with("OPTIONS rtsp://192.168.100.5:48010 RTSP/1.0\r\nCSeq: 1\r\n"));

        let raw_resp = "RTSP/1.0 200 OK\r\nCSeq: 1\r\nSession: DEADBEEF;timeout=60\r\n\r\nv=0\r\n";
        let resp = RtspResponse::parse(raw_resp).unwrap();
        assert_eq!(resp.status_code, 200);
        assert_eq!(resp.session_id(), Some("DEADBEEF"));
        assert_eq!(resp.body, "v=0\r\n");
    }
}
