//! Persistent Rust host database (`hosts.json`) replacing legacy Java `ComputerDatabaseManager.java`.

use serde::{Deserialize, Serialize};
use std::fs;
use std::path::Path;
use thiserror::Error;

use crate::nvhttp_client::HostProbeResult;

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
    pub http_port: u16,
    pub https_port: u16,
    pub mac_address: Option<String>,
    pub paired: bool,
    pub current_game: u32,
    pub server_cert_pem: Option<String>,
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
            schema_version: 1,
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

    pub fn upsert_from_probe(&mut self, probe: &HostProbeResult) -> &HostRecord {
        let info = &probe.server_info;
        if let Some(idx) = self.hosts.iter().position(|h| h.uuid == info.unique_id) {
            let h = &mut self.hosts[idx];
            h.hostname = info.hostname.clone();
            h.address = probe.host.clone();
            h.http_port = probe.http_port;
            h.https_port = info.https_port;
            if info.mac_address.is_some() {
                h.mac_address = info.mac_address.clone();
            }
            h.paired = info.paired;
            h.current_game = info.current_game;
            return &self.hosts[idx];
        }

        self.hosts.push(HostRecord {
            uuid: info.unique_id.clone(),
            hostname: info.hostname.clone(),
            address: probe.host.clone(),
            http_port: probe.http_port,
            https_port: info.https_port,
            mac_address: info.mac_address.clone(),
            paired: info.paired,
            current_game: info.current_game,
            server_cert_pem: None,
        });
        self.hosts.last().expect("host just pushed")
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

    #[test]
    fn upserts_persists_and_removes_host_records() {
        let dir = std::env::temp_dir().join("moonlight_rust_host_store_test");
        let path = dir.join("hosts.json");
        let _ = fs::remove_file(&path);

        let mut store = HostStore::load_or_default(&path).unwrap();
        assert!(store.hosts.is_empty());

        let probe = HostProbeResult {
            host: "100.113.74.123".to_string(),
            http_port: 47989,
            server_info: ServerInfo {
                hostname: "ELERA".to_string(),
                unique_id: "uuid-elera".to_string(),
                mac_address: Some("AA:BB:CC:DD:EE:FF".to_string()),
                local_ip: Some("192.168.100.5".to_string()),
                https_port: 47984,
                paired: true,
                current_game: 0,
                app_version: "7.1.431.-1".to_string(),
            },
        };

        store.upsert_from_probe(&probe);
        store.save(&path).unwrap();

        let mut reloaded = HostStore::load_or_default(&path).unwrap();
        assert_eq!(reloaded.hosts.len(), 1);
        assert_eq!(reloaded.hosts[0].hostname, "ELERA");
        assert!(reloaded.remove_by_uuid("uuid-elera"));
        assert!(reloaded.hosts.is_empty());

        let _ = fs::remove_file(&path);
    }
}
