use crate::config::{ConfigManager, TrustedPeer};
use crate::protocol::{
    ClipboardEvent, PairRequest, PairResponse, TransferCompleteRequest, TransferInitRequest,
    TransferInitResponse, MAX_CLIPBOARD_IMAGE_BYTES,
};
use crate::tls::{build_server_config, cert_fingerprint_sha256, TlsError, TlsIdentity};
use crate::transfer_store::{StoreError, TransferStore};
use axum::body::Bytes;
use axum::extract::{DefaultBodyLimit, Extension, Path, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{post, put};
use axum::{Json, Router};
use base64::Engine as _;
use hyper_util::rt::{TokioExecutor, TokioIo};
use hyper_util::server::conn::auto;
use hyper_util::service::TowerToHyperService;
use serde::Serialize;
use std::collections::{BTreeSet, HashMap};
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};
use tokio::net::TcpListener;
use tokio::sync::{broadcast, oneshot};
use tokio::task::JoinHandle;
use tokio_rustls::TlsAcceptor;

pub const PAIR_PIN_TTL_SECS: u64 = 120;
pub const MAX_CHUNK_BODY_BYTES: usize = 8 * 1024 * 1024;
pub const MAX_CLIPBOARD_BODY_BYTES: usize = 28 * 1024 * 1024;
const EVENT_CHANNEL_CAPACITY: usize = 256;

#[derive(Debug, thiserror::Error)]
pub enum ServerError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("TLS error: {0}")]
    Tls(#[from] TlsError),
}

#[derive(Debug, Clone)]
pub struct ActivePin {
    pub pin: String,
    pub expires_at: Instant,
}

#[derive(Debug, Clone)]
pub struct PeerTlsInfo {
    pub fingerprint: Option<String>,
    pub remote_addr: SocketAddr,
}

#[derive(Debug, Clone)]
pub enum ServerEvent {
    PeerPaired(TrustedPeer),
    TransferProgress {
        transfer_id: String,
        file_name: String,
        bytes_received: u64,
        total_bytes: u64,
    },
    FileReceived {
        transfer_id: String,
        file_name: String,
        saved_path: PathBuf,
        file_size: u64,
        peer_alias: String,
    },
    ClipboardReceived {
        event: ClipboardEvent,
        peer_alias: String,
    },
}

#[derive(Debug, Clone)]
struct ActiveTransferMeta {
    file_name: String,
    file_size: u64,
    chunk_size: u64,
    completed_chunks: BTreeSet<u64>,
}

impl ActiveTransferMeta {
    fn bytes_received(&self) -> u64 {
        let mut total = 0u64;
        for &idx in &self.completed_chunks {
            let offset = idx.saturating_mul(self.chunk_size);
            let len = self.file_size.saturating_sub(offset).min(self.chunk_size);
            total = total.saturating_add(len);
        }
        total.min(self.file_size)
    }
}

pub struct ServerState {
    pub config: Arc<RwLock<ConfigManager>>,
    pub store: Arc<TransferStore>,
    pub identity: Arc<TlsIdentity>,
    active_pin: Mutex<Option<ActivePin>>,
    events_tx: broadcast::Sender<ServerEvent>,
    active_transfers: Mutex<HashMap<String, ActiveTransferMeta>>,
}

impl ServerState {
    pub fn new(
        config: Arc<RwLock<ConfigManager>>,
        store: Arc<TransferStore>,
        identity: Arc<TlsIdentity>,
    ) -> Self {
        let (events_tx, _) = broadcast::channel(EVENT_CHANNEL_CAPACITY);
        Self {
            config,
            store,
            identity,
            active_pin: Mutex::new(None),
            events_tx,
            active_transfers: Mutex::new(HashMap::new()),
        }
    }

    pub fn generate_pair_pin(&self) -> String {
        let pin = generate_six_digit_pin();
        let active = ActivePin {
            pin: pin.clone(),
            expires_at: Instant::now() + Duration::from_secs(PAIR_PIN_TTL_SECS),
        };
        let mut guard = self.active_pin.lock().expect("active_pin lock poisoned");
        *guard = Some(active);
        pin
    }

    pub fn active_pin(&self) -> Option<ActivePin> {
        let mut guard = self.active_pin.lock().expect("active_pin lock poisoned");
        if let Some(ref pin) = *guard {
            if Instant::now() <= pin.expires_at {
                return Some(pin.clone());
            }
            *guard = None;
        }
        None
    }

    pub fn subscribe_events(&self) -> broadcast::Receiver<ServerEvent> {
        self.events_tx.subscribe()
    }

    fn emit_event(&self, event: ServerEvent) {
        let _ = self.events_tx.send(event);
    }
}

pub struct RunningServer {
    pub addr: SocketAddr,
    shutdown_tx: oneshot::Sender<()>,
    handle: JoinHandle<()>,
}

impl RunningServer {
    pub async fn shutdown(self) {
        let _ = self.shutdown_tx.send(());
        let _ = self.handle.await;
    }
}

pub async fn start_https_server(
    bind_addr: SocketAddr,
    state: Arc<ServerState>,
) -> Result<RunningServer, ServerError> {
    let server_cfg = build_server_config(&state.identity)?;
    let tls_acceptor = TlsAcceptor::from(server_cfg);
    let listener = TcpListener::bind(bind_addr).await?;
    let addr = listener.local_addr()?;

    let router = build_router(state);
    let (shutdown_tx, mut shutdown_rx) = oneshot::channel::<()>();

    let handle = tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = &mut shutdown_rx => {
                    break;
                }
                accept_res = listener.accept() => {
                    let (tcp_stream, remote_addr) = match accept_res {
                        Ok(conn) => conn,
                        Err(_) => continue,
                    };
                    let _ = tcp_stream.set_nodelay(true);
                    let acceptor = tls_acceptor.clone();
                    let app = router.clone();

                    tokio::spawn(async move {
                        let tls_stream = match acceptor.accept(tcp_stream).await {
                            Ok(stream) => stream,
                            Err(_) => return,
                        };
                        let fingerprint = tls_stream
                            .get_ref()
                            .1
                            .peer_certificates()
                            .and_then(|certs| certs.first())
                            .map(|cert| cert_fingerprint_sha256(cert.as_ref()));

                        let peer_info = PeerTlsInfo {
                            fingerprint,
                            remote_addr,
                        };
                        let conn_router = app.layer(Extension(peer_info));
                        let io = TokioIo::new(tls_stream);
                        let service = TowerToHyperService::new(conn_router);

                        let _ = auto::Builder::new(TokioExecutor::new())
                            .serve_connection(io, service)
                            .await;
                    });
                }
            }
        }
    });

    Ok(RunningServer {
        addr,
        shutdown_tx,
        handle,
    })
}

fn build_router(state: Arc<ServerState>) -> Router {
    Router::new()
        .route("/api/v1/pair/request", post(handle_pair_request))
        .route("/api/v1/pair/confirm", post(handle_pair_confirm))
        .route("/api/v1/transfers/init", post(handle_transfer_init))
        .route(
            "/api/v1/transfers/{id}/chunks/{index}",
            put(handle_upload_chunk).layer(DefaultBodyLimit::max(MAX_CHUNK_BODY_BYTES)),
        )
        .route(
            "/api/v1/transfers/{id}/complete",
            post(handle_transfer_complete),
        )
        .route(
            "/api/v1/clipboard",
            post(handle_clipboard).layer(DefaultBodyLimit::max(MAX_CLIPBOARD_BODY_BYTES)),
        )
        .with_state(state)
}

#[derive(Debug, Serialize)]
struct ErrorBody {
    error: String,
}

#[derive(Debug, Serialize)]
struct CompleteResponseBody {
    saved_path: String,
}

#[derive(Debug, Serialize)]
struct OkBody {
    ok: bool,
}

struct ApiError {
    status: StatusCode,
    message: String,
}

impl ApiError {
    fn new(status: StatusCode, message: impl Into<String>) -> Self {
        Self {
            status,
            message: message.into(),
        }
    }

    fn bad_request(message: impl Into<String>) -> Self {
        Self::new(StatusCode::BAD_REQUEST, message)
    }

    fn unauthorized(message: impl Into<String>) -> Self {
        Self::new(StatusCode::UNAUTHORIZED, message)
    }

    fn forbidden(message: impl Into<String>) -> Self {
        Self::new(StatusCode::FORBIDDEN, message)
    }

    fn payload_too_large(message: impl Into<String>) -> Self {
        Self::new(StatusCode::PAYLOAD_TOO_LARGE, message)
    }

    fn internal(message: impl Into<String>) -> Self {
        Self::new(StatusCode::INTERNAL_SERVER_ERROR, message)
    }

    fn from_store_error(err: StoreError) -> Self {
        let status = match err {
            StoreError::InvalidPath(_)
            | StoreError::MetadataMismatch(_)
            | StoreError::HashMismatch { .. }
            | StoreError::InvalidChunkIndex { .. }
            | StoreError::IncompleteTransfer { .. } => StatusCode::BAD_REQUEST,
            StoreError::NotFound(_) => StatusCode::NOT_FOUND,
            StoreError::InsufficientSpace { .. } => StatusCode::INSUFFICIENT_STORAGE,
            StoreError::Io(_) | StoreError::Json(_) => StatusCode::INTERNAL_SERVER_ERROR,
        };
        Self::new(status, err.to_string())
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (self.status, Json(ErrorBody { error: self.message })).into_response()
    }
}

async fn handle_pair_request(
    State(state): State<Arc<ServerState>>,
    Extension(peer_tls): Extension<PeerTlsInfo>,
    Json(req): Json<PairRequest>,
) -> Result<Json<PairResponse>, ApiError> {
    if req.device_id.trim().is_empty() {
        return Err(ApiError::bad_request("device_id cannot be empty"));
    }
    if !is_valid_sha256_hex(&req.cert_fingerprint) {
        return Err(ApiError::bad_request(
            "cert_fingerprint must be a 64-character hex SHA-256 digest",
        ));
    }
    let req_fp = req.cert_fingerprint.to_ascii_lowercase();

    if let Some(ref tls_fp) = peer_tls.fingerprint {
        if tls_fp != &req_fp {
            return Err(ApiError::bad_request(
                "request cert_fingerprint does not match client TLS certificate",
            ));
        }
    }

    // Verify and consume single-use pairing PIN
    {
        let mut pin_guard = state.active_pin.lock().expect("active_pin lock poisoned");
        let Some(ref active) = *pin_guard else {
            return Err(ApiError::unauthorized("no active pairing PIN"));
        };
        if Instant::now() > active.expires_at {
            *pin_guard = None;
            return Err(ApiError::unauthorized("pairing PIN expired"));
        }
        if !constant_time_eq(active.pin.as_bytes(), req.pin.trim().as_bytes()) {
            return Err(ApiError::unauthorized("invalid pairing PIN"));
        }
        *pin_guard = None;
    }

    let trusted = TrustedPeer {
        device_id: req.device_id,
        alias: req.alias,
        platform: req.platform,
        cert_fingerprint: req_fp,
        clipboard_sync: true,
        last_ip: Some(peer_tls.remote_addr.ip().to_string()),
        last_port: None,
    };

    let response = {
        let mut cfg_mgr = state.config.write().expect("config lock poisoned");
        cfg_mgr.upsert_trusted_peer(trusted.clone());
        cfg_mgr
            .save()
            .map_err(|e| ApiError::internal(format!("failed to save config: {e}")))?;

        let cfg = cfg_mgr.config();
        PairResponse {
            accepted: true,
            device_id: cfg.device_id.clone(),
            alias: cfg.alias.clone(),
            platform: current_platform().to_string(),
            cert_fingerprint: state.identity.fingerprint.clone(),
        }
    };

    state.emit_event(ServerEvent::PeerPaired(trusted));
    Ok(Json(response))
}

async fn handle_pair_confirm(
    State(state): State<Arc<ServerState>>,
    Extension(peer_tls): Extension<PeerTlsInfo>,
) -> Result<Json<PairResponse>, ApiError> {
    let _peer = require_trusted_peer(&state, &peer_tls, false)?;
    let response = {
        let cfg_mgr = state.config.read().expect("config lock poisoned");
        let cfg = cfg_mgr.config();
        PairResponse {
            accepted: true,
            device_id: cfg.device_id.clone(),
            alias: cfg.alias.clone(),
            platform: current_platform().to_string(),
            cert_fingerprint: state.identity.fingerprint.clone(),
        }
    };
    Ok(Json(response))
}

async fn handle_transfer_init(
    State(state): State<Arc<ServerState>>,
    Extension(peer_tls): Extension<PeerTlsInfo>,
    Json(req): Json<TransferInitRequest>,
) -> Result<Json<TransferInitResponse>, ApiError> {
    let _peer = require_trusted_peer(&state, &peer_tls, true)?;

    let store = Arc::clone(&state.store);
    let req_clone = req.clone();
    let resp = tokio::task::spawn_blocking(move || store.init_transfer(&req_clone))
        .await
        .map_err(|e| ApiError::internal(format!("blocking task failed: {e}")))?
        .map_err(ApiError::from_store_error)?;

    {
        let mut transfers = state
            .active_transfers
            .lock()
            .expect("active_transfers lock poisoned");
        transfers.insert(
            req.transfer_id.clone(),
            ActiveTransferMeta {
                file_name: req.file_name,
                file_size: req.file_size,
                chunk_size: req.chunk_size,
                completed_chunks: resp.completed_chunks.iter().copied().collect(),
            },
        );
    }

    Ok(Json(resp))
}

async fn handle_upload_chunk(
    State(state): State<Arc<ServerState>>,
    Extension(peer_tls): Extension<PeerTlsInfo>,
    Path((transfer_id, chunk_index)): Path<(String, u64)>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<OkBody>, ApiError> {
    let _peer = require_trusted_peer(&state, &peer_tls, true)?;

    let expected_sha256 = headers
        .get("x-chunk-sha256")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ApiError::bad_request("missing X-Chunk-Sha256 header"))?
        .to_string();

    let store = Arc::clone(&state.store);
    let id_for_task = transfer_id.clone();
    let chunk_bytes = body;
    let hash_for_task = expected_sha256;
    tokio::task::spawn_blocking(move || {
        store.write_chunk(&id_for_task, chunk_index, &chunk_bytes, &hash_for_task)
    })
    .await
    .map_err(|e| ApiError::internal(format!("blocking task failed: {e}")))?
    .map_err(ApiError::from_store_error)?;

    let progress_event = {
        let mut transfers = state
            .active_transfers
            .lock()
            .expect("active_transfers lock poisoned");
        transfers.get_mut(&transfer_id).map(|meta| {
            meta.completed_chunks.insert(chunk_index);
            ServerEvent::TransferProgress {
                transfer_id: transfer_id.clone(),
                file_name: meta.file_name.clone(),
                bytes_received: meta.bytes_received(),
                total_bytes: meta.file_size,
            }
        })
    };
    if let Some(evt) = progress_event {
        state.emit_event(evt);
    }

    Ok(Json(OkBody { ok: true }))
}

async fn handle_transfer_complete(
    State(state): State<Arc<ServerState>>,
    Extension(peer_tls): Extension<PeerTlsInfo>,
    Path(transfer_id): Path<String>,
    Json(req): Json<TransferCompleteRequest>,
) -> Result<Json<CompleteResponseBody>, ApiError> {
    let peer = require_trusted_peer(&state, &peer_tls, true)?;

    let store = Arc::clone(&state.store);
    let id_for_task = transfer_id.clone();
    let expected_sha = req.file_sha256.clone();
    let saved_path = tokio::task::spawn_blocking(move || {
        store.complete_transfer(&id_for_task, expected_sha.as_deref())
    })
    .await
    .map_err(|e| ApiError::internal(format!("blocking task failed: {e}")))?
    .map_err(ApiError::from_store_error)?;

    let meta_opt = {
        let mut transfers = state
            .active_transfers
            .lock()
            .expect("active_transfers lock poisoned");
        transfers.remove(&transfer_id)
    };

    let (file_name, file_size) = match meta_opt {
        Some(meta) => (meta.file_name, meta.file_size),
        None => {
            let name = saved_path
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| transfer_id.clone());
            let size = std::fs::metadata(&saved_path).map(|m| m.len()).unwrap_or(0);
            (name, size)
        }
    };

    let saved_path_str = saved_path.to_string_lossy().into_owned();
    state.emit_event(ServerEvent::FileReceived {
        transfer_id,
        file_name,
        saved_path,
        file_size,
        peer_alias: peer.alias,
    });

    Ok(Json(CompleteResponseBody {
        saved_path: saved_path_str,
    }))
}

async fn handle_clipboard(
    State(state): State<Arc<ServerState>>,
    Extension(peer_tls): Extension<PeerTlsInfo>,
    headers: HeaderMap,
    body: Bytes,
) -> Result<Json<OkBody>, ApiError> {
    let peer = require_trusted_peer(&state, &peer_tls, false)?;

    {
        let cfg_mgr = state.config.read().expect("config lock poisoned");
        if !cfg_mgr.config().clipboard_sync_enabled || !peer.clipboard_sync {
            return Err(ApiError::forbidden("clipboard sync disabled"));
        }
    }

    if let Some(content_len) = headers
        .get(axum::http::header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<usize>().ok())
    {
        if content_len > MAX_CLIPBOARD_BODY_BYTES {
            return Err(ApiError::payload_too_large(
                "clipboard request exceeds maximum body size",
            ));
        }
    }

    if body.len() > MAX_CLIPBOARD_BODY_BYTES {
        return Err(ApiError::payload_too_large(
            "clipboard request exceeds maximum body size",
        ));
    }

    let event: ClipboardEvent = serde_json::from_slice(&body)
        .map_err(|e| ApiError::bad_request(format!("invalid clipboard JSON: {e}")))?;

    let decoded = base64::engine::general_purpose::STANDARD
        .decode(event.payload_base64.as_bytes())
        .map_err(|e| ApiError::bad_request(format!("invalid base64 payload: {e}")))?;

    if decoded.len() > MAX_CLIPBOARD_IMAGE_BYTES {
        return Err(ApiError::payload_too_large(format!(
            "clipboard payload size {} exceeds maximum {} bytes",
            decoded.len(),
            MAX_CLIPBOARD_IMAGE_BYTES
        )));
    }

    state.emit_event(ServerEvent::ClipboardReceived {
        event,
        peer_alias: peer.alias,
    });

    Ok(Json(OkBody { ok: true }))
}

fn require_trusted_peer(
    state: &ServerState,
    peer_tls: &PeerTlsInfo,
    require_auto_accept: bool,
) -> Result<TrustedPeer, ApiError> {
    let Some(ref fp) = peer_tls.fingerprint else {
        return Err(ApiError::forbidden("client TLS certificate required"));
    };

    let cfg_mgr = state.config.read().expect("config lock poisoned");
    let Some(peer) = cfg_mgr.find_trusted_by_fingerprint(fp).cloned() else {
        return Err(ApiError::forbidden("untrusted peer certificate"));
    };

    if require_auto_accept && !cfg_mgr.config().auto_accept {
        return Err(ApiError::forbidden("auto-accept is disabled"));
    }

    Ok(peer)
}

fn generate_six_digit_pin() -> String {
    // Rejection sampling over CSPRNG bytes from Uuid::new_v4 to avoid modulo bias
    const LIMIT: u32 = (u32::MAX / 1_000_000) * 1_000_000;
    loop {
        let bytes = *uuid::Uuid::new_v4().as_bytes();
        let sample = u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]);
        if sample < LIMIT {
            return format!("{:06}", sample % 1_000_000);
        }
    }
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn is_valid_sha256_hex(fp: &str) -> bool {
    fp.len() == 64 && fp.bytes().all(|b| b.is_ascii_hexdigit())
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
