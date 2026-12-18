//! Lightweight Rust HTTP/1.1 client for Sunshine / GameStream `/serverinfo` discovery
//! (incremental replacement for Java `NvHTTP.java`).

use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::Duration;

use moonlight_protocol::nvhttp::{NvHttpError, ServerInfo, parse_server_info};
use thiserror::Error;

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
}
