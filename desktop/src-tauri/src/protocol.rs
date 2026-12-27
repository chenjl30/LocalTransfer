use serde::{Deserialize, Serialize};

pub const CHUNK_SIZE: u64 = 4 * 1024 * 1024;
pub const DEFAULT_PORT: u16 = 53327;
pub const MAX_CLIPBOARD_IMAGE_BYTES: usize = 20 * 1024 * 1024;
pub const PROTOCOL_VERSION: u32 = 1;
pub const STALE_PART_MAX_AGE_SECS: u64 = 7 * 24 * 3600;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DiscoveryBeacon {
    pub device_id: String,
    pub alias: String,
    pub platform: String,
    pub tcp_port: u16,
    pub protocol_version: u32,
    pub cert_fingerprint: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairRequest {
    pub device_id: String,
    pub alias: String,
    pub platform: String,
    pub cert_fingerprint: String,
    pub pin: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairResponse {
    pub accepted: bool,
    pub device_id: String,
    pub alias: String,
    pub platform: String,
    pub cert_fingerprint: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferInitRequest {
    pub transfer_id: String,
    pub file_name: String,
    pub relative_path: String,
    pub file_size: u64,
    pub chunk_size: u64,
    pub total_chunks: u64,
    pub file_sha256: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferInitResponse {
    pub transfer_id: String,
    pub completed_chunks: Vec<u64>,
    pub accepted: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferCompleteRequest {
    pub file_sha256: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ClipboardEvent {
    pub event_id: String,
    pub origin_device_id: String,
    pub content_type: String,
    pub content_hash: String,
    pub timestamp_ms: u64,
    pub payload_base64: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransferState {
    Queued,
    Active,
    Paused,
    Interrupted,
    Completed,
    Failed,
}

pub type TransferStatus = TransferState;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum TransferDirection {
    Send,
    Receive,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransferRecord {
    pub transfer_id: String,
    pub direction: TransferDirection,
    pub peer_device_id: String,
    pub peer_alias: String,
    pub file_name: String,
    pub relative_path: String,
    pub file_size: u64,
    pub transferred_bytes: u64,
    pub speed_bytes_per_sec: u64,
    pub state: TransferState,
    pub saved_path: Option<String>,
    pub error: Option<String>,
    pub updated_at_ms: u64,
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::path::Path;

    #[derive(Debug, Serialize, Deserialize)]
    struct GoldenFixtures {
        discovery_beacon: DiscoveryBeacon,
        pair_request: PairRequest,
        pair_response: PairResponse,
        transfer_init_request: TransferInitRequest,
        transfer_init_response: TransferInitResponse,
        transfer_complete_request: TransferCompleteRequest,
        clipboard_event: ClipboardEvent,
    }

    #[test]
    fn test_golden_fixtures_roundtrip() {
        let fixture_path = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../../protocol-fixtures/v1-golden.json");
        let raw = fs::read_to_string(&fixture_path)
            .unwrap_or_else(|e| panic!("failed to read {}: {e}", fixture_path.display()));

        let original_value: serde_json::Value =
            serde_json::from_str(&raw).expect("golden fixture must be valid JSON");
        let parsed: GoldenFixtures =
            serde_json::from_str(&raw).expect("golden fixture must deserialize into protocol structs");

        assert_eq!(parsed.discovery_beacon.device_id, "dev-win-001");
        assert_eq!(parsed.discovery_beacon.alias, "Chen30");
        assert_eq!(parsed.discovery_beacon.platform, "windows");
        assert_eq!(parsed.discovery_beacon.tcp_port, DEFAULT_PORT);
        assert_eq!(parsed.discovery_beacon.protocol_version, PROTOCOL_VERSION);
        assert_eq!(
            parsed.discovery_beacon.cert_fingerprint,
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        );

        assert_eq!(parsed.pair_request.device_id, "dev-and-001");
        assert_eq!(parsed.pair_request.alias, "x300");
        assert_eq!(parsed.pair_request.platform, "android");
        assert_eq!(parsed.pair_request.pin, "482910");

        assert!(parsed.pair_response.accepted);
        assert_eq!(parsed.pair_response.device_id, "dev-win-001");

        assert_eq!(
            parsed.transfer_init_request.transfer_id,
            "abcdef0123456789abcdef0123456789"
        );
        assert_eq!(parsed.transfer_init_request.file_name, "movie.mkv");
        assert_eq!(parsed.transfer_init_request.relative_path, "videos/movie.mkv");
        assert_eq!(parsed.transfer_init_request.file_size, 8_589_934_592);
        assert_eq!(parsed.transfer_init_request.chunk_size, CHUNK_SIZE);
        assert_eq!(parsed.transfer_init_request.total_chunks, 2048);
        assert_eq!(parsed.transfer_init_request.file_sha256, None);

        assert_eq!(
            parsed.transfer_init_response.transfer_id,
            "abcdef0123456789abcdef0123456789"
        );
        assert_eq!(parsed.transfer_init_response.completed_chunks, vec![0, 1]);
        assert!(parsed.transfer_init_response.accepted);

        assert_eq!(
            parsed.transfer_complete_request.file_sha256.as_deref(),
            Some("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        );

        assert_eq!(parsed.clipboard_event.event_id, "evt-001");
        assert_eq!(parsed.clipboard_event.origin_device_id, "dev-win-001");
        assert_eq!(parsed.clipboard_event.content_type, "text/plain");
        assert_eq!(parsed.clipboard_event.timestamp_ms, 1_766_820_000_000);
        assert_eq!(
            parsed.clipboard_event.payload_base64,
            "SGVsbG8gTG9jYWxUcmFuc2Zlcg=="
        );

        let roundtripped_value =
            serde_json::to_value(&parsed).expect("protocol structs must serialize back to JSON");
        assert_eq!(roundtripped_value, original_value);
    }
}
