//! Persistent Rust host database (`hosts.json`) replacing legacy Java `ComputerDatabaseManager.java`.
//!
//! Supports dual endpoints (`local_address` for LAN and `external_address` for Tailscale/WAN)
//! keyed by the host `uuid` so pairing, certificates, and remote access stay intact.

use serde::{Deserialize, Serialize};
use std::fs;
use std::net::{IpAddr, TcpStream, ToSocketAddrs};
use std::path::Path;
use std::time::Duration;
use thiserror::Error;

use crate::nvhttp_client::HostProbeResult;

/// Default strict timeout for fast LAN endpoint probing before falling back to Tailscale/WAN.
pub const DEFAULT_LAN_PROBE_TIMEOUT: Duration = Duration::from_millis(400);

#[derive(Debug, Error)]
pub enum HostStoreError {
    #[error("host store I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("host store JSON error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct HostRecord {
    pub uuid: String,
    pub hostname: String,
    pub address: String,
    #[serde(default)]
    pub local_address: Option<String>,
    #[serde(default)]
    pub external_address: Option<String>,
    pub http_port: u16,
    pub https_port: u16,
    pub mac_address: Option<String>,
    pub paired: bool,
    pub current_game: u32,
    pub server_cert_pem: Option<String>,
}

/// Returns `true` for RFC1918 LAN IPv4 addresses and `.local` mDNS hostnames.
/// Excludes Tailscale CGNAT (`100.64.0.0/10`) and public WAN addresses.
pub fn is_lan_address(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    if h.is_empty() {
        return false;
    }
    if h.ends_with(".local") {
        return true;
    }
    match h.parse::<IpAddr>() {
        Ok(IpAddr::V4(v4)) => v4.is_private() || v4.is_link_local(),
        Ok(IpAddr::V6(v6)) => v6.is_unique_local() || v6.is_unicast_link_local(),
        Err(_) => false,
    }
}

/// Returns `true` for Tailscale CGNAT (`100.64.0.0/10`) addresses.
pub fn is_tailscale_address(host: &str) -> bool {
    match host.trim().parse::<IpAddr>() {
        Ok(IpAddr::V4(v4)) => {
            let [a, b, ..] = v4.octets();
            a == 100 && (64..=127).contains(&b)
        }
        _ => false,
    }
}

/// Selects the best reachable endpoint:
/// 1. If `local_address` is configured and reachable via `is_reachable`, ALWAYS choose it (LAN fast path).
/// 2. Otherwise fall back cleanly to `external_address` (Tailscale/WAN) without error.
/// 3. If neither optional slot is present, fall back to `fallback_address`.
pub fn select_endpoint_with_probe<F>(
    local_address: Option<&str>,
    external_address: Option<&str>,
    fallback_address: &str,
    http_port: u16,
    mut is_reachable: F,
) -> String
where
    F: FnMut(&str, u16) -> bool,
{
    let local = local_address.map(str::trim).filter(|s| !s.is_empty());
    let external = external_address.map(str::trim).filter(|s| !s.is_empty());
    let fallback = fallback_address.trim();

    if let Some(lan) = local
        && is_reachable(lan, http_port)
    {
        return lan.to_string();
    }
    if let Some(ext) = external {
        return ext.to_string();
    }
    if let Some(lan) = local {
        return lan.to_string();
    }
    fallback.to_string()
}

/// Performs a fast TCP probe (default 400ms) on `local_address:http_port` and falls back to
/// `external_address` (Tailscale/WAN) when LAN is unreachable or times out.
pub fn resolve_best_endpoint(
    local_address: Option<&str>,
    external_address: Option<&str>,
    fallback_address: &str,
    http_port: u16,
    timeout: Duration,
) -> String {
    select_endpoint_with_probe(
        local_address,
        external_address,
        fallback_address,
        http_port,
        |host, port| tcp_reachable(host, port, timeout),
    )
}

fn tcp_reachable(host: &str, port: u16, timeout: Duration) -> bool {
    format!("{host}:{port}")
        .to_socket_addrs()
        .ok()
        .and_then(|mut it| it.next())
        .map(|addr| TcpStream::connect_timeout(&addr, timeout).is_ok())
        .unwrap_or(false)
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct HostStore {
    pub schema_version: u32,
    pub client_unique_id: String,
    pub hosts: Vec<HostRecord>,
}

impl HostStore {
    pub fn new(client_unique_id: impl Into<String>) -> Self {
        Self {
            schema_version: 2,
            client_unique_id: client_unique_id.into(),
            hosts: Vec::new(),
        }
    }

    pub fn load_or_default(path: &Path) -> Result<Self, HostStoreError> {
        if !path.exists() {
            return Ok(Self::new("0123456789ABCDEF"));
        }
        let raw = fs::read_to_string(path)?;
        if raw.trim().is_empty() {
            return Ok(Self::new("0123456789ABCDEF"));
        }
        Ok(serde_json::from_str(&raw)?)
    }

    pub fn save(&self, path: &Path) -> Result<(), HostStoreError> {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let json = serde_json::to_string_pretty(self)?;
        fs::write(path, json)?;
        Ok(())
    }

    /// Upserts a probed host by `uuid` while preserving both LAN and Tailscale/WAN endpoints.
    /// - Probing/discovering on LAN updates `local_address` without overwriting `external_address`.
    /// - Probing on Tailscale/WAN updates `external_address` without overwriting `local_address`.
    pub fn upsert_from_probe(&mut self, probe: &HostProbeResult) -> &HostRecord {
        let info = &probe.server_info;
        let probed_is_lan = is_lan_address(&probe.host);
        let reported_lan = info
            .local_ip
            .as_deref()
            .map(str::trim)
            .filter(|ip| !ip.is_empty() && is_lan_address(ip));

        if let Some(idx) = self.hosts.iter().position(|h| h.uuid == info.unique_id) {
            let h = &mut self.hosts[idx];
            h.hostname = info.hostname.clone();
            // Backfill existing slot from legacy single-address records before updating.
            if h.local_address.is_none() && h.external_address.is_none() && !h.address.is_empty() {
                if is_lan_address(&h.address) {
                    h.local_address = Some(h.address.clone());
                } else {
                    h.external_address = Some(h.address.clone());
                }
            }
            if probed_is_lan {
                h.local_address = Some(probe.host.clone());
            } else {
                h.external_address = Some(probe.host.clone());
                if h.local_address.is_none()
                    && let Some(lan_ip) = reported_lan
                {
                    h.local_address = Some(lan_ip.to_string());
                }
            }
            h.address = probe.host.clone();
            h.http_port = probe.http_port;
            h.https_port = info.https_port;
            if info.mac_address.is_some() {
                h.mac_address = info.mac_address.clone();
            }
            h.paired = h.paired || info.paired;
            h.current_game = info.current_game;
            return &self.hosts[idx];
        }

        let (local_address, external_address) = if probed_is_lan {
            (Some(probe.host.clone()), None)
        } else {
            (
                reported_lan.map(ToString::to_string),
                Some(probe.host.clone()),
            )
        };

        self.hosts.push(HostRecord {
            uuid: info.unique_id.clone(),
            hostname: info.hostname.clone(),
            address: probe.host.clone(),
            local_address,
            external_address,
            http_port: probe.http_port,
            https_port: info.https_port,
            mac_address: info.mac_address.clone(),
            paired: info.paired,
            current_game: info.current_game,
            server_cert_pem: None,
        });
        self.hosts.last().expect("host just pushed")
    }

    /// Updates the LAN (`local_address`) and Tailscale/WAN (`external_address`) endpoints
    /// for an existing host without duplicating it or clearing pairing/certificate data.
    pub fn update_endpoints(
        &mut self,
        uuid: &str,
        local_address: Option<String>,
        external_address: Option<String>,
    ) -> bool {
        let Some(h) = self.hosts.iter_mut().find(|h| h.uuid == uuid) else {
            return false;
        };
        h.local_address = local_address
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        h.external_address = external_address
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        if let Some(preferred) = h.local_address.as_ref().or(h.external_address.as_ref()) {
            h.address = preferred.clone();
        }
        true
    }

    pub fn remove_by_uuid(&mut self, uuid: &str) -> bool {
        let before = self.hosts.len();
        self.hosts.retain(|h| h.uuid != uuid);
        self.hosts.len() != before
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use moonlight_protocol::nvhttp::ServerInfo;

    fn sample_probe(host: &str, local_ip: Option<&str>) -> HostProbeResult {
        HostProbeResult {
            host: host.to_string(),
            http_port: 47989,
            server_info: ServerInfo {
                hostname: "ELERA".to_string(),
                unique_id: "uuid-elera".to_string(),
                mac_address: Some("AA:BB:CC:DD:EE:FF".to_string()),
                local_ip: local_ip.map(ToString::to_string),
                https_port: 47984,
                paired: true,
                current_game: 0,
                app_version: "7.1.431.-1".to_string(),
            },
        }
    }

    #[test]
    fn upserts_persists_and_removes_host_records() {
        let dir = std::env::temp_dir().join("moonlight_rust_host_store_test");
        let path = dir.join("hosts.json");
        let _ = fs::remove_file(&path);

        let mut store = HostStore::load_or_default(&path).unwrap();
        assert!(store.hosts.is_empty());

        store.upsert_from_probe(&sample_probe("100.113.74.123", Some("192.168.100.27")));
        store.save(&path).unwrap();

        let mut reloaded = HostStore::load_or_default(&path).unwrap();
        assert_eq!(reloaded.hosts.len(), 1);
        assert_eq!(reloaded.hosts[0].hostname, "ELERA");
        assert_eq!(
            reloaded.hosts[0].local_address.as_deref(),
            Some("192.168.100.27")
        );
        assert_eq!(
            reloaded.hosts[0].external_address.as_deref(),
            Some("100.113.74.123")
        );
        assert!(reloaded.remove_by_uuid("uuid-elera"));
        assert!(reloaded.hosts.is_empty());

        let _ = fs::remove_file(&path);
    }

    #[test]
    fn lan_reachable_selects_local_address() {
        let chosen = select_endpoint_with_probe(
            Some("192.168.100.27"),
            Some("100.113.74.123"),
            "100.113.74.123",
            47989,
            |host, _| host == "192.168.100.27",
        );
        assert_eq!(chosen, "192.168.100.27");
    }

    #[test]
    fn lan_unreachable_falls_back_to_external_tailscale_address() {
        let chosen = select_endpoint_with_probe(
            Some("192.168.100.27"),
            Some("100.113.74.123"),
            "192.168.100.27",
            47989,
            |_, _| false,
        );
        assert_eq!(chosen, "100.113.74.123");
    }

    #[test]
    fn network_switch_reconnect_and_mdns_preserve_pairing_and_both_endpoints() {
        let mut store = HostStore::new("0123456789ABCDEF");
        // 1. Initially added via Tailscale.
        store.upsert_from_probe(&sample_probe("100.113.74.123", None));
        store.hosts[0].server_cert_pem = Some("CERT-PEM".to_string());
        assert_eq!(
            store.hosts[0].external_address.as_deref(),
            Some("100.113.74.123")
        );
        assert_eq!(store.hosts[0].local_address, None);

        // 2. Discovered via mDNS on LAN -> populates local_address WITHOUT overwriting Tailscale or cert.
        store.upsert_from_probe(&sample_probe("192.168.100.27", Some("192.168.100.27")));
        let h = &store.hosts[0];
        assert_eq!(store.hosts.len(), 1);
        assert_eq!(h.local_address.as_deref(), Some("192.168.100.27"));
        assert_eq!(h.external_address.as_deref(), Some("100.113.74.123"));
        assert!(h.paired);
        assert_eq!(h.server_cert_pem.as_deref(), Some("CERT-PEM"));

        // 3. Reconnect simulation: home Wi-Fi -> cellular/Tailscale.
        let at_home = select_endpoint_with_probe(
            h.local_address.as_deref(),
            h.external_address.as_deref(),
            &h.address,
            h.http_port,
            |ip, _| ip == "192.168.100.27",
        );
        assert_eq!(at_home, "192.168.100.27");

        let away = select_endpoint_with_probe(
            h.local_address.as_deref(),
            h.external_address.as_deref(),
            &h.address,
            h.http_port,
            |ip, _| ip == "100.113.74.123",
        );
        assert_eq!(away, "100.113.74.123");

        // 4. Manual endpoint edit keeps pairing and cert intact.
        assert!(store.update_endpoints(
            "uuid-elera",
            Some("192.168.100.55".to_string()),
            Some("100.113.74.200".to_string()),
        ));
        let edited = &store.hosts[0];
        assert_eq!(edited.local_address.as_deref(), Some("192.168.100.55"));
        assert_eq!(edited.external_address.as_deref(), Some("100.113.74.200"));
        assert!(edited.paired);
        assert_eq!(edited.server_cert_pem.as_deref(), Some("CERT-PEM"));
    }

    #[test]
    fn classifies_lan_and_tailscale_ips_accurately() {
        assert!(is_lan_address("192.168.100.27"));
        assert!(is_lan_address("10.0.0.5"));
        assert!(is_lan_address("172.16.0.1"));
        assert!(is_lan_address("elera.local"));
        assert!(!is_lan_address("100.113.74.123"));
        assert!(is_tailscale_address("100.113.74.123"));
        assert!(is_tailscale_address("100.64.0.1"));
        assert!(!is_tailscale_address("192.168.100.27"));
    }

    #[test]
    fn loads_legacy_hosts_json_without_dual_endpoint_fields() {
        let dir = std::env::temp_dir().join("moonlight_rust_host_store_legacy");
        let path = dir.join("hosts_legacy.json");
        fs::create_dir_all(&dir).unwrap();
        let legacy_json = r#"{
            "schema_version": 1,
            "client_unique_id": "0123456789ABCDEF",
            "hosts": [{
                "uuid": "uuid-old",
                "hostname": "OLDPC",
                "address": "100.113.74.123",
                "http_port": 47989,
                "https_port": 47984,
                "mac_address": null,
                "paired": true,
                "current_game": 0,
                "server_cert_pem": null
            }]
        }"#;
        fs::write(&path, legacy_json).unwrap();
        let loaded = HostStore::load_or_default(&path).unwrap();
        assert_eq!(loaded.hosts.len(), 1);
        assert_eq!(loaded.hosts[0].local_address, None);
        assert_eq!(loaded.hosts[0].external_address, None);
        assert_eq!(loaded.hosts[0].address, "100.113.74.123");
        let _ = fs::remove_file(&path);
    }
}
