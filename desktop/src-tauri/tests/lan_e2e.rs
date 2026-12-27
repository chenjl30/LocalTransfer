use base64::Engine as _;
use localtransfer_lib::client::{ClientError, LanClient, SendProgress, TransferControl};
use localtransfer_lib::config::ConfigManager;
use localtransfer_lib::protocol::{
    ClipboardEvent, PairRequest, TransferCompleteRequest, TransferInitRequest,
    TransferInitResponse, TransferState, CHUNK_SIZE, MAX_CLIPBOARD_IMAGE_BYTES,
};
use localtransfer_lib::server::{start_https_server, RunningServer, ServerEvent, ServerState};
use localtransfer_lib::tls::TlsIdentity;
use localtransfer_lib::transfer_store::{TransferStore, TMP_DIR_NAME};
use sha2::{Digest, Sha256};
use std::fs;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use tempfile::{tempdir, TempDir};

struct TestHarness {
    _server_cfg_dir: TempDir,
    server_save_dir: TempDir,
    _client_cfg_dir: TempDir,
    state: Arc<ServerState>,
    server: RunningServer,
    server_fp: String,
    client_identity: Arc<TlsIdentity>,
    client: LanClient,
}

impl TestHarness {
    async fn start() -> Self {
        let server_cfg_dir = tempdir().expect("server cfg dir");
        let server_save_dir = tempdir().expect("server save dir");
        let client_cfg_dir = tempdir().expect("client cfg dir");

        let mut cfg_mgr = ConfigManager::load_or_init(server_cfg_dir.path().to_path_buf())
            .expect("init server config");
        cfg_mgr.config_mut().alias = "Test-Server-PC".to_string();
        cfg_mgr.config_mut().save_dir = server_save_dir.path().to_path_buf();
        cfg_mgr.config_mut().auto_accept = true;
        cfg_mgr.config_mut().clipboard_sync_enabled = true;
        cfg_mgr.save().expect("save server config");

        let server_device_id = cfg_mgr.config().device_id.clone();
        let server_identity = Arc::new(
            TlsIdentity::load_or_generate(server_cfg_dir.path(), &server_device_id)
                .expect("server TLS identity"),
        );
        let server_fp = server_identity.fingerprint.clone();

        let store = Arc::new(TransferStore::new(server_save_dir.path().to_path_buf()));
        let state = Arc::new(ServerState::new(
            Arc::new(RwLock::new(cfg_mgr)),
            store,
            server_identity,
        ));

        let bind_addr = SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), 0);
        let server = start_https_server(bind_addr, Arc::clone(&state))
            .await
            .expect("start HTTPS server");

        let client_identity = Arc::new(
            TlsIdentity::load_or_generate(client_cfg_dir.path(), "dev-and-test-001")
                .expect("client TLS identity"),
        );
        let client = LanClient::new(Arc::clone(&client_identity));

        Self {
            _server_cfg_dir: server_cfg_dir,
            server_save_dir,
            _client_cfg_dir: client_cfg_dir,
            state,
            server,
            server_fp,
            client_identity,
            client,
        }
    }

    async fn pair_client(&self) {
        let pin = self.state.generate_pair_pin();
        let req = PairRequest {
            device_id: "dev-and-test-001".to_string(),
            alias: "Test-Android".to_string(),
            platform: "android".to_string(),
            cert_fingerprint: self.client_identity.fingerprint.clone(),
            pin,
        };
        let resp = self
            .client
            .pair(self.server.addr, &req)
            .await
            .expect("pairing must succeed");
        assert!(resp.accepted);
        assert_eq!(resp.cert_fingerprint, self.server_fp);
    }
}

fn sha256_hex(data: &[u8]) -> String {
    hex::encode(Sha256::digest(data))
}

fn sha256_file(path: &Path) -> String {
    let bytes = fs::read(path).expect("read file for sha256");
    sha256_hex(&bytes)
}

#[tokio::test]
async fn test_untrusted_peer_rejected_with_403() {
    let harness = TestHarness::start().await;

    let src_dir = tempdir().expect("src dir");
    let sample_file = src_dir.path().join("secret.txt");
    fs::write(&sample_file, b"untrusted payload").expect("write sample file");

    let control = Arc::new(TransferControl::new());
    let noop_progress = Arc::new(|_: SendProgress| {});

    let file_err = harness
        .client
        .send_file(
            harness.server.addr,
            &harness.server_fp,
            &sample_file,
            "secret.txt",
            control,
            noop_progress,
        )
        .await
        .expect_err("untrusted peer must be rejected on file transfer");
    assert!(
        matches!(file_err, ClientError::HttpStatus { status: 403, .. }),
        "expected HTTP 403 for untrusted transfer, got: {file_err:?}"
    );

    let clip = ClipboardEvent {
        event_id: "evt-untrusted-1".to_string(),
        origin_device_id: "dev-and-test-001".to_string(),
        content_type: "text/plain".to_string(),
        content_hash: sha256_hex(b"hi"),
        timestamp_ms: 1_766_820_000_000,
        payload_base64: base64::engine::general_purpose::STANDARD.encode(b"hi"),
    };
    let clip_err = harness
        .client
        .send_clipboard(harness.server.addr, &harness.server_fp, &clip)
        .await
        .expect_err("untrusted peer must be rejected on clipboard");
    assert!(
        matches!(clip_err, ClientError::HttpStatus { status: 403, .. }),
        "expected HTTP 403 for untrusted clipboard, got: {clip_err:?}"
    );

    harness.server.shutdown().await;
}

#[tokio::test]
async fn test_pairing_then_resumable_transfer_after_midway_cancel() {
    let harness = TestHarness::start().await;
    let mut events_rx = harness.state.subscribe_events();

    // 1. Verify invalid PIN is rejected with 401
    let pin = harness.state.generate_pair_pin();
    let wrong_pin = if pin == "000000" { "111111" } else { "000000" };
    let bad_pair_req = PairRequest {
        device_id: "dev-and-test-001".to_string(),
        alias: "Test-Android".to_string(),
        platform: "android".to_string(),
        cert_fingerprint: harness.client_identity.fingerprint.clone(),
        pin: wrong_pin.to_string(),
    };
    let bad_pair_err = harness
        .client
        .pair(harness.server.addr, &bad_pair_req)
        .await
        .expect_err("wrong PIN must fail");
    assert!(
        matches!(bad_pair_err, ClientError::HttpStatus { status: 401, .. }),
        "expected HTTP 401 for wrong PIN, got: {bad_pair_err:?}"
    );

    // 2. Pair with valid 6-digit PIN
    let pair_req = PairRequest {
        device_id: "dev-and-test-001".to_string(),
        alias: "Test-Android".to_string(),
        platform: "android".to_string(),
        cert_fingerprint: harness.client_identity.fingerprint.clone(),
        pin: pin.clone(),
    };
    let pair_resp = harness
        .client
        .pair(harness.server.addr, &pair_req)
        .await
        .expect("valid PIN pairing must succeed");
    assert!(pair_resp.accepted);
    assert_eq!(pair_resp.cert_fingerprint, harness.server_fp);

    // PIN is single-use: reusing the same PIN must now fail with 401
    let reuse_err = harness
        .client
        .pair(harness.server.addr, &pair_req)
        .await
        .expect_err("reused PIN must fail");
    assert!(
        matches!(reuse_err, ClientError::HttpStatus { status: 401, .. }),
        "expected HTTP 401 for reused PIN, got: {reuse_err:?}"
    );

    // 3. Create a 10 MiB file (3 chunks: 4 MiB + 4 MiB + 2 MiB)
    let src_dir = tempdir().expect("src dir");
    let file_size: usize = 10 * 1024 * 1024;
    let mut payload = vec![0u8; file_size];
    for (i, byte) in payload.iter_mut().enumerate() {
        *byte = ((i.wrapping_mul(31).wrapping_add(17)) & 0xFF) as u8;
    }
    let original_sha = sha256_hex(&payload);
    let src_file = src_dir.path().join("big_video.bin");
    fs::write(&src_file, &payload).expect("write 10 MiB file");

    // 4. First attempt: cancel immediately after chunk 0 (or first chunk) succeeds
    let control1 = Arc::new(TransferControl::new());
    let cancel_handle = Arc::clone(&control1);
    let cancelled_once = Arc::new(AtomicBool::new(false));
    let cancelled_flag = Arc::clone(&cancelled_once);
    let on_progress1 = Arc::new(move |p: SendProgress| {
        if p.bytes_sent >= CHUNK_SIZE
            && p.state == TransferState::Active
            && !cancelled_flag.swap(true, Ordering::SeqCst)
        {
            cancel_handle.cancel();
        }
    });

    let first_res = harness
        .client
        .send_file(
            harness.server.addr,
            &harness.server_fp,
            &src_file,
            "big_video.bin",
            control1,
            on_progress1,
        )
        .await;
    assert!(
        matches!(first_res, Err(ClientError::Cancelled)),
        "expected first transfer to be cancelled midway, got: {first_res:?}"
    );

    // Final file must NOT exist yet; staging .part/.meta.json must exist
    let final_path = harness.server_save_dir.path().join("big_video.bin");
    assert!(
        !final_path.exists(),
        "incomplete transfer must not be promoted to final path"
    );
    let tmp_dir = harness.server_save_dir.path().join(TMP_DIR_NAME);
    assert!(tmp_dir.exists(), "staging directory must exist after cancel");

    // 5. Second attempt: resume the same file and verify skipped chunks + intact SHA-256
    let control2 = Arc::new(TransferControl::new());
    let first_reported_bytes = Arc::new(AtomicU64::new(u64::MAX));
    let first_reported_clone = Arc::clone(&first_reported_bytes);
    let on_progress2 = Arc::new(move |p: SendProgress| {
        let _ = first_reported_clone.compare_exchange(
            u64::MAX,
            p.bytes_sent,
            Ordering::SeqCst,
            Ordering::SeqCst,
        );
    });

    let transfer_id = harness
        .client
        .send_file(
            harness.server.addr,
            &harness.server_fp,
            &src_file,
            "big_video.bin",
            control2,
            on_progress2,
        )
        .await
        .expect("resumed transfer must succeed");
    assert!(!transfer_id.is_empty());

    let resumed_initial = first_reported_bytes.load(Ordering::SeqCst);
    assert!(
        resumed_initial >= CHUNK_SIZE,
        "resume should have started with >= 1 completed chunk already on disk, got {resumed_initial}"
    );

    assert!(final_path.exists(), "completed file must exist in save_dir");
    assert_eq!(
        fs::metadata(&final_path).expect("metadata").len(),
        file_size as u64
    );
    assert_eq!(sha256_file(&final_path), original_sha);

    // Verify ServerEvent::FileReceived was emitted
    let mut saw_file_received = false;
    while let Ok(evt) = events_rx.try_recv() {
        if let ServerEvent::FileReceived {
            file_name,
            file_size: recv_size,
            peer_alias,
            ..
        } = evt
        {
            if file_name == "big_video.bin" {
                assert_eq!(recv_size, file_size as u64);
                assert_eq!(peer_alias, "Test-Android");
                saw_file_received = true;
            }
        }
    }
    assert!(saw_file_received, "expected ServerEvent::FileReceived");

    harness.server.shutdown().await;
}

#[tokio::test]
async fn test_corrupted_chunk_http_400_and_retry_succeeds() {
    let harness = TestHarness::start().await;
    harness.pair_client().await;

    let http = harness
        .client
        .build_http_client(Some(&harness.server_fp))
        .expect("pinned http client");
    let base = format!("https://{}", harness.server.addr);

    let payload = b"LocalTransfer integrity verified chunk payload!".to_vec();
    let expected_hash = sha256_hex(&payload);
    let transfer_id = "tx_http_corrupt_001".to_string();

    let init_req = TransferInitRequest {
        transfer_id: transfer_id.clone(),
        file_name: "verified.txt".to_string(),
        relative_path: "verified.txt".to_string(),
        file_size: payload.len() as u64,
        chunk_size: 1024,
        total_chunks: 1,
        file_sha256: Some(expected_hash.clone()),
    };

    let init_resp = http
        .post(format!("{base}/api/v1/transfers/init"))
        .json(&init_req)
        .send()
        .await
        .expect("init request");
    assert_eq!(init_resp.status().as_u16(), 200);
    let init_data: TransferInitResponse = init_resp.json().await.expect("parse init response");
    assert!(init_data.completed_chunks.is_empty());

    // Missing X-Chunk-Sha256 header -> HTTP 400
    let missing_hdr_resp = http
        .put(format!("{base}/api/v1/transfers/{transfer_id}/chunks/0"))
        .body(payload.clone())
        .send()
        .await
        .expect("missing header chunk request");
    assert_eq!(missing_hdr_resp.status().as_u16(), 400);

    // Corrupted body with original SHA-256 header -> HTTP 400
    let mut corrupted = payload.clone();
    corrupted[0] ^= 0xFF;
    let corrupt_resp = http
        .put(format!("{base}/api/v1/transfers/{transfer_id}/chunks/0"))
        .header("X-Chunk-Sha256", &expected_hash)
        .body(corrupted)
        .send()
        .await
        .expect("corrupted chunk request");
    assert_eq!(corrupt_resp.status().as_u16(), 400);

    // Verify chunk 0 is NOT marked completed on re-init
    let reinit_resp = http
        .post(format!("{base}/api/v1/transfers/init"))
        .json(&init_req)
        .send()
        .await
        .expect("re-init request");
    assert_eq!(reinit_resp.status().as_u16(), 200);
    let reinit_data: TransferInitResponse = reinit_resp.json().await.expect("parse re-init");
    assert!(reinit_data.completed_chunks.is_empty());

    // Retry with intact chunk -> HTTP 200
    let ok_chunk_resp = http
        .put(format!("{base}/api/v1/transfers/{transfer_id}/chunks/0"))
        .header("X-Chunk-Sha256", &expected_hash)
        .body(payload.clone())
        .send()
        .await
        .expect("valid retry chunk request");
    assert_eq!(ok_chunk_resp.status().as_u16(), 200);

    // Complete transfer -> HTTP 200 and file matches original bytes
    let complete_resp = http
        .post(format!("{base}/api/v1/transfers/{transfer_id}/complete"))
        .json(&TransferCompleteRequest {
            file_sha256: Some(expected_hash),
        })
        .send()
        .await
        .expect("complete request");
    assert_eq!(complete_resp.status().as_u16(), 200);

    let saved = harness.server_save_dir.path().join("verified.txt");
    assert_eq!(fs::read(&saved).expect("read saved file"), payload);

    harness.server.shutdown().await;
}

#[tokio::test]
async fn test_clipboard_over_20mib_rejected_with_413() {
    let harness = TestHarness::start().await;
    harness.pair_client().await;
    let mut events_rx = harness.state.subscribe_events();

    // 20 MiB + 1 byte exceeds MAX_CLIPBOARD_IMAGE_BYTES (20 MiB)
    let oversized_raw = vec![0xABu8; MAX_CLIPBOARD_IMAGE_BYTES + 1];
    let oversized_b64 = base64::engine::general_purpose::STANDARD.encode(&oversized_raw);
    let event = ClipboardEvent {
        event_id: "evt-oversized-1".to_string(),
        origin_device_id: "dev-and-test-001".to_string(),
        content_type: "image/png".to_string(),
        content_hash: sha256_hex(&oversized_raw),
        timestamp_ms: 1_766_820_001_000,
        payload_base64: oversized_b64,
    };

    let err = harness
        .client
        .send_clipboard(harness.server.addr, &harness.server_fp, &event)
        .await
        .expect_err("clipboard > 20 MiB must be rejected");
    assert!(
        matches!(err, ClientError::HttpStatus { status: 413, .. }),
        "expected HTTP 413 Payload Too Large, got: {err:?}"
    );

    // Ensure no ClipboardReceived event was emitted
    while let Ok(evt) = events_rx.try_recv() {
        assert!(
            !matches!(evt, ServerEvent::ClipboardReceived { .. }),
            "oversized clipboard must not emit ClipboardReceived event"
        );
    }

    harness.server.shutdown().await;
}

#[tokio::test]
async fn test_clipboard_text_delivered_to_trusted_peer() {
    let harness = TestHarness::start().await;
    harness.pair_client().await;
    let mut events_rx = harness.state.subscribe_events();

    let text = b"Hello LocalTransfer Clipboard!";
    let event = ClipboardEvent {
        event_id: "evt-text-001".to_string(),
        origin_device_id: "dev-and-test-001".to_string(),
        content_type: "text/plain".to_string(),
        content_hash: sha256_hex(text),
        timestamp_ms: 1_766_820_002_000,
        payload_base64: base64::engine::general_purpose::STANDARD.encode(text),
    };

    harness
        .client
        .send_clipboard(harness.server.addr, &harness.server_fp, &event)
        .await
        .expect("clipboard delivery to trusted peer must succeed");

    let mut received: Option<(ClipboardEvent, String)> = None;
    while let Ok(evt) = events_rx.try_recv() {
        if let ServerEvent::ClipboardReceived {
            event: recv_evt,
            peer_alias,
        } = evt
        {
            received = Some((recv_evt, peer_alias));
            break;
        }
    }

    let (recv_evt, peer_alias) = received.expect("expected ClipboardReceived event");
    assert_eq!(recv_evt, event);
    assert_eq!(peer_alias, "Test-Android");

    harness.server.shutdown().await;
}

#[tokio::test]
async fn test_send_folder_preserves_nested_relative_paths() {
    let harness = TestHarness::start().await;
    harness.pair_client().await;

    let src_root = tempdir().expect("src root");
    let album_dir = src_root.path().join("album");
    let sub_dir = album_dir.join("2026");
    fs::create_dir_all(&sub_dir).expect("create nested dir");

    let f1 = album_dir.join("readme.txt");
    let f2 = sub_dir.join("photo.bin");
    fs::write(&f1, b"album notes").expect("write f1");
    fs::write(&f2, b"fake jpeg bytes 12345").expect("write f2");

    let seen_files = Arc::new(Mutex::new(Vec::<String>::new()));
    let seen_clone = Arc::clone(&seen_files);
    let progress_cb = Arc::new(move |p: SendProgress| {
        if p.state == TransferState::Completed {
            seen_clone.lock().unwrap().push(p.file_name);
        }
    });

    let ids = harness
        .client
        .send_folder(
            harness.server.addr,
            &harness.server_fp,
            &album_dir,
            Arc::new(TransferControl::new()),
            progress_cb,
        )
        .await
        .expect("send_folder must succeed");

    assert_eq!(ids.len(), 2);
    assert_eq!(
        fs::read(harness.server_save_dir.path().join("album").join("readme.txt"))
            .expect("read saved f1"),
        b"album notes"
    );
    assert_eq!(
        fs::read(
            harness
                .server_save_dir
                .path()
                .join("album")
                .join("2026")
                .join("photo.bin")
        )
        .expect("read saved f2"),
        b"fake jpeg bytes 12345"
    );
    assert_eq!(seen_files.lock().unwrap().len(), 2);

    harness.server.shutdown().await;
}
