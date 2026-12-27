# LocalTransfer Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build LocalTransfer, a lightweight LAN-only Windows ↔ Android file transfer (≤ 10 GiB with resumable 4 MiB chunks) and bidirectional clipboard sync application, compiled entirely in the cloud via GitHub Actions.

**Architecture:** Windows runs a Rust + Tauri v2 daemon that starts tray-only (~10–20 MB idle RAM), dynamically creates a compact native WebView2 window on demand, and destroys the WebView on close while keeping the LAN HTTPS server, UDP discovery, Win32 clipboard hook, and Explorer `--send` IPC running. Android runs a native Kotlin app with a Foreground Service, `MANAGE_EXTERNAL_STORAGE` `RandomAccessFile` chunk writer, lightweight `SSLServerSocket` HTTPS server, OkHttp 4 pinned-TLS client, Share Sheet receiver, and notification/tile clipboard push. Both clients speak an identical JSON + binary-chunk HTTPS protocol on port `53327` verified by shared golden fixtures in cloud CI.

**Tech Stack:** Rust (Tauri v2, Tokio, Axum, Rustls, rcgen, sha2, reqwest), Vanilla HTML/CSS/JS (Tauri compact UI), Kotlin (Android SDK 35 / minSdk 29, Jetpack Compose Material3, Coroutines, OkHttp 4, BouncyCastle), GitHub Actions (`windows-latest` & `ubuntu-latest`).

**Spec:** `docs/superpowers/specs/2026-12-27-lan-transfer-design.md`

## Global Constraints

- Project name is `LocalTransfer`; Windows binary is `localtransfer.exe`; Android default save directory is `/storage/emulated/0/Download/LocalTransfer/`; temporary directory name is `.localtransfer-tmp/`.
- Default network port is `53327` (both TCP HTTPS and UDP discovery) to avoid colliding with LocalSend (`53317`).
- Fixed chunk size is `4 * 1024 * 1024` bytes (4 MiB) with per-chunk `X-Chunk-Sha256` verification and 64-bit offsets (`u64` / `Long`) supporting files up to 10 GiB+.
- Clipboard image sync cap is `20 * 1024 * 1024` bytes (20 MiB); anti-loop uses `last_applied_hash` + 2-second suppression window.
- Stale incomplete `.part` + `.meta.json` files older than 7 days are automatically pruned.
- Windows tray idle memory must remain ~10–20 MB: startup creates NO WebView window, and closing the window destroys the WebView instance rather than calling `hide()`.
- Windows Explorer right-click registration uses per-user `HKCU\Software\Classes\*\shell\LocalTransfer` and `HKCU\Software\Classes\Directory\shell\LocalTransfer` (no admin, no COM DLL / MSIX).
- Android storage uses `MANAGE_EXTERNAL_STORAGE` (sideloaded APK, no Google Play) with `RandomAccessFile`, atomic rename with `(1)`/`(2)` collision avoidance, and `MediaScannerConnection.scanFile()`.
- Local PC has **zero** Rust/Cargo/JDK/Android SDK installed and must NOT install them locally; Rust and Kotlin compilation/tests execute on GitHub Actions (public repo with free unlimited minutes, triggered by path-filtered pushes to `main`, `workflow_dispatch`, and `v*` tags). Android signing keystore is generated locally via Git's bundled `openssl.exe` (never uploaded as a public artifact) and stored solely in GitHub Actions Secrets.
- Existing workspace folders `LocalSend-Windows/`, `LocalSend-Android/`, and `transfer-data/` must remain untouched and excluded in `.gitignore`.

## Review Focus

1. **Path traversal in `file_name` / `relative_path`** (e.g. `../../evil.txt`, `C:\abs`, `\leading`, NUL byte): both Rust and Kotlin `TransferStore` must reject with an invalid-path error before creating or opening any file.
2. **Corrupted chunk bytes vs `X-Chunk-Sha256`**: receiver must reject with HTTP `400`, leave the chunk unmarked in `.meta.json`, and permit a subsequent valid retry of the same chunk index.
3. **64-bit offsets for > 4 GiB files** (chunk index `>= 1024`, offset `>= 4 GiB`): both Rust and Kotlin offset calculation must stay in 64-bit math without overflow.
4. **Clipboard echo loop & > 20 MiB image payload**: applying a remote clipboard payload must suppress re-sending the same hash for 2 seconds, and `/api/v1/clipboard` must reject payloads > 20 MiB with HTTP `413`.
5. **Untrusted peer calling transfer or clipboard endpoints**: any TLS client whose certificate SHA-256 fingerprint is not in `trusted_peers` must be rejected with HTTP `403` on `/api/v1/transfers/*` and `/api/v1/clipboard`.

---

## File Structure Overview

- Root & CI: `.gitignore`, `.github/workflows/build-windows.yml`, `.github/workflows/build-android.yml`, `protocol-fixtures/v1-golden.json`
- Windows (`desktop/`):
  - `desktop/ui/index.html`, `desktop/ui/styles.css`, `desktop/ui/app.js`
  - `desktop/src-tauri/Cargo.toml`, `desktop/src-tauri/build.rs`, `desktop/src-tauri/tauri.conf.json`, `desktop/src-tauri/capabilities/default.json`, `desktop/src-tauri/icons/{32x32.png,128x128.png,icon.ico}`
  - `desktop/src-tauri/src/{main.rs,lib.rs,config.rs,protocol.rs,tls.rs,transfer_store.rs,discovery.rs,server.rs,client.rs,clipboard.rs,windows_shell.rs}`
- Android (`android/`):
  - `android/settings.gradle.kts`, `android/build.gradle.kts`, `android/gradle.properties`, `android/app/build.gradle.kts`, `android/app/src/main/AndroidManifest.xml`
  - `android/app/src/main/java/com/localtransfer/protocol/Protocol.kt`
  - `android/app/src/main/java/com/localtransfer/crypto/TlsIdentity.kt`
  - `android/app/src/main/java/com/localtransfer/storage/TransferStore.kt`
  - `android/app/src/main/java/com/localtransfer/net/{LanDiscovery.kt,LanHttpServer.kt,LanHttpClient.kt}`
  - `android/app/src/main/java/com/localtransfer/clipboard/ClipboardSyncManager.kt`
  - `android/app/src/main/java/com/localtransfer/service/TransferForegroundService.kt`
  - `android/app/src/main/java/com/localtransfer/ui/{MainActivity.kt,ShareReceiverActivity.kt,ClipboardPushActivity.kt,ClipboardTileService.kt}`

---

### Task 1: Repository Initialization, Workspace Isolation & Cloud CI Workflows

**Files:**
- Create: `.gitignore`
- Create: `protocol-fixtures/v1-golden.json`
- Create: `.github/workflows/build-windows.yml`
- Create: `.github/workflows/build-android.yml`

**Interfaces:**
- Consumes: none
- Produces:
  - Git repository initialized at workspace root with `LocalSend-Windows/`, `LocalSend-Android/`, `transfer-data/` strictly ignored.
  - Shared wire-format fixtures in `protocol-fixtures/v1-golden.json` consumed by Task 2 (Rust) and Task 5 (Kotlin) tests.
  - Two GitHub Actions workflows triggered on path-filtered pushes to `main`, `workflow_dispatch`, and `v*` tags.

- [ ] **Step 1: Initialize git repository and create `.gitignore`**

Initialize git (`git init -b main`) if not already a repo. Create `.gitignore` excluding `LocalSend-Windows/`, `LocalSend-Android/`, `transfer-data/`, `desktop/src-tauri/target/`, `android/.gradle/`, `android/build/`, `android/app/build/`, `*.jks`, `*.p12`, `.localtransfer-tmp/`.

- [ ] **Step 2: Verify existing LocalSend directories are ignored**

Run: `git status --short`
Expected: `LocalSend-Windows/`, `LocalSend-Android/`, `transfer-data/` do NOT appear in untracked files.

- [ ] **Step 3: Create `protocol-fixtures/v1-golden.json`**

Include exact canonical JSON examples for all 6 v1 protocol payloads using `snake_case` field names:
- `discovery_beacon`: `{ "device_id", "alias", "platform", "tcp_port": 53327, "protocol_version": 1, "cert_fingerprint" }`
- `pair_request`: `{ "device_id", "alias", "platform", "cert_fingerprint", "pin" }`
- `pair_response`: `{ "accepted": true, "device_id", "alias", "platform", "cert_fingerprint" }`
- `transfer_init_request`: `{ "transfer_id", "file_name", "relative_path", "file_size", "chunk_size": 4194304, "total_chunks", "file_sha256" }`
- `transfer_init_response`: `{ "transfer_id", "completed_chunks": [0, 1], "accepted": true }`
- `clipboard_event`: `{ "event_id", "origin_device_id", "content_type": "text/plain", "content_hash", "timestamp_ms", "payload_base64" }`

- [ ] **Step 4: Create `.github/workflows/build-windows.yml`**

Trigger: `push` to `main` (paths: `desktop/**`, `protocol-fixtures/**`, `.github/workflows/build-windows.yml`), `workflow_dispatch`, and `push.tags: ['v*']` on `windows-latest`.
Steps: checkout, `dtolnay/rust-toolchain@stable`, `Swatinem/rust-cache@v2` (workspaces: `desktop/src-tauri`), `cargo test --manifest-path desktop/src-tauri/Cargo.toml`, install `tauri-cli` (`^2`) cached via `taiki-e/install-action@v2`, run `cargo tauri build` in `desktop/src-tauri`, create `LocalTransfer-Windows-portable.zip` containing `localtransfer.exe` + empty `{}` `config.json` (portable mode), upload `.zip` and NSIS `.exe` via `actions/upload-artifact@v4`, and attach to GitHub Release when `startsWith(github.ref, 'refs/tags/v')`.

- [ ] **Step 5: Create `.github/workflows/build-android.yml`**

Trigger: `push` to `main` (paths: `android/**`, `protocol-fixtures/**`, `.github/workflows/build-android.yml`), `workflow_dispatch`, and `push.tags: ['v*']` on `ubuntu-latest`.
Steps: checkout, `actions/setup-java@v4` (temurin 17), `gradle/actions/setup-gradle@v4` (Gradle 8.10.2 so no checked-in wrapper jar is required), run `gradle -p android testDebugUnitTest`, decode `secrets.ANDROID_KEYSTORE_BASE64` into `android/app/release.p12` if secret is set (building `assembleRelease`; if secret is absent, emit a `::warning::` and run `assembleDebug` so initial smoke builds still succeed), upload `.apk` via `actions/upload-artifact@v4`, and attach to GitHub Release on `v*` tags.

- [ ] **Step 6: Validate JSON fixture locally with Python and commit**

Run: `python -c "import json, pathlib; json.loads(pathlib.Path('protocol-fixtures/v1-golden.json').read_text(encoding='utf-8')); print('JSON OK')"`
Expected: `JSON OK`. Then commit `.gitignore`, `protocol-fixtures/v1-golden.json`, `.github/workflows/*.yml`, and `docs/superpowers/specs/2026-12-27-lan-transfer-design.md`.

---

### Task 2: Windows Core Protocol, Config, TLS Pinning & Resumable Transfer Store (Rust)

**Files:**
- Create: `desktop/src-tauri/Cargo.toml`
- Create: `desktop/src-tauri/src/protocol.rs`
- Create: `desktop/src-tauri/src/config.rs`
- Create: `desktop/src-tauri/src/tls.rs`
- Create: `desktop/src-tauri/src/transfer_store.rs`

**Interfaces:**
- Consumes: `protocol-fixtures/v1-golden.json`
- Produces:
  - `protocol::{CHUNK_SIZE, DEFAULT_PORT, MAX_CLIPBOARD_IMAGE_BYTES, DiscoveryBeacon, PairRequest, PairResponse, TransferInitRequest, TransferInitResponse, ClipboardEvent, TransferStatus}`
  - `config::{AppConfig, TrustedPeer, ConfigManager::load_or_init(base_dir: PathBuf) -> Result<Self>, ConfigManager::save(&self) -> Result<()>}`
  - `tls::{TlsIdentity::load_or_generate(dir: &Path, device_id: &str) -> Result<Self>, TlsIdentity::fingerprint_sha256(&self) -> String, build_server_config(&TlsIdentity) -> Result<Arc<ServerConfig>>, build_pinned_client_config(expected_fp: Option<&str>) -> Result<Arc<ClientConfig>>}`
  - `transfer_store::{TransferStore::new(save_dir: PathBuf) -> Self, sanitize_relative_path(raw: &str) -> Result<PathBuf>, compute_transfer_id(file_name: &str, file_size: u64, quick_fp: &str) -> String, init_transfer(&self, req: &TransferInitRequest) -> Result<TransferInitResponse>, write_chunk(&self, transfer_id: &str, index: u64, data: &[u8], expected_sha256: &str) -> Result<()>, complete_transfer(&self, transfer_id: &str, expected_file_sha256: Option<&str>) -> Result<PathBuf>, cleanup_stale(&self, max_age_secs: u64) -> Result<usize>}`

- [ ] **Step 1: Define `desktop/src-tauri/Cargo.toml` dependencies**

Pin lean, pure-Rust dependencies avoiding OpenSSL/C-library headaches on `windows-latest`: `tauri = { version = "2", features = ["tray-icon"] }`, `tauri-plugin-single-instance = "2"`, `tauri-plugin-notification = "2"`, `tauri-plugin-global-shortcut = "2"`, `tokio = { version = "1", features = ["full"] }`, `axum = "0.8"`, `axum-server = { version = "0.7", features = ["tls-rustls"] }`, `rustls = { version = "0.23", features = ["ring"] }`, `rcgen = "0.13"`, `reqwest = { version = "0.12", default-features = false, features = ["rustls-tls", "json", "stream"] }`, `serde = { version = "1", features = ["derive"] }`, `serde_json = "1"`, `sha2 = "0.10"`, `hex = "0.4"`, `uuid = { version = "1", features = ["v4"] }`, `base64 = "0.22"`, `fs2 = "0.4"`, `arboard = "3"`, `image = { version = "0.25", default-features = false, features = ["png"] }`, `winreg = "0.55"` (target `cfg(windows)`), `windows-sys = { version = "0.59", features = ["Win32_Foundation", "Win32_System_DataExchange", "Win32_UI_WindowsAndMessaging", "Win32_System_LibraryLoader"] }` (target `cfg(windows)`), dev-deps `tempfile = "3"`. Set `bin` name to `localtransfer`.

- [ ] **Step 2: Implement `protocol.rs` with golden-fixture deserialization tests**

Define exact constants (`CHUNK_SIZE = 4 * 1024 * 1024`, `DEFAULT_PORT = 53327`, `MAX_CLIPBOARD_IMAGE_BYTES = 20 * 1024 * 1024`) and serde structs matching `protocol-fixtures/v1-golden.json`.
Add unit test `test_golden_fixtures_roundtrip` asserting every fixture object in `../../protocol-fixtures/v1-golden.json` (relative to `CARGO_MANIFEST_DIR`) deserializes cleanly with exact field values.

- [ ] **Step 3: Implement `config.rs` with portable-mode and trust-list tests**

`ConfigManager::load_or_init`: if `config.json` exists next to executable (or provided `base_dir`), operate in portable mode; default `port = 53327`, `auto_accept = true`, `clipboard_sync_enabled = true`. Provide `resolve_default_target(&self, online_ids: &[String]) -> TargetResolution` (`Target(String)` | `Ambiguous(Vec<String>)` | `NoOnlinePeer`) implementing Section 5.2.1 routing rules.
Add unit tests: `test_config_roundtrip_and_defaults`, `test_target_routing_single_default_and_ambiguous`.

- [ ] **Step 4: Implement `tls.rs` with cert generation & fingerprint pinning tests**

Generate persistent ECDSA P-256 self-signed cert/key (`cert.pem`, `key.pem`) via `rcgen`; compute lowercase hex SHA-256 of DER cert bytes. Build `rustls::ServerConfig` (with optional client-cert verification or header+TLS binding — specifically, enable `WebPki`/custom `ClientCertVerifier` that accepts any syntactically valid client cert and exposes the client cert DER to Axum handlers so handlers verify `peer_cert_fingerprint` directly against `trusted_peers`!) and `rustls::ClientConfig` presenting local identity cert and verifying server cert against `expected_fp` (or TOFU only during `/api/v1/pair/*`).
Add unit tests: `test_tls_identity_persists_same_fingerprint`, `test_pinned_verifier_accepts_matching_and_rejects_mismatch`.

- [ ] **Step 5: Implement `transfer_store.rs` with comprehensive resumable & edge-case tests**

Implement:
- `sanitize_relative_path`: rejects empty, NUL, `..`, leading `/` or `\`, Windows drive prefixes (`C:`), and invalid Windows filename chars.
- `init_transfer`: checks free disk space via `fs2::available_space` against remaining bytes, creates `.localtransfer-tmp/<transfer_id>.part` & `.meta.json`, or resumes existing matching `.meta.json` returning sorted `completed_chunks`.
- `write_chunk`: computes `sha256(data)` and compares with `expected_sha256` (returns `StoreError::HashMismatch` without updating `.meta.json` if mismatched); computes 64-bit offset `index.checked_mul(chunk_size)` (`u64`), seeks and writes bytes, persists `.meta.json` atomically (`write tmp -> rename`).
- `complete_transfer`: verifies all `0..total_chunks` completed, optionally streams `.part` to verify `file_sha256`, picks non-colliding final path (`foo.txt` → `foo (1).txt` → `foo (2).txt`), atomically renames `.part` into target, removes `.meta.json`.
- `cleanup_stale`: removes `.part` + `.meta.json` pairs whose mtime exceeds `max_age_secs` (7 days = `604_800`).

Add unit tests covering all Review Focus items:
- `test_sanitize_rejects_path_traversal_and_abs_paths`
- `test_corrupted_chunk_rejected_and_retry_succeeds`
- `test_chunk_offset_64bit_over_4gib` (asserts `offset_for_chunk(1500, 4 * 1024 * 1024) == 6_291_456_000u64`)
- `test_resume_skips_completed_chunks_and_completes_atomically`
- `test_collision_renaming_appends_numbered_suffix`
- `test_cleanup_stale_deletes_only_expired_parts`

- [ ] **Step 6: Commit Task 2**

Commit `desktop/src-tauri/Cargo.toml` and `desktop/src-tauri/src/{protocol,config,tls,transfer_store}.rs` (`cargo test` will be verified in cloud CI after Task 4 / Task 8).

---

### Task 3: Windows LAN Discovery, HTTPS Server & Concurrent Chunk Client (Rust)

**Files:**
- Create: `desktop/src-tauri/src/discovery.rs`
- Create: `desktop/src-tauri/src/server.rs`
- Create: `desktop/src-tauri/src/client.rs`

**Interfaces:**
- Consumes: Task 2 (`protocol`, `config`, `tls`, `transfer_store`)
- Produces:
  - `discovery::{DiscoveredPeer, DiscoveryService::start(config, cert_fp, tx_events) -> Result<Self>, DiscoveryService::online_peers(&self) -> Vec<DiscoveredPeer>, DiscoveryService::add_manual_peer(&self, addr: SocketAddr) -> Result<()>}`
  - `server::{ServerState, start_https_server(bind_addr: SocketAddr, state: Arc<ServerState>, tls_identity: &TlsIdentity) -> Result<JoinHandle<()>>}`
  - `client::{TransferControl (pause/cancel token), LanClient::new(identity: Arc<TlsIdentity>), LanClient::pair(addr, expected_pin, self_info) -> Result<PairResponse>, LanClient::send_file(peer, file_path, relative_path, control, progress_cb) -> Result<()>, LanClient::send_folder(peer, dir_path, control, progress_cb) -> Result<()>, LanClient::send_clipboard(peer, event) -> Result<()>}`

- [ ] **Step 1: Implement `discovery.rs`**

UDP socket bound to `0.0.0.0:port` with `SO_REUSEADDR` + `set_broadcast(true)`. Sends `DiscoveryBeacon` JSON every 3 seconds to `255.255.255.255:port` (and interface broadcast addresses), listens for peers, ignores own `device_id`, expires peers silent > 12 seconds. Supports manual IP probe.
Add unit test: `test_discovery_peer_expiry_and_self_filter`.

- [ ] **Step 2: Implement `server.rs`**

Axum router mounted on `axum_server::bind_rustls` with custom acceptor exposing peer client TLS cert SHA-256 fingerprint via request extension:
- `POST /api/v1/pair/request` & `POST /api/v1/pair/confirm`: verifies active 6-digit PIN (single-use, 120s TTL), adds peer to `ConfigManager::trusted_peers`, persists config.
- Trust guard middleware on `/api/v1/transfers/*` and `/api/v1/clipboard`: verifies peer client TLS fingerprint exists in `trusted_peers` AND `auto_accept` (or active session), returning `403 Forbidden` otherwise.
- `POST /api/v1/transfers/init`: calls `TransferStore::init_transfer`.
- `PUT /api/v1/transfers/{id}/chunks/{index}`: checks `X-Chunk-Sha256`, calls `TransferStore::write_chunk` (maps `HashMismatch` → `400`, `InvalidPath` → `400`, `NotFound` → `404`).
- `POST /api/v1/transfers/{id}/complete`: calls `TransferStore::complete_transfer`, emits incoming-file event for OS notification & history.
- `POST /api/v1/clipboard`: enforces payload `<= MAX_CLIPBOARD_IMAGE_BYTES` (returns `413 Payload Too Large` if exceeded), emits incoming-clipboard event to `ClipboardService`.

- [ ] **Step 3: Implement `client.rs`**

Builds `reqwest::Client` using `tls::build_pinned_client_config` (presents local client cert, pins peer server cert fingerprint).
- `send_file`: computes quick fingerprint (first+last 64 KiB + size), computes `transfer_id`, sends `init`, filters out `completed_chunks`, uploads remaining 4 MiB chunks with concurrency = 3 (`tokio::sync::Semaphore`), respects pause/cancel `TransferControl`, sends `complete` with whole-file SHA-256.
- `send_folder`: walks directory recursively computing relative POSIX paths, sends each file sequentially with resume support.

- [ ] **Step 4: Write Rust loopback integration tests in `desktop/src-tauri/tests/lan_e2e.rs`**

Tests spinning up two in-process `TlsIdentity` + `ServerState` + `LanClient` instances on `127.0.0.1:0`:
- `test_untrusted_peer_rejected_with_403` (Review Focus #5)
- `test_pairing_then_resumable_transfer_after_midway_cancel`: cancels after 1 chunk of a 10 MiB file, restarts `send_file`, asserts `init` reports chunk 0 already complete and final file SHA-256 matches original.
- `test_clipboard_over_20mib_rejected_with_413` (Review Focus #4)
- `test_clipboard_text_delivered_to_trusted_peer`

- [ ] **Step 5: Commit Task 3**

Commit `desktop/src-tauri/src/{discovery,server,client}.rs` and `desktop/src-tauri/tests/lan_e2e.rs`.

---

### Task 4: Windows Clipboard Watcher, Shell Context Menu & Tauri v2 Destroy-on-Close Shell

**Files:**
- Create: `desktop/src-tauri/src/clipboard.rs`
- Create: `desktop/src-tauri/src/windows_shell.rs`
- Create: `desktop/src-tauri/src/lib.rs`
- Create: `desktop/src-tauri/src/main.rs`
- Create: `desktop/src-tauri/build.rs`
- Create: `desktop/src-tauri/tauri.conf.json`
- Create: `desktop/src-tauri/capabilities/default.json`
- Create: `desktop/src-tauri/icons/{32x32.png,128x128.png,icon.ico}`
- Create: `desktop/ui/{index.html,styles.css,app.js}`

**Interfaces:**
- Consumes: Task 2 & Task 3
- Produces:
  - `clipboard::{AntiLoopGuard::new(window_ms: u64), AntiLoopGuard::record_applied(&mut self, hash: &str), AntiLoopGuard::should_ignore(&self, hash: &str) -> bool, start_clipboard_watcher(state) -> Result<()>, apply_remote_clipboard(guard, event) -> Result<()>, push_current_clipboard(state) -> Result<()>}`
  - `windows_shell::{set_context_menu_enabled(enabled: bool, exe_path: &Path) -> Result<()>, is_context_menu_enabled() -> bool}`
  - Tauri commands exposed to `desktop/ui/app.js`: `get_state`, `generate_pair_pin`, `pair_with_peer`, `add_manual_peer`, `send_paths`, `pause_transfer`, `resume_transfer`, `cancel_transfer`, `push_clipboard_now`, `update_settings`, `open_save_dir`, `copy_history_text`.

- [ ] **Step 1: Implement `clipboard.rs` with anti-loop unit tests**

Implement `AntiLoopGuard` (stores `last_applied_hash: Option<String>` and `applied_at: Option<Instant>`, suppresses matching hash for `2000ms`). On `cfg(windows)`, spawn a dedicated lightweight OS thread creating a hidden `HWND_MESSAGE` window calling `AddClipboardFormatListener` (`WM_CLIPBOARDUPDATE` = `0x031D`) — zero polling, 0% idle CPU. On update, read text or PNG image via `arboard`, check size `<= 20 MiB` and `!guard.should_ignore(&hash)`, and broadcast `ClipboardEvent` to online trusted peers with clipboard sync enabled.
Add unit tests: `test_anti_loop_suppresses_same_hash_within_2s_and_allows_different_hash` (Review Focus #4).

- [ ] **Step 2: Implement `windows_shell.rs`**

Under `cfg(windows)`, write/delete `HKCU\Software\Classes\*\shell\LocalTransfer` (`"通过 LocalTransfer 发送"`, `command` = `"\"<exe>\" --send \"%1\""`) and `HKCU\Software\Classes\Directory\shell\LocalTransfer` (`"\"<exe>\" --send \"%1\""`) using `winreg`. No admin rights required.

- [ ] **Step 3: Implement `lib.rs`, `main.rs`, `build.rs`, `tauri.conf.json`, `capabilities/default.json` and generate app icons**

- `tauri.conf.json`: `"windows": []` (CRITICAL: zero initial windows at startup so WebView2 is NOT spawned until user opens the UI!), `productName: "LocalTransfer"`, `identifier: "com.localtransfer.desktop"`, `frontendDist: "../ui"`.
- `lib.rs`:
  - Sets up system tray (`打开主窗口`, `发送当前剪贴板`, `打开接收目录`, `剪贴板自动同步 ✓`, `退出`).
  - Registers `tauri-plugin-single-instance`: parses `--send <path>` arguments and invokes headless `send_paths` directly in Rust without creating a window (only opens compact window if `resolve_default_target` returns `Ambiguous`).
  - Registers global shortcut (`Ctrl+Alt+S`) to trigger `push_current_clipboard`.
  - `open_or_focus_window(app)`: if window `"main"` exists, focus it; otherwise build a compact 460×620 native window via `WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))` with drag-drop enabled.
  - `RunEvent::ExitRequested { api, .. }` prevents exit when the last window closes (`api.prevent_exit()`), allowing the window's close action to **actually destroy the WebView** while the Rust tray daemon continues running at ~10–20 MB RAM!
- Generate minimal valid `32x32.png`, `128x128.png`, `icon.ico` locally via Python script.

- [ ] **Step 4: Build lightweight `desktop/ui/{index.html,styles.css,app.js}`**

Matches Section 5.6 mockup: top online device bar + settings gear, drag-and-drop zone + file picker + `[发送剪贴板]` button, quick toggles (`自动同步剪贴板`, `自动接收: 仅受信设备`), active & recent transfer list with progress bar / speed / `[暂停]` `[续传]` `[×]` / `[打开目录]` / `[复制]`, pairing modal (6-digit PIN + manual IP input), settings drawer (save dir, port, Explorer right-click toggle, default device). Uses zero npm build tools — pure ES module using `window.__TAURI__.core.invoke` and `window.__TAURI__.event.listen`.

- [ ] **Step 5: Verify JS syntax locally and commit Task 4**

Run: `node --check desktop/ui/app.js`
Expected: exit code 0 (no syntax errors). Commit all `desktop/` files.

---

### Task 5: Android Project Scaffolding, Protocol, TLS Pinning & RandomAccessFile Transfer Store (Kotlin)

**Files:**
- Create: `android/settings.gradle.kts`
- Create: `android/build.gradle.kts`
- Create: `android/gradle.properties`
- Create: `android/app/build.gradle.kts`
- Create: `android/app/src/main/java/com/localtransfer/protocol/Protocol.kt`
- Create: `android/app/src/main/java/com/localtransfer/crypto/TlsIdentity.kt`
- Create: `android/app/src/main/java/com/localtransfer/storage/TransferStore.kt`
- Create: `android/app/src/test/java/com/localtransfer/ProtocolAndStoreTest.kt`

**Interfaces:**
- Consumes: `protocol-fixtures/v1-golden.json`
- Produces:
  - `Protocol`: constants (`CHUNK_SIZE = 4L * 1024 * 1024`, `DEFAULT_PORT = 53327`, `MAX_CLIPBOARD_IMAGE_BYTES = 20 * 1024 * 1024`) and `@Serializable` data classes matching `v1-golden.json` verbatim.
  - `TlsIdentity`: `loadOrGenerate(dir: File, deviceId: String): TlsIdentity`, `fingerprintSha256: String`, `createServerSslContext(): SSLContext`, `createPinnedOkHttpClient(expectedFingerprint: String?): OkHttpClient`.
  - `TransferStore`: `sanitizeRelativePath(raw: String): String`, `computeTransferId(fileName: String, fileSize: Long, quickFp: String): String`, `initTransfer(req: TransferInitRequest): TransferInitResponse`, `writeChunk(transferId: String, index: Long, data: ByteArray, expectedSha256: String)`, `completeTransfer(transferId: String, expectedFileSha256: String?): File`, `cleanupStale(maxAgeMillis: Long): Int`.

- [ ] **Step 1: Scaffold Gradle Kotlin DSL project (`android/`)**

Configure `compileSdk = 35`, `minSdk = 29`, `targetSdk = 35`, Kotlin 2.0.21, Compose BOM, `kotlinx-serialization-json`, `kotlinx-coroutines-android`, `okhttp:4.12.0`, `org.bouncycastle:bcpkix-jdk18on:1.79` (for self-signed X.509 cert generation in both Android & JVM unit tests), `junit:4.13.2`. Configure `signingConfigs.release` reading env vars `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD` when present.

- [ ] **Step 2: Implement `Protocol.kt` and `TlsIdentity.kt`**

Mirror every JSON field name (`@SerialName` in `snake_case`) from `protocol-fixtures/v1-golden.json`. `TlsIdentity` generates ECDSA P-256 self-signed X.509 certificate + PKCS8 private key persisted to app-private storage, computes lowercase hex SHA-256 fingerprint, builds `SSLServerSocketFactory` (with `wantClientAuth = true` + trust-all-syntax `X509TrustManager` so the server inspects the presented peer certificate fingerprint directly against `trustedPeers`), and builds `OkHttpClient` presenting local client cert + pinning server cert fingerprint (TOFU allowed only when `expectedFingerprint == null` during pairing).

- [ ] **Step 3: Implement `TransferStore.kt`**

Uses `RandomAccessFile` on `<saveDir>/.localtransfer-tmp/<transferId>.part` and atomic `.meta.json`:
- `sanitizeRelativePath` rejects `..`, leading `/` or `\`, drive letters (`:`), NUL chars.
- `initTransfer` checks `saveDir.usableSpace`, resumes existing matching `.meta.json`, returns sorted `completed_chunks`.
- `writeChunk` verifies SHA-256 against `expectedSha256` (throws `ChunkHashMismatchException` without marking complete), writes at 64-bit `Long` offset `index * chunkSize`, atomically updates `.meta.json`.
- `completeTransfer` verifies all chunks present + optional whole-file SHA-256, resolves non-colliding final file (`name (1).ext`), atomically renames `.part` into destination, deletes `.meta.json`.
- `cleanupStale` deletes `.part`/`.meta.json` older than 7 days (`604_800_000L` ms).

- [ ] **Step 4: Write JVM unit tests `ProtocolAndStoreTest.kt`**

Tests mirroring every Rust test + Review Focus item:
- `testGoldenFixturesRoundtrip` (reads `../../protocol-fixtures/v1-golden.json` relative to `android/app/`)
- `testTlsIdentityPersistsSameFingerprint`
- `testSanitizeRejectsPathTraversalAndAbsPaths` (Review Focus #1)
- `testCorruptedChunkRejectedAndRetrySucceeds` (Review Focus #2)
- `testChunkOffset64BitOver4GiB` (`1500L * 4L * 1024L * 1024L == 6_291_456_000L`, Review Focus #3)
- `testResumeSkipsCompletedChunksAndCompletesAtomically`
- `testCollisionRenamingAppendsNumberedSuffix`
- `testCleanupStaleDeletesOnlyExpiredParts`

- [ ] **Step 5: Commit Task 5**

Commit all `android/` scaffolding, core files, and tests.

---

### Task 6: Android LAN Discovery, Embedded TLS HTTP Server & Concurrent Chunk Client (Kotlin)

**Files:**
- Create: `android/app/src/main/java/com/localtransfer/net/LanDiscovery.kt`
- Create: `android/app/src/main/java/com/localtransfer/net/LanHttpServer.kt`
- Create: `android/app/src/main/java/com/localtransfer/net/LanHttpClient.kt`
- Create: `android/app/src/main/java/com/localtransfer/storage/ConfigRepository.kt`
- Create: `android/app/src/test/java/com/localtransfer/LanE2eTest.kt`

**Interfaces:**
- Consumes: Task 5 (`Protocol`, `TlsIdentity`, `TransferStore`)
- Produces:
  - `ConfigRepository`: JSON persistence of `device_id`, `alias`, `port` (`53327`), `save_dir`, `auto_accept`, `clipboard_sync_enabled`, `default_target_device_id`, `trusted_peers` + `resolveDefaultTarget(onlineIds)`.
  - `LanDiscovery`: UDP `53327` beacon/listener + peer expiry + manual IP add.
  - `LanHttpServer`: Coroutine `SSLServerSocket` HTTP/1.1 server implementing all 6 `/api/v1/*` routes with peer certificate fingerprint verification.
  - `LanHttpClient`: OkHttp 4 pinned-TLS client (`pair`, `sendFile` with 3-way concurrent 4 MiB chunks + pause/cancel/resume, `sendClipboard`).

- [ ] **Step 1: Implement `ConfigRepository.kt` and `LanDiscovery.kt`**

`ConfigRepository` saves settings atomically to `config.json` in app private dir; default save path `/storage/emulated/0/Download/LocalTransfer`. `LanDiscovery` uses `DatagramSocket` with `reuseAddress = true`, `broadcast = true`, 3s beacon interval, 12s expiry.

- [ ] **Step 2: Implement `LanHttpServer.kt`**

Lightweight coroutine-based `SSLServerSocket` HTTP/1.1 handler:
- Parses request line, headers (case-insensitive), exact `Content-Length` body streaming (no double buffering of 4 MiB chunks).
- Extracts peer client certificate SHA-256 fingerprint from `SSLSocket.session.peerCertificates[0]`.
- Enforces trust check (`403 Forbidden`) on `/api/v1/transfers/*` and `/api/v1/clipboard` for any non-trusted fingerprint.
- Enforces `Content-Length <= 20 MiB` (`413 Payload Too Large`) on `/api/v1/clipboard`.
- Routes all 6 endpoints cleanly to pairing state, `TransferStore`, and clipboard callback; invokes `onFileCompleted(File)` hook so `TransferForegroundService` calls `MediaScannerConnection.scanFile()` and posts notification.

- [ ] **Step 3: Implement `LanHttpClient.kt`**

Uses `TlsIdentity.createPinnedOkHttpClient` to implement `pair`, `sendFile` (computes quick fingerprint + `transfer_id`, calls `init`, uploads remaining chunks with `Semaphore(3)`, supports pause/cancel, calls `complete` with whole-file SHA-256), and `sendClipboard`.

- [ ] **Step 4: Write JVM end-to-end loopback tests `LanE2eTest.kt`**

Mirror Task 3 Rust e2e tests on `127.0.0.1:0`:
- `testUntrustedPeerRejectedWith403` (Review Focus #5)
- `testPairingThenResumableTransferAfterMidwayCancel`
- `testClipboardOver20MiBRejectedWith413` (Review Focus #4)
- `testClipboardTextDeliveredToTrustedPeer`

- [ ] **Step 5: Commit Task 6**

Commit `ConfigRepository.kt`, `LanDiscovery.kt`, `LanHttpServer.kt`, `LanHttpClient.kt`, and `LanE2eTest.kt`.

---

### Task 7: Android Foreground Service, Clipboard Sync, Share Sheet & Material3 UI (Kotlin)

**Files:**
- Create: `android/app/src/main/AndroidManifest.xml`
- Create: `android/app/src/main/java/com/localtransfer/LocalTransferApp.kt`
- Create: `android/app/src/main/java/com/localtransfer/clipboard/ClipboardSyncManager.kt`
- Create: `android/app/src/main/java/com/localtransfer/service/TransferForegroundService.kt`
- Create: `android/app/src/main/java/com/localtransfer/ui/ClipboardPushActivity.kt`
- Create: `android/app/src/main/java/com/localtransfer/ui/ClipboardTileService.kt`
- Create: `android/app/src/main/java/com/localtransfer/ui/ShareReceiverActivity.kt`
- Create: `android/app/src/main/java/com/localtransfer/ui/MainActivity.kt`
- Create: `android/app/src/main/res/values/strings.xml`
- Create: `android/app/src/test/java/com/localtransfer/ClipboardAntiLoopTest.kt`

**Interfaces:**
- Consumes: Task 5 & Task 6
- Produces:
  - Complete installable Android APK supporting `MANAGE_EXTERNAL_STORAGE` onboarding, persistent Foreground Service auto-receive, `MediaScannerConnection` indexing, System Share Sheet (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`), notification & Quick Settings Tile clipboard push, and Material3 main UI.

- [ ] **Step 1: Implement `ClipboardSyncManager.kt` with anti-loop JVM test**

Pure-Kotlin `AntiLoopGuard(windowMs = 2000L)` matching Rust behavior; `applyRemoteClipboard` attempts `ClipboardManager.setPrimaryClip` (text or FileProvider-backed PNG) and posts a lightweight notification with a 1-tap "复制" action fallback for strict Chinese OEM ROMs. `readAndPushClipboard` reads current text/image (enforcing `<= 20 MiB`) and pushes to online trusted peers.
Add unit test `ClipboardAntiLoopTest.kt` asserting identical hash within 2s is suppressed and different hash is forwarded (Review Focus #4).

- [ ] **Step 2: Implement `LocalTransferApp.kt` and `TransferForegroundService.kt`**

`LocalTransferApp` holds singleton app container (config, TLS identity, discovery, server, client, transfer queue `StateFlow`).
`TransferForegroundService` (`foregroundServiceType="dataSync"`): starts `LanDiscovery` + `LanHttpServer`, runs 7-day `cleanupStale` on start, displays persistent low-priority notification with actions `[发送剪贴板]` (launches `ClipboardPushActivity`) and `[停止服务]`, triggers `MediaScannerConnection.scanFile()` + completion notification on every auto-received file.

- [ ] **Step 3: Implement `ClipboardPushActivity.kt`, `ClipboardTileService.kt`, and `ShareReceiverActivity.kt`**

- `ClipboardPushActivity`: transparent (`Theme.Translucent.NoTitleBar`) activity that waits for `onWindowFocusChanged(true)`, reads system clipboard via `ClipboardSyncManager.readAndPushClipboard`, shows a brief toast, and calls `finish()` in < 100ms.
- `ClipboardTileService`: Android Quick Settings Tile launching `ClipboardPushActivity` via `startActivityAndCollapse`.
- `ShareReceiverActivity`: handles `ACTION_SEND` (text or single file/image URI) and `ACTION_SEND_MULTIPLE` (multiple URIs) — resolves URI filename/size via `ContentResolver` and hands directly to default online PC (or shows 1-tap peer picker if >1 online).

- [ ] **Step 4: Implement `MainActivity.kt`, `AndroidManifest.xml`, and `strings.xml`**

Jetpack Compose Material3 screen matching Section 5.6 mockup:
- Permission banner when `!Environment.isExternalStorageManager()` with 1-tap button opening `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`, plus battery-optimization whitelist helper button and `POST_NOTIFICATIONS` request on Android 13+.
- Foreground service status indicator, paired PC online status, `[发送文件]` (`OpenMultipleDocuments`), `[发送剪贴板]`, `[配对电脑]` (6-digit PIN + manual IP dialog).
- Transfer queue & history with live speed, progress bar, `[暂停]` / `[续传]` / `[取消]`.
- Settings sheet: custom save directory path, port (`53327`), auto-accept toggle, clipboard sync toggle.

- [ ] **Step 5: Commit Task 7**

Commit all remaining `android/` files.

---

### Task 8: GitHub Public Repo Push, Local OpenSSL Keystore Setup & End-to-End CI Build Verification

**Files:**
- Modify (if CI surfaces any compile/test issue): affected `desktop/` or `android/` files

**Interfaces:**
- Consumes: Tasks 1–7 + user's public GitHub repository URL
- Produces:
  - Passing `build-windows.yml` run producing `LocalTransfer-Windows-portable.zip` (with `localtransfer.exe` + `config.json`) & NSIS installer.
  - Passing `build-android.yml` run producing signed `LocalTransfer-Android.apk`.

- [ ] **Step 1: Generate Android PKCS12 keystore locally with Git's `openssl.exe` (zero JDK, never committed)**

Generate `localtransfer-release.p12` outside git tracking (ignored by `*.p12`), output Base64 + random password for the user to add into GitHub Repository Settings → Secrets (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`).

- [ ] **Step 2: Push branch to the user's public GitHub repository**

Add remote `origin` (provided by user) and push `main` (`git push -u origin main`), which automatically triggers `build-windows.yml` and `build-android.yml`.

- [ ] **Step 3: Verify `build-windows.yml` and `build-android.yml` pass in GitHub Actions**

Verify both workflows pass:
- Windows workflow passes all Rust unit + loopback integration tests (including golden fixtures and all 5 Review Focus tests) and uploads `LocalTransfer-Windows-portable.zip`.
- Android workflow passes all Kotlin JVM unit + loopback integration tests (including golden fixtures and all 5 Review Focus tests) and uploads signed `LocalTransfer-Android.apk`.

- [ ] **Step 4: Live Windows ↔ Android smoke test & memory check**

User downloads both artifacts, runs `localtransfer.exe` in portable mode, installs `LocalTransfer-Android.apk`, pairs via 6-digit PIN, verifies:
1. Tray-only idle RAM of `localtransfer.exe` is ~10–20 MB (and returns to ~10–20 MB after closing the compact window).
2. Auto-receive works without confirmation dialog on both Windows and Android.
3. Mid-transfer Wi-Fi toggle / pause resumes a large file seamlessly with intact hash.
4. Clipboard text/image sync works cleanly with no echo loop.
