//! GameStream / Sunshine HTTP XML response parsers (Rust replacement for Java `NvHTTP.java`).

use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum NvHttpError {
    #[error("missing required XML tag <{0}>")]
    MissingTag(&'static str),
    #[error("invalid integer in tag <{tag}>: {value}")]
    InvalidInt { tag: &'static str, value: String },
    #[error("host returned non-200 status_code={status_code}: {message}")]
    HostError { status_code: i32, message: String },
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ServerInfo {
    pub hostname: String,
    pub unique_id: String,
    pub mac_address: Option<String>,
    pub local_ip: Option<String>,
    pub https_port: u16,
    pub paired: bool,
    pub current_game: u32,
    pub app_version: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct NvAppInfo {
    pub id: u32,
    pub title: String,
    pub hdr_supported: bool,
}

/// Parses a Sunshine / GameStream `/serverinfo` XML document.
pub fn parse_server_info(xml: &str) -> Result<ServerInfo, NvHttpError> {
    check_root_status(xml)?;
    let hostname = extract_tag(xml, "hostname").ok_or(NvHttpError::MissingTag("hostname"))?;
    let unique_id = extract_tag(xml, "uniqueid").ok_or(NvHttpError::MissingTag("uniqueid"))?;
    let mac_address = extract_tag(xml, "mac");
    let local_ip = extract_tag(xml, "LocalIP");
    let https_port = extract_tag(xml, "HttpsPort")
        .map(|v| {
            v.parse::<u16>().map_err(|_| NvHttpError::InvalidInt {
                tag: "HttpsPort",
                value: v,
            })
        })
        .transpose()?
        .unwrap_or(47984);
    let paired = extract_tag(xml, "PairStatus").as_deref() == Some("1");
    let current_game = extract_tag(xml, "currentgame")
        .and_then(|v| v.parse::<u32>().ok())
        .unwrap_or(0);
    let app_version = extract_tag(xml, "appversion").unwrap_or_default();

    Ok(ServerInfo {
        hostname,
        unique_id,
        mac_address,
        local_ip,
        https_port,
        paired,
        current_game,
        app_version,
    })
}

/// Parses a Sunshine / GameStream `/applist` XML document.
pub fn parse_app_list(xml: &str) -> Result<Vec<NvAppInfo>, NvHttpError> {
    check_root_status(xml)?;
    let mut apps = Vec::new();
    let mut cursor = xml;
    while let Some(start) = cursor.find("<App>") {
        let after = &cursor[start + 5..];
        let Some(end) = after.find("</App>") else {
            break;
        };
        let block = &after[..end];
        if let (Some(id_str), Some(title)) =
            (extract_tag(block, "ID"), extract_tag(block, "AppTitle"))
            && let Ok(id) = id_str.parse::<u32>()
        {
            let hdr_supported = extract_tag(block, "IsHdrSupported").as_deref() == Some("1");
            apps.push(NvAppInfo {
                id,
                title: unescape_xml(&title),
                hdr_supported,
            });
        }
        cursor = &after[end + 6..];
    }
    Ok(apps)
}

fn check_root_status(xml: &str) -> Result<(), NvHttpError> {
    if let Some(pos) = xml.find("status_code=\"") {
        let rest = &xml[pos + 13..];
        if let Some(end) = rest.find('"')
            && let Ok(code) = rest[..end].parse::<i32>()
            && code != 200
        {
            let msg = extract_attr(xml, "status_message").unwrap_or_default();
            return Err(NvHttpError::HostError {
                status_code: code,
                message: msg,
            });
        }
    }
    Ok(())
}

fn extract_attr(xml: &str, attr: &str) -> Option<String> {
    let needle = format!("{attr}=\"");
    let pos = xml.find(&needle)?;
    let rest = &xml[pos + needle.len()..];
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

fn extract_tag(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = xml.find(&open)? + open.len();
    let end = xml[start..].find(&close)? + start;
    Some(xml[start..end].trim().to_string())
}

fn unescape_xml(s: &str) -> String {
    s.replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_sunshine_serverinfo_and_applist() {
        let info_xml = r#"<root status_code="200"><hostname>ELERA</hostname><uniqueid>abc-123</uniqueid><mac>AA:BB:CC:DD:EE:FF</mac><LocalIP>192.168.100.5</LocalIP><HttpsPort>47984</HttpsPort><PairStatus>1</PairStatus><currentgame>881448767</currentgame><appversion>7.1.431.-1</appversion></root>"#;
        let info = parse_server_info(info_xml).unwrap();
        assert_eq!(info.hostname, "ELERA");
        assert_eq!(info.unique_id, "abc-123");
        assert!(info.paired);
        assert_eq!(info.current_game, 881448767);

        let app_xml = r#"<root status_code="200"><App><ID>881448767</ID><AppTitle>Desktop</AppTitle><IsHdrSupported>1</IsHdrSupported></App><App><ID>102</ID><AppTitle>Eden &amp; Games</AppTitle><IsHdrSupported>0</IsHdrSupported></App></root>"#;
        let apps = parse_app_list(app_xml).unwrap();
        assert_eq!(apps.len(), 2);
        assert_eq!(apps[0].title, "Desktop");
        assert!(apps[0].hdr_supported);
        assert_eq!(apps[1].title, "Eden & Games");
    }
}
