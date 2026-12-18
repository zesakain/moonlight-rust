//! Lightweight Rust HTTP/1.1 client for Sunshine / GameStream `/serverinfo` discovery
//! (incremental replacement for Java `NvHTTP.java`).

use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::Duration;

use moonlight_protocol::nvhttp::{NvHttpError, ServerInfo, parse_server_info};
use serde::{Deserialize, Serialize};
use thiserror::Error;

pub const DEFAULT_HTTP_PORT: u16 = 47989;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HostProbeResult {
    pub host: String,
    pub http_port: u16,
    pub server_info: ServerInfo,
}

/// Splits an address string (`"192.168.1.10"`, `"192.168.1.10:47989"`, `"[::1]:47989"`, `"http://host:47989"`)
/// into `(host, port)`, defaulting to [`DEFAULT_HTTP_PORT`] (`47989`).
pub fn parse_host_and_port(input: &str) -> (String, u16) {
    let trimmed = input
        .trim()
        .trim_start_matches("http://")
        .trim_start_matches("https://")
        .trim_end_matches('/');

    if let Some(rest) = trimmed.strip_prefix('[')
        && let Some((host, after)) = rest.split_once(']')
    {
        let port = after
            .strip_prefix(':')
            .and_then(|p| p.parse::<u16>().ok())
            .unwrap_or(DEFAULT_HTTP_PORT);
        return (host.to_string(), port);
    }

    if let Some((host, port_str)) = trimmed.rsplit_once(':')
        && !host.contains(':')
        && let Ok(port) = port_str.parse::<u16>()
    {
        return (host.to_string(), port);
    }

    (trimmed.to_string(), DEFAULT_HTTP_PORT)
}

/// Probes a manually entered host address (`IP`, `hostname`, or `IP:port`) over HTTP `/serverinfo`.
pub fn probe_host(address: &str, timeout: Duration) -> Result<HostProbeResult, NvHttpClientError> {
    let (host, http_port) = parse_host_and_port(address);
    let server_info = fetch_server_info_http(&host, http_port, timeout)?;
    Ok(HostProbeResult {
        host,
        http_port,
        server_info,
    })
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PortCheckResult {
    pub port: u16,
    pub label: String,
    pub reachable: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HostConnectivityReport {
    pub host: String,
    pub checks: Vec<PortCheckResult>,
}

/// Tests TCP reachability of Sunshine/GameStream ports (HTTP, HTTPS, RTSP) directly in Rust.
pub fn test_host_connectivity(
    host: &str,
    http_port: u16,
    https_port: u16,
    timeout: Duration,
) -> HostConnectivityReport {
    let targets = [
        (http_port, "HTTP (/serverinfo)"),
        (https_port, "HTTPS (mTLS Control)"),
        (48010u16, "RTSP (Stream Handshake)"),
    ];
    let checks = targets
        .into_iter()
        .map(|(port, label)| {
            let reachable = format!("{host}:{port}")
                .to_socket_addrs()
                .ok()
                .and_then(|mut it| it.next())
                .map(|addr| TcpStream::connect_timeout(&addr, timeout).is_ok())
                .unwrap_or(false);
            PortCheckResult {
                port,
                label: label.to_string(),
                reachable,
            }
        })
        .collect();
    HostConnectivityReport {
        host: host.to_string(),
        checks,
    }
}

#[derive(Debug, Error)]
pub enum NvHttpClientError {
    #[error("network I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid HTTP response")]
    InvalidHttpResponse,
    #[error("XML parse error: {0}")]
    Parse(#[from] NvHttpError),
}

/// Performs an HTTP/1.1 GET `/serverinfo` request against a Sunshine/GameStream host
/// (default HTTP port `47989`) and parses the XML response into [`ServerInfo`].
pub fn fetch_server_info_http(
    host: &str,
    port: u16,
    timeout: Duration,
) -> Result<ServerInfo, NvHttpClientError> {
    let addr = format!("{host}:{port}")
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| {
            std::io::Error::new(std::io::ErrorKind::NotFound, "address resolution failed")
        })?;

    let mut stream = TcpStream::connect_timeout(&addr, timeout)?;
    stream.set_read_timeout(Some(timeout))?;
    stream.set_write_timeout(Some(timeout))?;

    let req = format!(
        "GET /serverinfo HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\nUser-Agent: MoonlightRust/0.1\r\n\r\n"
    );
    stream.write_all(req.as_bytes())?;

    let mut raw = Vec::new();
    stream.read_to_end(&mut raw)?;
    let text = String::from_utf8_lossy(&raw);
    let (_, body) = text
        .split_once("\r\n\r\n")
        .ok_or(NvHttpClientError::InvalidHttpResponse)?;

    Ok(parse_server_info(body)?)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn fetches_and_parses_serverinfo_over_loopback_http() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            let (mut sock, _) = listener.accept().unwrap();
            let mut buf = [0u8; 512];
            let _ = sock.read(&mut buf);
            let body = r#"<root status_code="200"><hostname>RUST-TEST-PC</hostname><uniqueid>uuid-99</uniqueid><HttpsPort>47984</HttpsPort><PairStatus>1</PairStatus></root>"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                body.len(),
                body
            );
            sock.write_all(resp.as_bytes()).unwrap();
        });

        let info = fetch_server_info_http("127.0.0.1", port, Duration::from_secs(2)).unwrap();
        handle.join().unwrap();
        assert_eq!(info.hostname, "RUST-TEST-PC");
        assert_eq!(info.unique_id, "uuid-99");
        assert!(info.paired);
    }

    #[test]
    fn parses_host_and_optional_port() {
        assert_eq!(
            parse_host_and_port("100.113.74.123"),
            ("100.113.74.123".to_string(), DEFAULT_HTTP_PORT)
        );
        assert_eq!(
            parse_host_and_port("http://192.168.1.50:48000/"),
            ("192.168.1.50".to_string(), 48000)
        );
        assert_eq!(
            parse_host_and_port("[fe80::1]:47990"),
            ("fe80::1".to_string(), 47990)
        );
    }
}
