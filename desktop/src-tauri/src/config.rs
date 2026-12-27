use crate::protocol::DEFAULT_PORT;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;
use std::fs;
use std::io::Write;
use std::path::{Path, PathBuf};

const CONFIG_FILE_NAME: &str = "config.json";

#[derive(Debug, thiserror::Error)]
pub enum ConfigError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("JSON serialization error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TrustedPeer {
    pub device_id: String,
    pub alias: String,
    pub platform: String,
    pub cert_fingerprint: String,
    #[serde(default = "default_true")]
    pub clipboard_sync: bool,
    #[serde(default)]
    pub last_ip: Option<String>,
    #[serde(default)]
    pub last_port: Option<u16>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AppConfig {
    #[serde(default = "default_device_id")]
    pub device_id: String,
    #[serde(default = "default_alias")]
    pub alias: String,
    #[serde(default = "default_port")]
    pub port: u16,
    #[serde(default = "default_save_dir")]
    pub save_dir: PathBuf,
    #[serde(default = "default_true")]
    pub auto_accept: bool,
    #[serde(default = "default_true")]
    pub notify_on_receive: bool,
    #[serde(default = "default_true")]
    pub clipboard_sync_enabled: bool,
    #[serde(default)]
    pub default_target_device_id: Option<String>,
    #[serde(default)]
    pub trusted_peers: Vec<TrustedPeer>,
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            device_id: default_device_id(),
            alias: default_alias(),
            port: default_port(),
            save_dir: default_save_dir(),
            auto_accept: true,
            notify_on_receive: true,
            clipboard_sync_enabled: true,
            default_target_device_id: None,
            trusted_peers: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum TargetResolution {
    Target(String),
    Ambiguous(Vec<String>),
    NoOnlinePeer,
}

#[derive(Debug, Clone)]
pub struct ConfigManager {
    config_dir: PathBuf,
    config: AppConfig,
}

impl ConfigManager {
    pub fn load_or_init(base_dir: PathBuf) -> Result<Self, ConfigError> {
        fs::create_dir_all(&base_dir)?;
        let config_path = base_dir.join(CONFIG_FILE_NAME);

        let (mut config, needs_save) = if config_path.exists() {
            let raw = fs::read_to_string(&config_path)?;
            let trimmed = raw.trim();
            if trimmed.is_empty() {
                (AppConfig::default(), true)
            } else {
                let parsed: AppConfig = serde_json::from_str(trimmed)?;
                // Persist if the existing file was a minimal portable stub (e.g. "{}")
                // so newly generated device_id / default fields stay stable across restarts.
                let was_minimal = serde_json::from_str::<serde_json::Value>(trimmed)
                    .ok()
                    .and_then(|v| v.as_object().map(|o| !o.contains_key("device_id")))
                    .unwrap_or(false);
                (parsed, was_minimal)
            }
        } else {
            (AppConfig::default(), true)
        };

        let mut normalized = needs_save;
        if config.device_id.trim().is_empty() {
            config.device_id = default_device_id();
            normalized = true;
        }
        if config.alias.trim().is_empty() {
            config.alias = default_alias();
            normalized = true;
        }
        if config.port == 0 {
            config.port = DEFAULT_PORT;
            normalized = true;
        }
        if config.save_dir.as_os_str().is_empty() {
            config.save_dir = fallback_save_dir(&base_dir);
            normalized = true;
        }
        for peer in &mut config.trusted_peers {
            let lower = peer.cert_fingerprint.to_ascii_lowercase();
            if peer.cert_fingerprint != lower {
                peer.cert_fingerprint = lower;
                normalized = true;
            }
        }

        let manager = Self {
            config_dir: base_dir,
            config,
        };
        if normalized {
            manager.save()?;
        }
        Ok(manager)
    }

    pub fn config(&self) -> &AppConfig {
        &self.config
    }

    pub fn config_mut(&mut self) -> &mut AppConfig {
        &mut self.config
    }

    pub fn config_dir(&self) -> &Path {
        &self.config_dir
    }

    pub fn save(&self) -> Result<(), ConfigError> {
        fs::create_dir_all(&self.config_dir)?;
        let config_path = self.config_dir.join(CONFIG_FILE_NAME);
        let bytes = serde_json::to_vec_pretty(&self.config)?;
        write_file_atomic(&config_path, &bytes)?;
        Ok(())
    }

    pub fn is_trusted_fingerprint(&self, fp: &str) -> bool {
        self.find_trusted_by_fingerprint(fp).is_some()
    }

    pub fn find_trusted_by_fingerprint(&self, fp: &str) -> Option<&TrustedPeer> {
        self.config
            .trusted_peers
            .iter()
            .find(|peer| peer.cert_fingerprint.eq_ignore_ascii_case(fp))
    }

    pub fn upsert_trusted_peer(&mut self, mut peer: TrustedPeer) {
        peer.cert_fingerprint = peer.cert_fingerprint.to_ascii_lowercase();
        if let Some(existing) = self
            .config
            .trusted_peers
            .iter_mut()
            .find(|p| p.device_id == peer.device_id)
        {
            *existing = peer;
        } else {
            self.config.trusted_peers.push(peer);
        }

        if self.config.trusted_peers.len() == 1 && self.config.default_target_device_id.is_none() {
            self.config.default_target_device_id =
                Some(self.config.trusted_peers[0].device_id.clone());
        }
    }

    pub fn resolve_default_target(&self, online_device_ids: &[String]) -> TargetResolution {
        let mut seen = HashSet::new();
        let online_trusted: Vec<String> = online_device_ids
            .iter()
            .filter(|id| {
                self.config
                    .trusted_peers
                    .iter()
                    .any(|peer| peer.device_id == **id)
            })
            .filter(|id| seen.insert((*id).clone()))
            .cloned()
            .collect();

        if online_trusted.is_empty() {
            return TargetResolution::NoOnlinePeer;
        }

        if let Some(ref default_id) = self.config.default_target_device_id {
            if online_trusted.iter().any(|id| id == default_id) {
                return TargetResolution::Target(default_id.clone());
            }
        }

        if online_trusted.len() == 1 {
            return TargetResolution::Target(online_trusted[0].clone());
        }

        TargetResolution::Ambiguous(online_trusted)
    }
}

fn default_device_id() -> String {
    uuid::Uuid::new_v4().to_string()
}

fn default_alias() -> String {
    std::env::var("COMPUTERNAME")
        .or_else(|_| std::env::var("HOSTNAME"))
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "LocalTransfer-PC".to_string())
}

fn default_port() -> u16 {
    DEFAULT_PORT
}

fn default_true() -> bool {
    true
}

fn default_save_dir() -> PathBuf {
    if let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME")) {
        if !home.trim().is_empty() {
            return PathBuf::from(home).join("Downloads").join("LocalTransfer");
        }
    }
    PathBuf::from("LocalTransferDownloads")
}

fn fallback_save_dir(base_dir: &Path) -> PathBuf {
    let dir = default_save_dir();
    if dir.as_os_str().is_empty() {
        base_dir.join("downloads")
    } else {
        dir
    }
}

fn write_file_atomic(dest: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let parent = dest.parent().ok_or_else(|| {
        std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "destination has no parent directory",
        )
    })?;
    fs::create_dir_all(parent)?;

    let file_name = dest
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("config.json");
    let tmp_path = parent.join(format!(".{file_name}.{}.tmp", uuid::Uuid::new_v4()));

    {
        let mut f = fs::File::create(&tmp_path)?;
        f.write_all(bytes)?;
        f.sync_all()?;
    }

    if let Err(first_err) = fs::rename(&tmp_path, dest) {
        if dest.exists() {
            let _ = fs::remove_file(dest);
            if let Err(second_err) = fs::rename(&tmp_path, dest) {
                let _ = fs::remove_file(&tmp_path);
                return Err(second_err);
            }
        } else {
            let _ = fs::remove_file(&tmp_path);
            return Err(first_err);
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn sample_peer(id: &str, fp: &str) -> TrustedPeer {
        TrustedPeer {
            device_id: id.to_string(),
            alias: format!("Peer-{id}"),
            platform: "android".to_string(),
            cert_fingerprint: fp.to_string(),
            clipboard_sync: true,
            last_ip: Some("192.168.1.42".to_string()),
            last_port: Some(DEFAULT_PORT),
        }
    }

    #[test]
    fn test_config_roundtrip_and_defaults() {
        let dir = tempdir().expect("tempdir");

        // Portable mode stub: empty JSON object `{}`
        fs::write(dir.path().join(CONFIG_FILE_NAME), "{}").expect("write portable stub");

        let mut mgr = ConfigManager::load_or_init(dir.path().to_path_buf()).expect("load portable");
        assert_eq!(mgr.config().port, DEFAULT_PORT);
        assert!(mgr.config().auto_accept);
        assert!(mgr.config().clipboard_sync_enabled);
        assert!(!mgr.config().device_id.is_empty());
        assert_eq!(mgr.config_dir(), dir.path());

        let initial_id = mgr.config().device_id.clone();

        mgr.upsert_trusted_peer(sample_peer(
            "dev-and-1",
            "AABBCCDDEEFF00112233445566778899AABBCCDDEEFF00112233445566778899",
        ));
        assert!(mgr.is_trusted_fingerprint(
            "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899"
        ));
        assert_eq!(
            mgr.find_trusted_by_fingerprint(
                "AABBCCDDEEFF00112233445566778899AABBCCDDEEFF00112233445566778899"
            )
            .map(|p| p.device_id.as_str()),
            Some("dev-and-1")
        );
        // Single paired peer automatically becomes default target
        assert_eq!(
            mgr.config().default_target_device_id.as_deref(),
            Some("dev-and-1")
        );

        mgr.config_mut().alias = "Chen30-Custom".to_string();
        mgr.save().expect("save");

        let reloaded =
            ConfigManager::load_or_init(dir.path().to_path_buf()).expect("reload config");
        assert_eq!(reloaded.config().device_id, initial_id);
        assert_eq!(reloaded.config().alias, "Chen30-Custom");
        assert_eq!(reloaded.config().trusted_peers.len(), 1);
        assert_eq!(
            reloaded.config().trusted_peers[0].cert_fingerprint,
            "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899"
        );
    }

    #[test]
    fn test_target_routing_single_default_and_ambiguous() {
        let dir = tempdir().expect("tempdir");
        let mut mgr = ConfigManager::load_or_init(dir.path().to_path_buf()).expect("init");

        let p1 = sample_peer("peer-1", &"1".repeat(64));
        let p2 = sample_peer("peer-2", &"2".repeat(64));
        let p3 = sample_peer("peer-3", &"3".repeat(64));
        mgr.upsert_trusted_peer(p1);
        mgr.upsert_trusted_peer(p2);
        mgr.upsert_trusted_peer(p3);

        // No online peers
        assert_eq!(
            mgr.resolve_default_target(&[]),
            TargetResolution::NoOnlinePeer
        );

        // Untrusted online peer is ignored
        assert_eq!(
            mgr.resolve_default_target(&["untrusted-x".to_string()]),
            TargetResolution::NoOnlinePeer
        );

        // Default is peer-1 (auto-set when first peer was added); when peer-1 and peer-2 are online -> peer-1
        assert_eq!(
            mgr.resolve_default_target(&["peer-2".to_string(), "peer-1".to_string()]),
            TargetResolution::Target("peer-1".to_string())
        );

        // Only one trusted peer online (peer-2) even though default is offline peer-1 -> peer-2
        assert_eq!(
            mgr.resolve_default_target(&["peer-2".to_string(), "untrusted-x".to_string()]),
            TargetResolution::Target("peer-2".to_string())
        );

        // Multiple trusted peers online (peer-2, peer-3) and default (peer-1) is offline -> Ambiguous
        assert_eq!(
            mgr.resolve_default_target(&["peer-2".to_string(), "peer-3".to_string()]),
            TargetResolution::Ambiguous(vec!["peer-2".to_string(), "peer-3".to_string()])
        );

        // Explicitly setting default to peer-3 resolves ambiguity
        mgr.config_mut().default_target_device_id = Some("peer-3".to_string());
        assert_eq!(
            mgr.resolve_default_target(&["peer-2".to_string(), "peer-3".to_string()]),
            TargetResolution::Target("peer-3".to_string())
        );
    }

    #[test]
    fn test_notify_on_receive_defaults_true_for_legacy_config() {
        let dir = tempdir().expect("tempdir");
        let legacy_json = r#"{"device_id":"dev-legacy","alias":"OldPC","port":53327,"auto_accept":true,"clipboard_sync_enabled":true,"trusted_peers":[]}"#;
        fs::write(dir.path().join(CONFIG_FILE_NAME), legacy_json).expect("write legacy config");

        let mgr = ConfigManager::load_or_init(dir.path().to_path_buf()).expect("load legacy");
        assert!(mgr.config().notify_on_receive);
    }
}
