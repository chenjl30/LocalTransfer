pub mod client;
pub mod clipboard;
pub mod config;
pub mod discovery;
pub mod protocol;
pub mod server;
pub mod tls;
pub mod transfer_store;
pub mod windows_shell;

use crate::client::{ClientError, LanClient, SendProgress, TransferControl};
use crate::clipboard::{
    apply_remote_clipboard, read_system_clipboard, set_system_clipboard_text,
    start_clipboard_watcher, AntiLoopGuard, ClipboardPayload, ANTI_LOOP_WINDOW_MS,
};
use crate::config::{AppConfig, ConfigManager, TargetResolution, TrustedPeer};
use crate::discovery::{unix_now_ms, DiscoveredPeer, DiscoveryService};
use crate::protocol::{
    ClipboardEvent, DiscoveryBeacon, PairRequest, TransferDirection, TransferRecord, TransferState,
    DEFAULT_PORT, PROTOCOL_VERSION, STALE_PART_MAX_AGE_SECS,
};
use crate::server::{start_https_server, RunningServer, ServerEvent, ServerState, PAIR_PIN_TTL_SECS};
use crate::tls::TlsIdentity;
use crate::transfer_store::{compute_quick_fingerprint, compute_transfer_id, TransferStore};
use crate::windows_shell::{
    ensure_windows_notification_registration, is_context_menu_enabled, open_directory,
    open_file_location, parse_send_args, set_context_menu_enabled, show_clickable_windows_toast,
};
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};
use tauri::menu::{CheckMenuItem, CheckMenuItemBuilder, MenuBuilder, MenuItemBuilder};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, RunEvent, WebviewUrl, WebviewWindowBuilder, Wry};
use tauri_plugin_dialog::DialogExt;
use tauri_plugin_global_shortcut::{Code, GlobalShortcutExt, Modifiers, Shortcut, ShortcutState};
use tauri_plugin_notification::NotificationExt;
use walkdir::WalkDir;

const MAX_CLIPBOARD_HISTORY: usize = 20;
const MAX_TRANSFER_HISTORY: usize = 100;
const MAX_CONCURRENT_FILE_SENDS: usize = 2;
const CLIPBOARD_DEBOUNCE_MS: u64 = 120;
const PROGRESS_EMIT_INTERVAL_MS: u64 = 120;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PinInfo {
    pub pin: String,
    pub expires_in_secs: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ClipboardHistoryItem {
    pub id: String,
    pub direction: String,
    pub peer_alias: String,
    pub content_type: String,
    pub preview: String,
    pub text_content: Option<String>,
    pub timestamp_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppStateSnapshot {
    pub config: AppConfig,
    pub online_peers: Vec<DiscoveredPeer>,
    pub transfers: Vec<TransferRecord>,
    pub clipboard_history: Vec<ClipboardHistoryItem>,
    pub context_menu_enabled: bool,
    pub local_ips: Vec<String>,
    pub active_pin: Option<PinInfo>,
    pub pending_send_paths: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct PeerClipboardPatch {
    pub device_id: String,
    pub enabled: bool,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct SettingsPatch {
    pub alias: Option<String>,
    pub save_dir: Option<String>,
    pub port: Option<u16>,
    pub auto_accept: Option<bool>,
    pub notify_on_receive: Option<bool>,
    pub clipboard_sync_enabled: Option<bool>,
    /// Empty string clears the default target; non-empty sets the default target device ID.
    pub default_target_device_id: Option<String>,
    pub context_menu_enabled: Option<bool>,
    pub peer_clipboard_sync: Option<PeerClipboardPatch>,
    pub remove_peer_id: Option<String>,
}

#[derive(Debug, Clone)]
struct SendSourceInfo {
    file_path: PathBuf,
    relative_path: String,
    peer_device_id: String,
    file_name: String,
    file_size: u64,
}

#[derive(Debug, Clone)]
struct SpeedSample {
    last_time: Instant,
    last_bytes: u64,
    last_emit: Instant,
    smoothed_bps: u64,
}

pub struct AppState {
    config: Arc<RwLock<ConfigManager>>,
    identity: Arc<TlsIdentity>,
    store: Arc<TransferStore>,
    server_state: Arc<ServerState>,
    discovery: Arc<Mutex<Option<DiscoveryService>>>,
    running_server: Arc<Mutex<Option<RunningServer>>>,
    client: Arc<LanClient>,
    anti_loop: Arc<Mutex<AntiLoopGuard>>,
    last_pushed_clip_hash: Arc<Mutex<Option<String>>>,
    clipboard_debounce_gen: Arc<AtomicU64>,
    transfers: Arc<RwLock<HashMap<String, TransferRecord>>>,
    speed_samples: Arc<Mutex<HashMap<String, SpeedSample>>>,
    transfer_controls: Arc<Mutex<HashMap<String, Arc<TransferControl>>>>,
    file_send_semaphore: Arc<tokio::sync::Semaphore>,
    send_sources: Arc<Mutex<HashMap<String, SendSourceInfo>>>,
    clipboard_history: Arc<Mutex<VecDeque<ClipboardHistoryItem>>>,
    pending_send_paths: Arc<Mutex<Vec<String>>>,
    tray_clip_toggle: Mutex<Option<CheckMenuItem<Wry>>>,
}

impl AppState {
    fn snapshot(&self) -> AppStateSnapshot {
        let config = {
            let guard = self.config.read().expect("config lock poisoned");
            guard.config().clone()
        };

        let online_peers = {
            let guard = self.discovery.lock().expect("discovery lock poisoned");
            guard
                .as_ref()
                .map(|svc| svc.online_peers())
                .unwrap_or_default()
        };

        let mut transfers: Vec<TransferRecord> = {
            let guard = self.transfers.read().expect("transfers lock poisoned");
            guard.values().cloned().collect()
        };
        transfers.sort_by(|a, b| {
            b.updated_at_ms
                .cmp(&a.updated_at_ms)
                .then_with(|| a.transfer_id.cmp(&b.transfer_id))
        });

        let clipboard_history: Vec<ClipboardHistoryItem> = {
            let guard = self
                .clipboard_history
                .lock()
                .expect("clipboard_history lock poisoned");
            guard.iter().cloned().collect()
        };

        let active_pin = self.server_state.active_pin().map(|active| {
            let remaining = active
                .expires_at
                .saturating_duration_since(Instant::now())
                .as_secs();
            PinInfo {
                pin: active.pin,
                expires_in_secs: remaining,
            }
        });

        let pending_send_paths = {
            let guard = self
                .pending_send_paths
                .lock()
                .expect("pending_send_paths lock poisoned");
            guard.clone()
        };

        AppStateSnapshot {
            config,
            online_peers,
            transfers,
            clipboard_history,
            context_menu_enabled: is_context_menu_enabled(),
            local_ips: detect_local_ipv4s(),
            active_pin,
            pending_send_paths,
        }
    }

    fn push_clipboard_history(&self, item: ClipboardHistoryItem) {
        let mut history = self
            .clipboard_history
            .lock()
            .expect("clipboard_history lock poisoned");
        history.push_front(item);
        while history.len() > MAX_CLIPBOARD_HISTORY {
            history.pop_back();
        }
    }

    fn trim_transfers_if_needed(&self) {
        let mut map = self.transfers.write().expect("transfers lock poisoned");
        if map.len() <= MAX_TRANSFER_HISTORY {
            return;
        }
        let mut finished: Vec<(String, u64)> = map
            .iter()
            .filter(|(_, rec)| {
                matches!(
                    rec.state,
                    TransferState::Completed | TransferState::Failed | TransferState::Interrupted
                )
            })
            .map(|(id, rec)| (id.clone(), rec.updated_at_ms))
            .collect();
        finished.sort_by_key(|(_, ts)| *ts);
        let excess = map.len().saturating_sub(MAX_TRANSFER_HISTORY);
        for (id, _) in finished.into_iter().take(excess) {
            map.remove(&id);
        }
    }

    fn update_speed_and_should_emit(
        &self,
        transfer_id: &str,
        bytes_now: u64,
        force_emit: bool,
    ) -> (u64, bool) {
        let now = Instant::now();
        let mut samples = self
            .speed_samples
            .lock()
            .expect("speed_samples lock poisoned");

        let entry = samples
            .entry(transfer_id.to_string())
            .or_insert_with(|| SpeedSample {
                last_time: now,
                last_bytes: bytes_now,
                last_emit: now
                    .checked_sub(Duration::from_millis(PROGRESS_EMIT_INTERVAL_MS))
                    .unwrap_or(now),
                smoothed_bps: 0,
            });

        let dt = now.saturating_duration_since(entry.last_time);
        if dt >= Duration::from_millis(150) {
            let delta = bytes_now.saturating_sub(entry.last_bytes);
            let instant_bps = ((delta as f64) / dt.as_secs_f64()).round() as u64;
            entry.smoothed_bps = if entry.smoothed_bps == 0 {
                instant_bps
            } else {
                ((entry.smoothed_bps as f64) * 0.6 + (instant_bps as f64) * 0.4).round() as u64
            };
            entry.last_time = now;
            entry.last_bytes = bytes_now;
        }

        let should_emit = force_emit
            || now.saturating_duration_since(entry.last_emit)
                >= Duration::from_millis(PROGRESS_EMIT_INTERVAL_MS);
        if should_emit {
            entry.last_emit = now;
        }

        (entry.smoothed_bps, should_emit)
    }

    fn clear_speed_sample(&self, transfer_id: &str) {
        let mut samples = self
            .speed_samples
            .lock()
            .expect("speed_samples lock poisoned");
        samples.remove(transfer_id);
    }

    fn sync_tray_clipboard_checked(&self, enabled: bool) {
        let guard = self
            .tray_clip_toggle
            .lock()
            .expect("tray_clip_toggle lock poisoned");
        if let Some(ref item) = *guard {
            let _ = item.set_checked(enabled);
        }
    }

    fn clear_last_pushed_clip_hash(&self) {
        let mut last_hash = self
            .last_pushed_clip_hash
            .lock()
            .expect("last_pushed_clip_hash lock poisoned");
        *last_hash = None;
    }
}

pub fn open_or_focus_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
        return;
    }

    let builder = WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))
        .title("LocalTransfer")
        .inner_size(460.0, 660.0)
        .min_inner_size(400.0, 520.0)
        .resizable(true);

    if let Err(err) = builder.build() {
        eprintln!("LocalTransfer: failed to create main window: {err}");
    }
}

fn emit_if_window_open<S: Serialize + Clone>(app: &AppHandle, event: &str, payload: S) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.emit(event, payload);
    }
}

fn format_file_size(bytes: u64) -> String {
    const KB: f64 = 1024.0;
    const MB: f64 = KB * 1024.0;
    const GB: f64 = MB * 1024.0;
    let b = bytes as f64;
    if b >= GB {
        format!("{:.2} GB", b / GB)
    } else if b >= MB {
        format!("{:.1} MB", b / MB)
    } else if b >= KB {
        format!("{:.1} KB", b / KB)
    } else {
        format!("{bytes} B")
    }
}

fn notify_user(app: &AppHandle, title: &str, body: &str) {
    if let Err(err) = app.notification().builder().title(title).body(body).show() {
        eprintln!("LocalTransfer: failed to show notification ({title}): {err}");
    }
}

fn notify_user_with_path(app: &AppHandle, title: &str, lines: &[&str], open_path: Option<PathBuf>) {
    #[cfg(windows)]
    {
        match show_clickable_windows_toast(&app.config().identifier, title, lines, open_path) {
            Ok(()) => return,
            Err(err) => {
                eprintln!(
                    "LocalTransfer: WinRT clickable toast failed ({err}), falling back to plugin notification"
                );
            }
        }
    }

    #[cfg(not(windows))]
    let _ = open_path;

    let body = lines.join("\n");
    notify_user(app, title, &body);
}

fn resolve_config_dir(app: &AppHandle) -> PathBuf {
    if let Ok(exe) = std::env::current_exe() {
        if let Some(exe_dir) = exe.parent() {
            if exe_dir.join("config.json").exists() {
                return exe_dir.to_path_buf();
            }
        }
    }

    if let Ok(dir) = app.path().app_config_dir() {
        return dir;
    }

    if let Ok(appdata) = std::env::var("APPDATA") {
        if !appdata.trim().is_empty() {
            return PathBuf::from(appdata).join("LocalTransfer");
        }
    }

    PathBuf::from("LocalTransferData")
}

fn detect_local_ipv4s() -> Vec<String> {
    let probes = [
        "8.8.8.8:80",
        "192.168.1.1:80",
        "10.0.0.1:80",
        "172.16.0.1:80",
    ];
    let mut seen = HashSet::new();
    let mut ips = Vec::new();

    for probe in probes {
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
            if sock.connect(probe).is_ok() {
                if let Ok(local_addr) = sock.local_addr() {
                    if let IpAddr::V4(v4) = local_addr.ip() {
                        if !v4.is_loopback() && !v4.is_unspecified() && seen.insert(v4) {
                            ips.push(v4.to_string());
                        }
                    }
                }
            }
        }
    }

    if ips.is_empty() {
        ips.push("127.0.0.1".to_string());
    }
    ips
}

fn resolve_peer_endpoint(
    state: &AppState,
    target_device_id: Option<&str>,
) -> Result<(TrustedPeer, SocketAddr), TargetResolutionError> {
    let online_peers = {
        let guard = state.discovery.lock().expect("discovery lock poisoned");
        guard
            .as_ref()
            .map(|svc| svc.online_peers())
            .unwrap_or_default()
    };

    let cfg_guard = state.config.read().expect("config lock poisoned");

    let resolved_id = if let Some(explicit_id) = target_device_id {
        explicit_id.to_string()
    } else {
        let online_ids: Vec<String> = online_peers.iter().map(|p| p.device_id.clone()).collect();
        match cfg_guard.resolve_default_target(&online_ids) {
            TargetResolution::Target(id) => id,
            TargetResolution::Ambiguous(ids) => return Err(TargetResolutionError::Ambiguous(ids)),
            TargetResolution::NoOnlinePeer => {
                // Fallback: if there is a default (or single) trusted peer with a saved last_ip, try it directly
                let fallback_peer = cfg_guard
                    .config()
                    .default_target_device_id
                    .as_ref()
                    .and_then(|def_id| {
                        cfg_guard
                            .config()
                            .trusted_peers
                            .iter()
                            .find(|p| p.device_id == *def_id && p.last_ip.is_some())
                    })
                    .or_else(|| {
                        if cfg_guard.config().trusted_peers.len() == 1
                            && cfg_guard.config().trusted_peers[0].last_ip.is_some()
                        {
                            Some(&cfg_guard.config().trusted_peers[0])
                        } else {
                            None
                        }
                    });

                match fallback_peer {
                    Some(peer) => peer.device_id.clone(),
                    None => return Err(TargetResolutionError::NoOnlinePeer),
                }
            }
        }
    };

    let trusted = cfg_guard
        .config()
        .trusted_peers
        .iter()
        .find(|p| p.device_id == resolved_id)
        .cloned()
        .ok_or_else(|| TargetResolutionError::NotTrusted(resolved_id.clone()))?;

    let addr = if let Some(online) = online_peers.iter().find(|p| p.device_id == trusted.device_id)
    {
        SocketAddr::new(online.ip, online.tcp_port)
    } else if let Some(ref ip_str) = trusted.last_ip {
        let ip: IpAddr = ip_str
            .parse()
            .map_err(|_| TargetResolutionError::NoEndpoint(trusted.alias.clone()))?;
        SocketAddr::new(ip, trusted.last_port.unwrap_or(DEFAULT_PORT))
    } else {
        return Err(TargetResolutionError::NoEndpoint(trusted.alias.clone()));
    };

    Ok((trusted, addr))
}

enum TargetResolutionError {
    Ambiguous(Vec<String>),
    NoOnlinePeer,
    NotTrusted(String),
    NoEndpoint(String),
}

fn expand_paths_to_files(paths: Vec<PathBuf>) -> Result<Vec<(PathBuf, String, String, u64)>, String> {
    let mut result = Vec::new();

    for path in paths {
        let meta = std::fs::metadata(&path)
            .map_err(|e| format!("无法访问路径 {}: {e}", path.display()))?;

        if meta.is_file() {
            let file_name = path
                .file_name()
                .and_then(|n| n.to_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| format!("无效文件名: {}", path.display()))?
                .to_string();
            result.push((path, file_name.clone(), file_name, meta.len()));
        } else if meta.is_dir() {
            let root_name = path
                .file_name()
                .and_then(|n| n.to_str())
                .filter(|s| !s.is_empty())
                .ok_or_else(|| format!("无效目录名: {}", path.display()))?
                .to_string();

            for entry in WalkDir::new(&path).follow_links(false).sort_by_file_name() {
                let entry = entry.map_err(|e| format!("遍历目录失败: {e}"))?;
                if entry.file_type().is_file() {
                    let rel = entry
                        .path()
                        .strip_prefix(&path)
                        .map_err(|e| format!("计算相对路径失败: {e}"))?;
                    let mut parts = vec![root_name.clone()];
                    for comp in rel.components() {
                        parts.push(comp.as_os_str().to_string_lossy().into_owned());
                    }
                    let file_name = entry
                        .file_name()
                        .to_str()
                        .unwrap_or("file")
                        .to_string();
                    let file_size = entry.metadata().map(|m| m.len()).unwrap_or(0);
                    result.push((
                        entry.path().to_path_buf(),
                        parts.join("/"),
                        file_name,
                        file_size,
                    ));
                }
            }
        }
    }

    if result.is_empty() {
        return Err("未找到可发送的文件".to_string());
    }

    Ok(result)
}

fn spawn_file_send_task(
    app: AppHandle,
    peer: TrustedPeer,
    addr: SocketAddr,
    transfer_id: String,
    file_path: PathBuf,
    relative_path: String,
    file_name: String,
    file_size: u64,
    control: Arc<TransferControl>,
    notify_on_done: bool,
) {
    tauri::async_runtime::spawn(async move {
        let state = Arc::clone(app.state::<Arc<AppState>>().inner());
        let client = Arc::clone(&state.client);
        let app_for_progress = app.clone();
        let peer_id_for_progress = peer.device_id.clone();
        let peer_alias_for_progress = peer.alias.clone();
        let rel_for_progress = relative_path.clone();

        let on_progress = Arc::new(move |progress: SendProgress| {
            let state = app_for_progress.state::<Arc<AppState>>();
            let force_emit = progress.state != TransferState::Active;
            let (speed, should_emit) = state.update_speed_and_should_emit(
                &progress.transfer_id,
                progress.bytes_sent,
                force_emit,
            );
            let final_speed = if progress.state == TransferState::Active {
                speed
            } else {
                0
            };

            let updated_record = {
                let mut map = state.transfers.write().expect("transfers lock poisoned");
                let entry = map
                    .entry(progress.transfer_id.clone())
                    .or_insert_with(|| TransferRecord {
                        transfer_id: progress.transfer_id.clone(),
                        direction: TransferDirection::Send,
                        peer_device_id: peer_id_for_progress.clone(),
                        peer_alias: peer_alias_for_progress.clone(),
                        file_name: progress.file_name.clone(),
                        relative_path: rel_for_progress.clone(),
                        file_size: progress.total_bytes,
                        transferred_bytes: 0,
                        speed_bytes_per_sec: 0,
                        state: TransferState::Active,
                        saved_path: None,
                        error: None,
                        updated_at_ms: unix_now_ms(),
                    });
                entry.transferred_bytes = progress.bytes_sent;
                entry.file_size = progress.total_bytes;
                entry.speed_bytes_per_sec = final_speed;
                entry.state = progress.state;
                entry.updated_at_ms = unix_now_ms();
                entry.clone()
            };

            if should_emit {
                emit_if_window_open(&app_for_progress, "transfers-updated", updated_record);
            }
        });

        let send_result = if control.is_cancelled() {
            Err(ClientError::Cancelled)
        } else {
            match Arc::clone(&state.file_send_semaphore).acquire_owned().await {
                Ok(_permit) => {
                    if control.is_cancelled() {
                        Err(ClientError::Cancelled)
                    } else {
                        client
                            .send_file(
                                addr,
                                &peer.cert_fingerprint,
                                &file_path,
                                &relative_path,
                                Arc::clone(&control),
                                on_progress,
                            )
                            .await
                    }
                }
                Err(_) => Err(ClientError::Cancelled),
            }
        };

        {
            let mut controls = state
                .transfer_controls
                .lock()
                .expect("transfer_controls lock poisoned");
            controls.remove(&transfer_id);
        }
        state.clear_speed_sample(&transfer_id);

        let final_record = {
            let mut map = state.transfers.write().expect("transfers lock poisoned");
            let entry = map
                .entry(transfer_id.clone())
                .or_insert_with(|| TransferRecord {
                    transfer_id: transfer_id.clone(),
                    direction: TransferDirection::Send,
                    peer_device_id: peer.device_id.clone(),
                    peer_alias: peer.alias.clone(),
                    file_name: file_name.clone(),
                    relative_path: relative_path.clone(),
                    file_size,
                    transferred_bytes: 0,
                    speed_bytes_per_sec: 0,
                    state: TransferState::Queued,
                    saved_path: None,
                    error: None,
                    updated_at_ms: unix_now_ms(),
                });

            match &send_result {
                Ok(_) => {
                    entry.state = TransferState::Completed;
                    entry.transferred_bytes = file_size;
                    entry.speed_bytes_per_sec = 0;
                    entry.error = None;
                }
                Err(ClientError::Cancelled) => {
                    entry.state = TransferState::Interrupted;
                    entry.speed_bytes_per_sec = 0;
                    entry.error = Some("已取消".to_string());
                }
                Err(err) => {
                    entry.state = TransferState::Failed;
                    entry.speed_bytes_per_sec = 0;
                    entry.error = Some(err.to_string());
                }
            }
            entry.updated_at_ms = unix_now_ms();
            entry.clone()
        };

        state.trim_transfers_if_needed();
        emit_if_window_open(&app, "transfers-updated", final_record);

        let window_closed = app.get_webview_window("main").is_none();
        if notify_on_done || window_closed {
            match send_result {
                Ok(_) => notify_user(
                    &app,
                    "发送完成",
                    &format!("已发送 {file_name} 至 {}", peer.alias),
                ),
                Err(ClientError::Cancelled) => {}
                Err(err) => notify_user(
                    &app,
                    "发送失败",
                    &format!("{file_name} -> {}: {err}", peer.alias),
                ),
            }
        }
    });
}

async fn send_paths_internal(
    app: &AppHandle,
    state: &Arc<AppState>,
    raw_paths: Vec<String>,
    target_device_id: Option<String>,
    from_cli: bool,
) -> Result<Vec<String>, String> {
    if raw_paths.is_empty() {
        return Err("没有选择任何文件或文件夹".to_string());
    }

    let (peer, addr) = match resolve_peer_endpoint(state, target_device_id.as_deref()) {
        Ok(pair) => pair,
        Err(TargetResolutionError::Ambiguous(_)) => {
            if from_cli {
                {
                    let mut pending = state
                        .pending_send_paths
                        .lock()
                        .expect("pending_send_paths lock poisoned");
                    *pending = raw_paths;
                }
                open_or_focus_window(app);
                emit_if_window_open(app, "state-changed", ());
                return Ok(Vec::new());
            }
            return Err("存在多个在线受信设备，请先在顶部选择目标设备".to_string());
        }
        Err(TargetResolutionError::NoOnlinePeer) => {
            let msg = "当前没有在线的已配对设备".to_string();
            if from_cli {
                notify_user(app, "LocalTransfer 无法发送", &msg);
            }
            return Err(msg);
        }
        Err(TargetResolutionError::NotTrusted(id)) => {
            let msg = format!("目标设备未配对或不在信任列表中 ({id})");
            if from_cli {
                notify_user(app, "LocalTransfer 无法发送", &msg);
            }
            return Err(msg);
        }
        Err(TargetResolutionError::NoEndpoint(alias)) => {
            let msg = format!("设备 {alias} 当前离线且没有已知局域网地址");
            if from_cli {
                notify_user(app, "LocalTransfer 无法发送", &msg);
            }
            return Err(msg);
        }
    };

    let path_bufs: Vec<PathBuf> = raw_paths.into_iter().map(PathBuf::from).collect();
    let expanded = tokio::task::spawn_blocking(move || {
        let files = expand_paths_to_files(path_bufs)?;
        let mut prepared = Vec::with_capacity(files.len());
        for (file_path, rel_path, file_name, file_size) in files {
            let quick_fp = compute_quick_fingerprint(&file_path)
                .map_err(|e| format!("读取文件指纹失败 {}: {e}", file_path.display()))?;
            let transfer_id = compute_transfer_id(&file_name, file_size, &quick_fp);
            prepared.push((transfer_id, file_path, rel_path, file_name, file_size));
        }
        Ok::<_, String>(prepared)
    })
    .await
    .map_err(|e| format!("文件扫描任务失败: {e}"))??;

    let mut transfer_ids = Vec::with_capacity(expanded.len());

    for (transfer_id, file_path, relative_path, file_name, file_size) in expanded {
        let control = Arc::new(TransferControl::new());

        let record = TransferRecord {
            transfer_id: transfer_id.clone(),
            direction: TransferDirection::Send,
            peer_device_id: peer.device_id.clone(),
            peer_alias: peer.alias.clone(),
            file_name: file_name.clone(),
            relative_path: relative_path.clone(),
            file_size,
            transferred_bytes: 0,
            speed_bytes_per_sec: 0,
            state: TransferState::Queued,
            saved_path: None,
            error: None,
            updated_at_ms: unix_now_ms(),
        };

        {
            let mut map = state.transfers.write().expect("transfers lock poisoned");
            map.insert(transfer_id.clone(), record.clone());
        }
        {
            let mut controls = state
                .transfer_controls
                .lock()
                .expect("transfer_controls lock poisoned");
            controls.insert(transfer_id.clone(), Arc::clone(&control));
        }
        {
            let mut sources = state
                .send_sources
                .lock()
                .expect("send_sources lock poisoned");
            sources.insert(
                transfer_id.clone(),
                SendSourceInfo {
                    file_path: file_path.clone(),
                    relative_path: relative_path.clone(),
                    peer_device_id: peer.device_id.clone(),
                    file_name: file_name.clone(),
                    file_size,
                },
            );
        }

        emit_if_window_open(app, "transfers-updated", record);
        transfer_ids.push(transfer_id.clone());

        spawn_file_send_task(
            app.clone(),
            peer.clone(),
            addr,
            transfer_id,
            file_path,
            relative_path,
            file_name,
            file_size,
            control,
            from_cli,
        );
    }

    Ok(transfer_ids)
}

async fn push_clipboard_payload(
    app: &AppHandle,
    state: &Arc<AppState>,
    payload: ClipboardPayload,
    content_hash: String,
) -> Result<usize, String> {
    let (origin_device_id, targets) = {
        let online_peers = {
            let guard = state.discovery.lock().expect("discovery lock poisoned");
            guard
                .as_ref()
                .map(|svc| svc.online_peers())
                .unwrap_or_default()
        };

        let cfg_guard = state.config.read().expect("config lock poisoned");
        let cfg = cfg_guard.config();
        let mut peers_to_notify: Vec<(TrustedPeer, SocketAddr)> = Vec::new();
        for trusted in &cfg.trusted_peers {
            if !trusted.clipboard_sync {
                continue;
            }
            if let Some(online) = online_peers.iter().find(|p| p.device_id == trusted.device_id) {
                peers_to_notify.push((trusted.clone(), SocketAddr::new(online.ip, online.tcp_port)));
            }
        }
        (cfg.device_id.clone(), peers_to_notify)
    };

    if targets.is_empty() {
        return Ok(0);
    }

    let (content_type, raw_bytes, preview, text_content) = match payload {
        ClipboardPayload::Text(text) => {
            let preview = make_text_preview(&text);
            let bytes = text.as_bytes().to_vec();
            ("text/plain".to_string(), bytes, preview, Some(text))
        }
        ClipboardPayload::ImagePng(png) => {
            let kb = (png.len() as f64) / 1024.0;
            let preview = format!("[图片 PNG · {:.1} KB]", kb);
            ("image/png".to_string(), png, preview, None)
        }
    };

    let timestamp_ms = unix_now_ms();
    let event_id = uuid::Uuid::new_v4().to_string();
    let event = ClipboardEvent {
        event_id: event_id.clone(),
        origin_device_id,
        content_type: content_type.clone(),
        content_hash: content_hash.clone(),
        timestamp_ms,
        payload_base64: base64::engine::general_purpose::STANDARD.encode(&raw_bytes),
    };

    let mut sent_count = 0usize;
    let mut target_aliases = Vec::new();
    for (peer, addr) in targets {
        match state
            .client
            .send_clipboard(addr, &peer.cert_fingerprint, &event)
            .await
        {
            Ok(()) => {
                sent_count += 1;
                target_aliases.push(peer.alias);
            }
            Err(err) => {
                eprintln!(
                    "LocalTransfer: failed to push clipboard to {} ({addr}): {err}",
                    peer.alias
                );
            }
        }
    }

    if sent_count > 0 {
        {
            let mut last_hash = state
                .last_pushed_clip_hash
                .lock()
                .expect("last_pushed_clip_hash lock poisoned");
            *last_hash = Some(content_hash);
        }
        state.push_clipboard_history(ClipboardHistoryItem {
            id: event_id,
            direction: "send".to_string(),
            peer_alias: target_aliases.join(", "),
            content_type,
            preview,
            text_content,
            timestamp_ms,
        });
        emit_if_window_open(app, "state-changed", ());
    }

    Ok(sent_count)
}

fn make_text_preview(text: &str) -> String {
    let single_line: String = text
        .chars()
        .map(|c| if c == '\r' || c == '\n' { ' ' } else { c })
        .collect();
    let trimmed = single_line.trim();
    if trimmed.chars().count() > 80 {
        let mut s: String = trimmed.chars().take(80).collect();
        s.push('…');
        s
    } else {
        trimmed.to_string()
    }
}

fn handle_cli_invocation(app: &AppHandle, argv: &[String]) {
    let send_paths = parse_send_args(argv);
    if send_paths.is_empty() {
        open_or_focus_window(app);
        return;
    }

    let raw_paths: Vec<String> = send_paths
        .into_iter()
        .map(|p| p.to_string_lossy().into_owned())
        .collect();
    let app_clone = app.clone();
    tauri::async_runtime::spawn(async move {
        let state = Arc::clone(app_clone.state::<Arc<AppState>>().inner());
        let _ = send_paths_internal(&app_clone, &state, raw_paths, None, true).await;
    });
}

// ============================================================================
// Tauri v2 Commands
// ============================================================================

#[tauri::command]
fn get_state(state: tauri::State<'_, Arc<AppState>>) -> AppStateSnapshot {
    state.snapshot()
}

#[tauri::command]
fn generate_pair_pin(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
) -> PinInfo {
    let pin = state.server_state.generate_pair_pin();
    let info = PinInfo {
        pin,
        expires_in_secs: PAIR_PIN_TTL_SECS,
    };
    emit_if_window_open(&app, "state-changed", ());
    info
}

#[tauri::command]
async fn pair_with_peer(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
    ip: String,
    port: u16,
    pin: String,
) -> Result<TrustedPeer, String> {
    let ip_addr: IpAddr = ip
        .trim()
        .parse()
        .map_err(|_| format!("无效的 IP 地址: {ip}"))?;
    let target_port = if port == 0 { DEFAULT_PORT } else { port };
    let addr = SocketAddr::new(ip_addr, target_port);

    let req = {
        let cfg_guard = state.config.read().expect("config lock poisoned");
        let cfg = cfg_guard.config();
        PairRequest {
            device_id: cfg.device_id.clone(),
            alias: cfg.alias.clone(),
            platform: current_platform().to_string(),
            cert_fingerprint: state.identity.fingerprint.clone(),
            pin: pin.trim().to_string(),
        }
    };

    let resp = state
        .client
        .pair(addr, &req)
        .await
        .map_err(|e| format!("配对失败: {e}"))?;

    if !resp.accepted {
        return Err("对端拒绝了配对请求".to_string());
    }

    let trusted = TrustedPeer {
        device_id: resp.device_id.clone(),
        alias: resp.alias.clone(),
        platform: resp.platform.clone(),
        cert_fingerprint: resp.cert_fingerprint.to_ascii_lowercase(),
        clipboard_sync: true,
        last_ip: Some(ip_addr.to_string()),
        last_port: Some(target_port),
    };

    {
        let mut cfg_guard = state.config.write().expect("config lock poisoned");
        cfg_guard.upsert_trusted_peer(trusted.clone());
        cfg_guard
            .save()
            .map_err(|e| format!("保存配对信息失败: {e}"))?;
    }

    // Also add/refresh in DiscoveryService so peer is immediately reachable even if UDP broadcast is blocked
    {
        let disc_guard = state.discovery.lock().expect("discovery lock poisoned");
        if let Some(ref svc) = *disc_guard {
            svc.add_manual_peer(DiscoveredPeer {
                device_id: trusted.device_id.clone(),
                alias: trusted.alias.clone(),
                platform: trusted.platform.clone(),
                ip: ip_addr,
                tcp_port: target_port,
                cert_fingerprint: trusted.cert_fingerprint.clone(),
                last_seen_ms: unix_now_ms(),
                manual: true,
            });
        }
    }

    emit_if_window_open(&app, "state-changed", ());
    Ok(trusted)
}

#[tauri::command]
fn add_manual_peer(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
    ip: String,
    port: u16,
) -> Result<(), String> {
    let ip_addr: IpAddr = ip
        .trim()
        .parse()
        .map_err(|_| format!("无效的 IP 地址: {ip}"))?;
    let target_port = if port == 0 { DEFAULT_PORT } else { port };

    // If a trusted peer matches this IP, restore/refresh it with its real identity
    let maybe_trusted = {
        let mut cfg_guard = state.config.write().expect("config lock poisoned");
        let found = cfg_guard
            .config_mut()
            .trusted_peers
            .iter_mut()
            .find(|p| p.last_ip.as_deref() == Some(ip.trim()));
        if let Some(peer) = found {
            peer.last_port = Some(target_port);
            let cloned = peer.clone();
            let _ = cfg_guard.save();
            Some(cloned)
        } else {
            None
        }
    };

    let peer_entry = match maybe_trusted {
        Some(trusted) => DiscoveredPeer {
            device_id: trusted.device_id,
            alias: trusted.alias,
            platform: trusted.platform,
            ip: ip_addr,
            tcp_port: target_port,
            cert_fingerprint: trusted.cert_fingerprint,
            last_seen_ms: unix_now_ms(),
            manual: true,
        },
        None => DiscoveredPeer {
            device_id: format!("manual-{ip_addr}:{target_port}"),
            alias: format!("{ip_addr}:{target_port}"),
            platform: "manual".to_string(),
            ip: ip_addr,
            tcp_port: target_port,
            cert_fingerprint: String::new(),
            last_seen_ms: unix_now_ms(),
            manual: true,
        },
    };

    {
        let disc_guard = state.discovery.lock().expect("discovery lock poisoned");
        if let Some(ref svc) = *disc_guard {
            svc.add_manual_peer(peer_entry);
        }
    }

    emit_if_window_open(&app, "state-changed", ());
    Ok(())
}

#[tauri::command(rename_all = "snake_case")]
async fn send_paths(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
    paths: Vec<String>,
    target_device_id: Option<String>,
) -> Result<Vec<String>, String> {
    {
        let mut pending = state
            .pending_send_paths
            .lock()
            .expect("pending_send_paths lock poisoned");
        pending.clear();
    }
    let state_arc = Arc::clone(state.inner());
    send_paths_internal(&app, &state_arc, paths, target_device_id, false).await
}

#[tauri::command(rename_all = "snake_case")]
fn pause_transfer(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
    transfer_id: String,
) -> Result<(), String> {
    let control = {
        let controls = state
            .transfer_controls
            .lock()
            .expect("transfer_controls lock poisoned");
        controls.get(&transfer_id).cloned()
    };
    let Some(ctrl) = control else {
        return Err("未找到正在进行的传输任务".to_string());
    };
    ctrl.pause();

    let updated = {
        let mut map = state.transfers.write().expect("transfers lock poisoned");
        map.get_mut(&transfer_id).map(|rec| {
            rec.state = TransferState::Paused;
            rec.speed_bytes_per_sec = 0;
            rec.updated_at_ms = unix_now_ms();
            rec.clone()
        })
    };
    if let Some(rec) = updated {
        emit_if_window_open(&app, "transfers-updated", rec);
    }
    Ok(())
}

#[tauri::command(rename_all = "snake_case")]
fn resume_transfer(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
    transfer_id: String,
) -> Result<(), String> {
    // Case 1: Active paused transfer
    let active_control = {
        let controls = state
            .transfer_controls
            .lock()
            .expect("transfer_controls lock poisoned");
        controls.get(&transfer_id).cloned()
    };

    if let Some(ctrl) = active_control {
        if !ctrl.is_cancelled() {
            ctrl.resume();
            let updated = {
                let mut map = state.transfers.write().expect("transfers lock poisoned");
                map.get_mut(&transfer_id).map(|rec| {
                    rec.state = TransferState::Active;
                    rec.updated_at_ms = unix_now_ms();
                    rec.clone()
                })
            };
            if let Some(rec) = updated {
                emit_if_window_open(&app, "transfers-updated", rec);
            }
            return Ok(());
        }
    }

    // Case 2: Interrupted or Failed transfer with remembered source info -> re-launch resumable transfer
    let source_info = {
        let sources = state
            .send_sources
            .lock()
            .expect("send_sources lock poisoned");
        sources.get(&transfer_id).cloned()
    };

    let Some(src) = source_info else {
        return Err("无法续传该任务：缺少源文件信息".to_string());
    };

    let (peer, addr) = resolve_peer_endpoint(state.inner(), Some(&src.peer_device_id)).map_err(|_| {
        "目标设备当前不可达，请确认设备在线后重试".to_string()
    })?;

    let new_ctrl = Arc::new(TransferControl::new());
    {
        let mut controls = state
            .transfer_controls
            .lock()
            .expect("transfer_controls lock poisoned");
        controls.insert(transfer_id.clone(), Arc::clone(&new_ctrl));
    }

    let updated = {
        let mut map = state.transfers.write().expect("transfers lock poisoned");
        map.get_mut(&transfer_id).map(|rec| {
            rec.state = TransferState::Active;
            rec.error = None;
            rec.updated_at_ms = unix_now_ms();
            rec.clone()
        })
    };
    if let Some(rec) = updated {
        emit_if_window_open(&app, "transfers-updated", rec);
    }

    spawn_file_send_task(
        app,
        peer,
        addr,
        transfer_id,
        src.file_path,
        src.relative_path,
        src.file_name,
        src.file_size,
        new_ctrl,
        false,
    );

    Ok(())
}

#[tauri::command(rename_all = "snake_case")]
fn cancel_transfer(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
    transfer_id: String,
) -> Result<(), String> {
    let control = {
        let controls = state
            .transfer_controls
            .lock()
            .expect("transfer_controls lock poisoned");
        controls.get(&transfer_id).cloned()
    };

    if let Some(ctrl) = control {
        ctrl.cancel();
    }

    let updated = {
        let mut map = state.transfers.write().expect("transfers lock poisoned");
        map.get_mut(&transfer_id).map(|rec| {
            rec.state = TransferState::Interrupted;
            rec.speed_bytes_per_sec = 0;
            rec.error = Some("已取消".to_string());
            rec.updated_at_ms = unix_now_ms();
            rec.clone()
        })
    };
    if let Some(rec) = updated {
        emit_if_window_open(&app, "transfers-updated", rec);
    }
    Ok(())
}

#[tauri::command]
async fn push_clipboard_now(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
) -> Result<usize, String> {
    let read_res = tokio::task::spawn_blocking(read_system_clipboard)
        .await
        .map_err(|e| format!("读取剪贴板任务失败: {e}"))?
        .map_err(|e| format!("读取剪贴板失败: {e}"))?;

    let Some((payload, content_hash)) = read_res else {
        return Err("当前剪贴板为空或不含支持的文本/图片".to_string());
    };

    let state_arc = Arc::clone(state.inner());
    push_clipboard_payload(&app, &state_arc, payload, content_hash).await
}

#[tauri::command]
fn update_settings(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
    patch: SettingsPatch,
) -> Result<AppConfig, String> {
    if let Some(enabled) = patch.context_menu_enabled {
        let exe_path =
            std::env::current_exe().map_err(|e| format!("获取当前程序路径失败: {e}"))?;
        set_context_menu_enabled(enabled, &exe_path)
            .map_err(|e| format!("更新右键菜单失败: {e}"))?;
    }

    let mut clip_enabled_changed: Option<bool> = None;
    let removed_peer_id = patch.remove_peer_id.clone();

    let updated_cfg = {
        let mut cfg_guard = state.config.write().expect("config lock poisoned");
        {
            let cfg = cfg_guard.config_mut();
            if let Some(alias) = patch.alias {
                let trimmed = alias.trim();
                if !trimmed.is_empty() {
                    cfg.alias = trimmed.to_string();
                }
            }
            if let Some(save_dir) = patch.save_dir {
                let trimmed = save_dir.trim();
                if !trimmed.is_empty() {
                    cfg.save_dir = PathBuf::from(trimmed);
                }
            }
            if let Some(port) = patch.port {
                if port >= 1024 {
                    cfg.port = port;
                }
            }
            if let Some(auto_accept) = patch.auto_accept {
                cfg.auto_accept = auto_accept;
            }
            if let Some(notify_on_receive) = patch.notify_on_receive {
                cfg.notify_on_receive = notify_on_receive;
            }
            if let Some(clip_enabled) = patch.clipboard_sync_enabled {
                cfg.clipboard_sync_enabled = clip_enabled;
                clip_enabled_changed = Some(clip_enabled);
            }
            if let Some(default_id) = patch.default_target_device_id {
                let trimmed = default_id.trim();
                cfg.default_target_device_id = if trimmed.is_empty() {
                    None
                } else {
                    Some(trimmed.to_string())
                };
            }
            if let Some(peer_patch) = patch.peer_clipboard_sync {
                if let Some(peer) = cfg
                    .trusted_peers
                    .iter_mut()
                    .find(|p| p.device_id == peer_patch.device_id)
                {
                    peer.clipboard_sync = peer_patch.enabled;
                }
            }
            if let Some(ref remove_id) = removed_peer_id {
                cfg.trusted_peers.retain(|p| p.device_id != *remove_id);
                if cfg.default_target_device_id.as_deref() == Some(remove_id.as_str()) {
                    cfg.default_target_device_id =
                        cfg.trusted_peers.first().map(|p| p.device_id.clone());
                }
            }
        }
        cfg_guard
            .save()
            .map_err(|e| format!("保存配置失败: {e}"))?;
        cfg_guard.config().clone()
    };

    if let Some(enabled) = clip_enabled_changed {
        state.sync_tray_clipboard_checked(enabled);
    }

    if let Some(ref remove_id) = removed_peer_id {
        let disc_guard = state.discovery.lock().expect("discovery lock poisoned");
        if let Some(ref svc) = *disc_guard {
            svc.remove_manual_peer(remove_id);
        }
    }

    emit_if_window_open(&app, "state-changed", ());
    Ok(updated_cfg)
}

#[tauri::command]
fn open_save_dir(state: tauri::State<'_, Arc<AppState>>) -> Result<(), String> {
    let dir = {
        let cfg_guard = state.config.read().expect("config lock poisoned");
        cfg_guard.config().save_dir.clone()
    };
    open_directory(&dir).map_err(|e| format!("打开目录失败: {e}"))
}

#[tauri::command(rename_all = "snake_case")]
fn open_directory_for_file(path: String) -> Result<(), String> {
    let target = Path::new(&path);
    open_file_location(target).map_err(|e| format!("打开目录失败: {e}"))
}

#[tauri::command]
async fn copy_text(
    state: tauri::State<'_, Arc<AppState>>,
    text: String,
) -> Result<(), String> {
    let guard = Arc::clone(&state.anti_loop);
    tokio::task::spawn_blocking(move || set_system_clipboard_text(&guard, &text))
        .await
        .map_err(|e| format!("写入剪贴板任务失败: {e}"))?
        .map_err(|e| format!("写入剪贴板失败: {e}"))?;
    state.clear_last_pushed_clip_hash();
    Ok(())
}

#[tauri::command]
fn test_notification(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
) -> Result<(), String> {
    if let Ok(exe_path) = std::env::current_exe() {
        let _ = ensure_windows_notification_registration(
            &app.config().identifier,
            "LocalTransfer",
            &exe_path,
        );
    }
    let save_dir = {
        let cfg_guard = state.config.read().expect("config lock poisoned");
        cfg_guard.config().save_dir.clone()
    };
    let lines = [
        "收到手机传输的文件后，将通过 Windows 通知提醒你。",
        "点击此通知可直接跳转到保存目录。",
    ];
    #[cfg(windows)]
    {
        if show_clickable_windows_toast(
            &app.config().identifier,
            "LocalTransfer 通知测试",
            &lines,
            Some(save_dir),
        )
        .is_ok()
        {
            return Ok(());
        }
    }
    app.notification()
        .builder()
        .title("LocalTransfer 通知测试")
        .body(&lines.join("\n"))
        .show()
        .map_err(|e| format!("发送系统通知失败: {e}"))
}

#[tauri::command]
async fn pick_files(app: AppHandle) -> Result<Vec<String>, String> {
    let (tx, rx) = tokio::sync::oneshot::channel();
    app.dialog().file().pick_files(move |files| {
        let paths = files
            .unwrap_or_default()
            .into_iter()
            .filter_map(|fp| fp.into_path().ok())
            .map(|p| p.to_string_lossy().into_owned())
            .collect::<Vec<String>>();
        let _ = tx.send(paths);
    });
    rx.await.map_err(|_| "文件选择已取消".to_string())
}

#[tauri::command]
async fn pick_folder(app: AppHandle) -> Result<Option<String>, String> {
    let (tx, rx) = tokio::sync::oneshot::channel();
    app.dialog().file().pick_folder(move |folder| {
        let path = folder
            .and_then(|fp| fp.into_path().ok())
            .map(|p| p.to_string_lossy().into_owned());
        let _ = tx.send(path);
    });
    rx.await.map_err(|_| "目录选择已取消".to_string())
}

#[tauri::command]
fn clear_pending_send_paths(
    app: AppHandle,
    state: tauri::State<'_, Arc<AppState>>,
) {
    let mut pending = state
        .pending_send_paths
        .lock()
        .expect("pending_send_paths lock poisoned");
    pending.clear();
    drop(pending);
    emit_if_window_open(&app, "state-changed", ());
}

fn current_platform() -> &'static str {
    if cfg!(target_os = "windows") {
        "windows"
    } else if cfg!(target_os = "macos") {
        "macos"
    } else {
        "linux"
    }
}

fn trigger_headless_clipboard_push(app: &tauri::AppHandle) {
    let ah = app.clone();
    tauri::async_runtime::spawn(async move {
        let Some(st_ref) = ah.try_state::<Arc<AppState>>() else {
            return;
        };
        let st = Arc::clone(st_ref.inner());
        match tokio::task::spawn_blocking(read_system_clipboard).await {
            Ok(Ok(Some((payload, hash)))) => {
                match push_clipboard_payload(&ah, &st, payload, hash).await {
                    Ok(n) if n > 0 => notify_user(
                        &ah,
                        "剪贴板已发送",
                        &format!("已同步至 {n} 台在线设备"),
                    ),
                    Ok(_) => notify_user(
                        &ah,
                        "剪贴板未发送",
                        "当前没有开启剪贴板同步的在线受信设备",
                    ),
                    Err(e) => notify_user(&ah, "剪贴板发送失败", &e),
                }
            }
            Ok(Ok(None)) => {
                notify_user(&ah, "剪贴板为空", "当前剪贴板没有可发送的内容");
            }
            Ok(Err(e)) => {
                notify_user(&ah, "读取剪贴板失败", &e.to_string());
            }
            Err(e) => {
                notify_user(&ah, "读取剪贴板失败", &e.to_string());
            }
        }
    });
}

// ============================================================================
// Tauri v2 Application Entry Point
// ============================================================================

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let app = tauri::Builder::default()
        // Single-instance MUST be registered first to intercept secondary invocations (e.g. Explorer `--send`)
        .plugin(tauri_plugin_single_instance::init(|app, argv, _cwd| {
            handle_cli_invocation(app, &argv);
        }))
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_dialog::init())
        .plugin(
            tauri_plugin_global_shortcut::Builder::new()
                .with_handler(|app, shortcut, event| {
                    if event.state() == ShortcutState::Pressed
                        && shortcut.matches(Modifiers::CONTROL | Modifiers::ALT, Code::KeyS)
                    {
                        trigger_headless_clipboard_push(app);
                    }
                })
                .build(),
        )
        .setup(|app| {
            let app_handle = app.handle().clone();

            // Register Windows Start Menu AUMID shortcut so portable exe receives native Windows 10/11 Toast notifications
            if let Ok(exe_path) = std::env::current_exe() {
                if let Err(err) = ensure_windows_notification_registration(
                    &app.config().identifier,
                    "LocalTransfer",
                    &exe_path,
                ) {
                    eprintln!("LocalTransfer: failed to register Windows notification AUMID: {err}");
                }
            }

            let config_dir = resolve_config_dir(&app_handle);

            let cfg_mgr = ConfigManager::load_or_init(config_dir.clone())?;
            let initial_cfg = cfg_mgr.config().clone();
            let identity = Arc::new(TlsIdentity::load_or_generate(
                &config_dir,
                &initial_cfg.device_id,
            )?);
            let store = Arc::new(TransferStore::new(initial_cfg.save_dir.clone()));

            let config_arc = Arc::new(RwLock::new(cfg_mgr));
            let server_state = Arc::new(ServerState::new(
                Arc::clone(&config_arc),
                Arc::clone(&store),
                Arc::clone(&identity),
            ));
            let client = Arc::new(LanClient::new(Arc::clone(&identity)));

            let app_state = Arc::new(AppState {
                config: config_arc,
                identity: Arc::clone(&identity),
                store: Arc::clone(&store),
                server_state: Arc::clone(&server_state),
                discovery: Arc::new(Mutex::new(None)),
                running_server: Arc::new(Mutex::new(None)),
                client,
                anti_loop: Arc::new(Mutex::new(AntiLoopGuard::new(ANTI_LOOP_WINDOW_MS))),
                last_pushed_clip_hash: Arc::new(Mutex::new(None)),
                clipboard_debounce_gen: Arc::new(AtomicU64::new(0)),
                transfers: Arc::new(RwLock::new(HashMap::new())),
                speed_samples: Arc::new(Mutex::new(HashMap::new())),
                transfer_controls: Arc::new(Mutex::new(HashMap::new())),
                file_send_semaphore: Arc::new(tokio::sync::Semaphore::new(
                    MAX_CONCURRENT_FILE_SENDS,
                )),
                send_sources: Arc::new(Mutex::new(HashMap::new())),
                clipboard_history: Arc::new(Mutex::new(VecDeque::new())),
                pending_send_paths: Arc::new(Mutex::new(Vec::new())),
                tray_clip_toggle: Mutex::new(None),
            });

            app.manage(Arc::clone(&app_state));

            // 1. Register global shortcut Ctrl+Alt+S (non-fatal if already owned by another app)
            let shortcut = Shortcut::new(Some(Modifiers::CONTROL | Modifiers::ALT), Code::KeyS);
            if let Err(err) = app.global_shortcut().register(shortcut) {
                eprintln!("LocalTransfer: could not register global shortcut Ctrl+Alt+S: {err}");
            }

            // 2. Build system tray icon and menu (tray-only startup, zero WebView2!)
            let open_item = MenuItemBuilder::with_id("open", "打开主界面").build(app)?;
            let send_clip_item =
                MenuItemBuilder::with_id("send_clipboard", "发送当前剪贴板").build(app)?;
            let toggle_clip_item = CheckMenuItemBuilder::with_id("toggle_clipboard", "自动同步剪贴板")
                .checked(initial_cfg.clipboard_sync_enabled)
                .build(app)?;
            let open_dir_item =
                MenuItemBuilder::with_id("open_save_dir", "打开保存目录").build(app)?;
            let quit_item = MenuItemBuilder::with_id("quit", "退出 LocalTransfer").build(app)?;

            {
                let mut tray_toggle = app_state
                    .tray_clip_toggle
                    .lock()
                    .expect("tray_clip_toggle lock poisoned");
                *tray_toggle = Some(toggle_clip_item.clone());
            }

            let tray_menu = MenuBuilder::new(app)
                .item(&open_item)
                .item(&send_clip_item)
                .item(&toggle_clip_item)
                .item(&open_dir_item)
                .separator()
                .item(&quit_item)
                .build()?;

            let tray_icon = app
                .default_window_icon()
                .cloned()
                .or_else(|| {
                    tauri::image::Image::from_bytes(include_bytes!("../icons/32x32.png")).ok()
                })
                .ok_or_else(|| {
                    std::io::Error::new(std::io::ErrorKind::NotFound, "missing tray icon asset")
                })?;

            let toggle_item_for_menu = toggle_clip_item.clone();
            let _tray = TrayIconBuilder::with_id("main-tray")
                .icon(tray_icon)
                .tooltip("LocalTransfer — 局域网快传")
                .menu(&tray_menu)
                .show_menu_on_left_click(false)
                .on_tray_icon_event(|tray, event| match event {
                    TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    }
                    | TrayIconEvent::DoubleClick {
                        button: MouseButton::Left,
                        ..
                    } => {
                        open_or_focus_window(tray.app_handle());
                    }
                    _ => {}
                })
                .on_menu_event(move |app_handle, event| match event.id().as_ref() {
                    "open" => open_or_focus_window(app_handle),
                    "send_clipboard" => trigger_headless_clipboard_push(app_handle),
                    "toggle_clipboard" => {
                        let st = app_handle.state::<Arc<AppState>>();
                        let next_enabled = {
                            let mut cfg_guard = st.config.write().expect("config lock poisoned");
                            let next = !cfg_guard.config().clipboard_sync_enabled;
                            cfg_guard.config_mut().clipboard_sync_enabled = next;
                            let _ = cfg_guard.save();
                            next
                        };
                        let _ = toggle_item_for_menu.set_checked(next_enabled);
                        emit_if_window_open(app_handle, "state-changed", ());
                    }
                    "open_save_dir" => {
                        let st = app_handle.state::<Arc<AppState>>();
                        let dir = {
                            let cfg_guard = st.config.read().expect("config lock poisoned");
                            cfg_guard.config().save_dir.clone()
                        };
                        let _ = open_directory(&dir);
                    }
                    "quit" => {
                        app_handle.exit(0);
                    }
                    _ => {}
                })
                .build(app)?;

            // 3. Start background stale .part cleanup, HTTPS mTLS server, UDP discovery, and ServerEvent listener
            {
                let bg_app = app_handle.clone();
                let bg_state = Arc::clone(&app_state);
                let listen_port = initial_cfg.port;
                let self_beacon = DiscoveryBeacon {
                    device_id: initial_cfg.device_id.clone(),
                    alias: initial_cfg.alias.clone(),
                    platform: current_platform().to_string(),
                    tcp_port: listen_port,
                    protocol_version: PROTOCOL_VERSION,
                    cert_fingerprint: identity.fingerprint.clone(),
                };

                tauri::async_runtime::spawn(async move {
                    // Cleanup stale partial transfers > 7 days old
                    let store_for_cleanup = Arc::clone(&bg_state.store);
                    let _ = tokio::task::spawn_blocking(move || {
                        store_for_cleanup.cleanup_stale(STALE_PART_MAX_AGE_SECS)
                    })
                    .await;

                    // Start HTTPS mTLS server
                    let bind_addr =
                        SocketAddr::new(IpAddr::V4(Ipv4Addr::UNSPECIFIED), listen_port);
                    match start_https_server(bind_addr, Arc::clone(&bg_state.server_state)).await {
                        Ok(running) => {
                            let mut srv_guard = bg_state
                                .running_server
                                .lock()
                                .expect("running_server lock poisoned");
                            *srv_guard = Some(running);
                        }
                        Err(err) => {
                            eprintln!(
                                "LocalTransfer: failed to start HTTPS server on port {listen_port}: {err}"
                            );
                            notify_user(
                                &bg_app,
                                "LocalTransfer 端口占用",
                                &format!("无法监听端口 {listen_port}: {err}"),
                            );
                        }
                    }

                    // Start UDP LAN discovery
                    let app_for_peers = bg_app.clone();
                    let state_for_peers = Arc::clone(&bg_state);
                    let on_peers_change = Arc::new(move |peers: Vec<DiscoveredPeer>| {
                        // Refresh cached last_ip/last_port for trusted peers when discovered
                        {
                            let mut cfg_guard = state_for_peers
                                .config
                                .write()
                                .expect("config lock poisoned");
                            let mut changed = false;
                            for p in &peers {
                                if let Some(trusted) = cfg_guard
                                    .config_mut()
                                    .trusted_peers
                                    .iter_mut()
                                    .find(|t| t.device_id == p.device_id)
                                {
                                    let ip_str = p.ip.to_string();
                                    if trusted.last_ip.as_deref() != Some(ip_str.as_str())
                                        || trusted.last_port != Some(p.tcp_port)
                                    {
                                        trusted.last_ip = Some(ip_str);
                                        trusted.last_port = Some(p.tcp_port);
                                        changed = true;
                                    }
                                }
                            }
                            if changed {
                                let _ = cfg_guard.save();
                            }
                        }
                        emit_if_window_open(&app_for_peers, "peers-updated", peers);
                    });

                    match DiscoveryService::start(self_beacon, listen_port, on_peers_change) {
                        Ok(svc) => {
                            let mut disc_guard = bg_state
                                .discovery
                                .lock()
                                .expect("discovery lock poisoned");
                            *disc_guard = Some(svc);
                        }
                        Err(err) => {
                            eprintln!(
                                "LocalTransfer: failed to start UDP discovery on port {listen_port}: {err}"
                            );
                        }
                    }
                });
            }

            // 4. Subscribe to HTTPS server events (incoming pairings, file progress, file complete, clipboard)
            {
                let evt_app = app_handle.clone();
                let evt_state = Arc::clone(&app_state);
                let mut rx = server_state.subscribe_events();

                tauri::async_runtime::spawn(async move {
                    loop {
                        match rx.recv().await {
                            Ok(ServerEvent::PeerPaired(peer)) => {
                                emit_if_window_open(&evt_app, "state-changed", ());
                                notify_user(
                                    &evt_app,
                                    "新设备已配对",
                                    &format!("{} ({}) 已加入信任列表", peer.alias, peer.platform),
                                );
                            }
                            Ok(ServerEvent::TransferProgress {
                                transfer_id,
                                file_name,
                                bytes_received,
                                total_bytes,
                            }) => {
                                let (speed, should_emit) = evt_state
                                    .update_speed_and_should_emit(&transfer_id, bytes_received, false);
                                let record = {
                                    let mut map = evt_state
                                        .transfers
                                        .write()
                                        .expect("transfers lock poisoned");
                                    let entry = map.entry(transfer_id.clone()).or_insert_with(|| {
                                        TransferRecord {
                                            transfer_id: transfer_id.clone(),
                                            direction: TransferDirection::Receive,
                                            peer_device_id: String::new(),
                                            peer_alias: "局域网设备".to_string(),
                                            file_name: file_name.clone(),
                                            relative_path: file_name.clone(),
                                            file_size: total_bytes,
                                            transferred_bytes: 0,
                                            speed_bytes_per_sec: 0,
                                            state: TransferState::Active,
                                            saved_path: None,
                                            error: None,
                                            updated_at_ms: unix_now_ms(),
                                        }
                                    });
                                    entry.transferred_bytes = bytes_received;
                                    entry.file_size = total_bytes;
                                    entry.speed_bytes_per_sec = speed;
                                    entry.state = TransferState::Active;
                                    entry.updated_at_ms = unix_now_ms();
                                    entry.clone()
                                };
                                if should_emit {
                                    emit_if_window_open(&evt_app, "transfers-updated", record);
                                }
                            }
                            Ok(ServerEvent::FileReceived {
                                transfer_id,
                                file_name,
                                saved_path,
                                file_size,
                                peer_alias,
                            }) => {
                                evt_state.clear_speed_sample(&transfer_id);
                                let saved_str = saved_path.to_string_lossy().into_owned();
                                let record = {
                                    let mut map = evt_state
                                        .transfers
                                        .write()
                                        .expect("transfers lock poisoned");
                                    let entry = map.entry(transfer_id.clone()).or_insert_with(|| {
                                        TransferRecord {
                                            transfer_id: transfer_id.clone(),
                                            direction: TransferDirection::Receive,
                                            peer_device_id: String::new(),
                                            peer_alias: peer_alias.clone(),
                                            file_name: file_name.clone(),
                                            relative_path: file_name.clone(),
                                            file_size,
                                            transferred_bytes: file_size,
                                            speed_bytes_per_sec: 0,
                                            state: TransferState::Completed,
                                            saved_path: Some(saved_str.clone()),
                                            error: None,
                                            updated_at_ms: unix_now_ms(),
                                        }
                                    });
                                    entry.peer_alias = peer_alias.clone();
                                    entry.file_name = file_name.clone();
                                    entry.file_size = file_size;
                                    entry.transferred_bytes = file_size;
                                    entry.speed_bytes_per_sec = 0;
                                    entry.state = TransferState::Completed;
                                    entry.saved_path = Some(saved_str);
                                    entry.error = None;
                                    entry.updated_at_ms = unix_now_ms();
                                    entry.clone()
                                };
                                evt_state.trim_transfers_if_needed();
                                emit_if_window_open(&evt_app, "transfers-updated", record);
                                let should_notify = {
                                    let cfg_guard =
                                        evt_state.config.read().expect("config lock poisoned");
                                    cfg_guard.config().notify_on_receive
                                };
                                if should_notify {
                                    let size_str = format_file_size(file_size);
                                    let saved_dir = saved_path
                                        .parent()
                                        .map(|p| p.to_string_lossy().into_owned())
                                        .unwrap_or_default();
                                    let line1 = format!("{file_name} · {size_str}");
                                    let line2 = if saved_dir.is_empty() {
                                        "点击通知打开保存位置".to_string()
                                    } else {
                                        format!("点击通知打开保存位置（{saved_dir}）")
                                    };
                                    notify_user_with_path(
                                        &evt_app,
                                        &format!("收到新文件（来自 {peer_alias}）"),
                                        &[&line1, &line2],
                                        Some(saved_path),
                                    );
                                }
                            }
                            Ok(ServerEvent::ClipboardReceived { event, peer_alias }) => {
                                let guard_clone = Arc::clone(&evt_state.anti_loop);
                                let event_clone = event.clone();
                                let apply_res = tokio::task::spawn_blocking(move || {
                                    apply_remote_clipboard(&guard_clone, &event_clone)
                                })
                                .await;

                                match apply_res {
                                    Ok(Ok(())) => {
                                        evt_state.clear_last_pushed_clip_hash();
                                        let decoded_bytes = base64::engine::general_purpose::STANDARD
                                            .decode(event.payload_base64.as_bytes())
                                            .unwrap_or_default();
                                        let (preview, text_content) =
                                            if event.content_type == "text/plain" {
                                                let text = String::from_utf8_lossy(&decoded_bytes)
                                                    .into_owned();
                                                let prev = make_text_preview(&text);
                                                (prev, Some(text))
                                            } else {
                                                let kb = (decoded_bytes.len() as f64) / 1024.0;
                                                (format!("[图片 PNG · {:.1} KB]", kb), None)
                                            };

                                        evt_state.push_clipboard_history(ClipboardHistoryItem {
                                            id: event.event_id,
                                            direction: "receive".to_string(),
                                            peer_alias,
                                            content_type: event.content_type,
                                            preview,
                                            text_content,
                                            timestamp_ms: event.timestamp_ms,
                                        });
                                        emit_if_window_open(&evt_app, "state-changed", ());
                                    }
                                    Ok(Err(err)) => {
                                        eprintln!(
                                            "LocalTransfer: failed to apply remote clipboard: {err}"
                                        );
                                    }
                                    Err(err) => {
                                        eprintln!(
                                            "LocalTransfer: clipboard apply task panicked: {err}"
                                        );
                                    }
                                }
                            }
                            Err(tokio::sync::broadcast::error::RecvError::Lagged(_)) => continue,
                            Err(tokio::sync::broadcast::error::RecvError::Closed) => break,
                        }
                    }
                });
            }

            // 5. Start event-driven Windows clipboard watcher (0% idle CPU via HWND_MESSAGE + AddClipboardFormatListener)
            {
                let clip_app = app_handle.clone();
                let clip_state = Arc::clone(&app_state);
                let on_clip_change = Arc::new(move || {
                    let gen_id = clip_state
                        .clipboard_debounce_gen
                        .fetch_add(1, Ordering::SeqCst)
                        + 1;
                    let ah = clip_app.clone();
                    let st = Arc::clone(&clip_state);

                    tauri::async_runtime::spawn(async move {
                        tokio::time::sleep(Duration::from_millis(CLIPBOARD_DEBOUNCE_MS)).await;
                        if st.clipboard_debounce_gen.load(Ordering::SeqCst) != gen_id {
                            return;
                        }

                        let enabled = {
                            let cfg_guard = st.config.read().expect("config lock poisoned");
                            cfg_guard.config().clipboard_sync_enabled
                        };
                        if !enabled {
                            return;
                        }

                        let read_res = match tokio::task::spawn_blocking(read_system_clipboard).await {
                            Ok(Ok(Some(pair))) => pair,
                            _ => return,
                        };
                        let (payload, hash) = read_res;

                        let should_ignore = {
                            let guard = st.anti_loop.lock().expect("anti_loop lock poisoned");
                            guard.should_ignore(&hash)
                        };
                        if should_ignore {
                            return;
                        }

                        let is_duplicate = {
                            let last = st
                                .last_pushed_clip_hash
                                .lock()
                                .expect("last_pushed_clip_hash lock poisoned");
                            last.as_deref() == Some(hash.as_str())
                        };
                        if is_duplicate {
                            return;
                        }

                        let _ = push_clipboard_payload(&ah, &st, payload, hash).await;
                    });
                });

                if let Err(err) = start_clipboard_watcher(on_clip_change) {
                    eprintln!("LocalTransfer: clipboard watcher could not start: {err}");
                }
            }

            // 6. Handle cold-start `--send` CLI arguments headlessly (without creating a WebView window)
            let startup_args: Vec<String> = std::env::args().collect();
            let startup_send_paths = parse_send_args(&startup_args);
            if !startup_send_paths.is_empty() {
                let raw_paths: Vec<String> = startup_send_paths
                    .into_iter()
                    .map(|p| p.to_string_lossy().into_owned())
                    .collect();
                let ah = app_handle.clone();
                let st = Arc::clone(&app_state);
                tauri::async_runtime::spawn(async move {
                    // Brief wait so UDP discovery can receive beacons from online LAN peers on cold start
                    tokio::time::sleep(Duration::from_millis(600)).await;
                    let _ = send_paths_internal(&ah, &st, raw_paths, None, true).await;
                });
            }

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_state,
            generate_pair_pin,
            pair_with_peer,
            add_manual_peer,
            send_paths,
            pause_transfer,
            resume_transfer,
            cancel_transfer,
            push_clipboard_now,
            update_settings,
            open_save_dir,
            open_directory_for_file,
            copy_text,
            test_notification,
            pick_files,
            pick_folder,
            clear_pending_send_paths,
        ])
        .build(tauri::generate_context!())
        .expect("error while building LocalTransfer Tauri application");

    // CRITICAL: True Destroy-on-Close lifecycle!
    // We intentionally do NOT intercept WindowEvent::CloseRequested with hide().
    // When the user closes the "main" window, WebView2 is completely destroyed and RAM drops back to ~10-20 MB.
    // Preventing exit ONLY when code.is_none() keeps the tray daemon alive while letting app.exit(0) terminate cleanly.
    app.run(|app_handle, event| match event {
        RunEvent::ExitRequested { api, code, .. } => {
            if code.is_none() {
                api.prevent_exit();
            }
        }
        RunEvent::Exit => {
            if let Some(state) = app_handle.try_state::<Arc<AppState>>() {
                if let Ok(mut disc) = state.discovery.lock() {
                    if let Some(svc) = disc.take() {
                        svc.shutdown();
                    }
                }
                if let Ok(mut srv) = state.running_server.lock() {
                    let _ = srv.take();
                }
            }
        }
        _ => {}
    });
}
