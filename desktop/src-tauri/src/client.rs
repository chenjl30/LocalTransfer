use crate::protocol::{
    ClipboardEvent, PairRequest, PairResponse, TransferCompleteRequest, TransferInitRequest,
    TransferInitResponse, TransferState, CHUNK_SIZE,
};
use crate::tls::{build_pinned_client_config, TlsError, TlsIdentity};
use crate::transfer_store::{compute_quick_fingerprint, compute_transfer_id, StoreError};
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{Notify, Semaphore};
use tokio::task::{JoinError, JoinSet};
use walkdir::WalkDir;

pub const DEFAULT_CHUNK_CONCURRENCY: usize = 3;
const STREAM_HASH_BUF_SIZE: usize = 64 * 1024;

#[derive(Debug, thiserror::Error)]
pub enum ClientError {
    #[error("TLS error: {0}")]
    Tls(#[from] TlsError),
    #[error("HTTP error: {0}")]
    Http(#[from] reqwest::Error),
    #[error("storage/fingerprint error: {0}")]
    Store(#[from] StoreError),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("server returned HTTP {status}: {body}")]
    HttpStatus { status: u16, body: String },
    #[error("transfer cancelled")]
    Cancelled,
    #[error("invalid path: {0}")]
    InvalidPath(String),
}

#[derive(Debug, Default)]
struct TransferControlInner {
    paused: AtomicBool,
    cancelled: AtomicBool,
    notify: Notify,
}

#[derive(Debug, Clone, Default)]
pub struct TransferControl {
    inner: Arc<TransferControlInner>,
}

impl TransferControl {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn pause(&self) {
        self.inner.paused.store(true, Ordering::SeqCst);
    }

    pub fn resume(&self) {
        self.inner.paused.store(false, Ordering::SeqCst);
        self.inner.notify.notify_waiters();
    }

    pub fn cancel(&self) {
        self.inner.cancelled.store(true, Ordering::SeqCst);
        self.inner.notify.notify_waiters();
    }

    pub fn is_paused(&self) -> bool {
        self.inner.paused.load(Ordering::SeqCst)
    }

    pub fn is_cancelled(&self) -> bool {
        self.inner.cancelled.load(Ordering::SeqCst)
    }

    pub async fn wait_if_paused(&self) -> bool {
        loop {
            if self.is_cancelled() {
                return false;
            }
            if !self.is_paused() {
                return true;
            }
            let notified = self.inner.notify.notified();
            tokio::pin!(notified);
            notified.as_mut().enable();
            if self.is_cancelled() {
                return false;
            }
            if !self.is_paused() {
                return true;
            }
            notified.await;
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SendProgress {
    pub transfer_id: String,
    pub file_name: String,
    pub bytes_sent: u64,
    pub total_bytes: u64,
    pub state: TransferState,
}

#[derive(Debug, Clone)]
pub struct LanClient {
    identity: Arc<TlsIdentity>,
}

impl LanClient {
    pub fn new(identity: Arc<TlsIdentity>) -> Self {
        Self { identity }
    }

    pub fn build_http_client(
        &self,
        expected_server_fp: Option<&str>,
    ) -> Result<reqwest::Client, ClientError> {
        let client_cfg = build_pinned_client_config(&self.identity, expected_server_fp)?;
        let client = reqwest::Client::builder()
            .use_preconfigured_tls((*client_cfg).clone())
            .no_proxy()
            .connect_timeout(Duration::from_secs(10))
            .build()?;
        Ok(client)
    }

    pub async fn pair(
        &self,
        addr: SocketAddr,
        req: &PairRequest,
    ) -> Result<PairResponse, ClientError> {
        let http = self.build_http_client(None)?;
        let url = format!("{}/api/v1/pair/request", base_url(addr));
        let resp = http.post(&url).json(req).send().await?;
        let status = resp.status();
        if !status.is_success() {
            let body = resp.text().await.unwrap_or_default();
            return Err(ClientError::HttpStatus {
                status: status.as_u16(),
                body,
            });
        }
        Ok(resp.json::<PairResponse>().await?)
    }

    pub async fn send_file(
        &self,
        addr: SocketAddr,
        expected_server_fp: &str,
        file_path: &Path,
        relative_path: &str,
        control: Arc<TransferControl>,
        on_progress: Arc<dyn Fn(SendProgress) + Send + Sync>,
    ) -> Result<String, ClientError> {
        if !control.wait_if_paused().await {
            return Err(ClientError::Cancelled);
        }

        let file_name = file_path
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                ClientError::InvalidPath(format!(
                    "file path has no valid UTF-8 file name: {}",
                    file_path.display()
                ))
            })?
            .to_string();

        let metadata = tokio::fs::metadata(file_path).await?;
        if !metadata.is_file() {
            return Err(ClientError::InvalidPath(format!(
                "path is not a regular file: {}",
                file_path.display()
            )));
        }
        let file_size = metadata.len();

        let fp_path = file_path.to_path_buf();
        let quick_fp =
            tokio::task::spawn_blocking(move || compute_quick_fingerprint(&fp_path))
                .await
                .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))??;
        let transfer_id = compute_transfer_id(&file_name, file_size, &quick_fp);

        let normalized_rel = if relative_path.trim().is_empty() {
            file_name.clone()
        } else {
            relative_path.replace('\\', "/")
        };

        let total_chunks = if file_size == 0 {
            0
        } else {
            file_size.div_ceil(CHUNK_SIZE)
        };

        let http = self.build_http_client(Some(expected_server_fp))?;
        let base = base_url(addr);

        let init_req = TransferInitRequest {
            transfer_id: transfer_id.clone(),
            file_name: file_name.clone(),
            relative_path: normalized_rel,
            file_size,
            chunk_size: CHUNK_SIZE,
            total_chunks,
            file_sha256: None,
        };

        let init_url = format!("{base}/api/v1/transfers/init");
        let init_resp = http.post(&init_url).json(&init_req).send().await?;
        let init_status = init_resp.status();
        if !init_status.is_success() {
            let body = init_resp.text().await.unwrap_or_default();
            return Err(ClientError::HttpStatus {
                status: init_status.as_u16(),
                body,
            });
        }
        let init_data: TransferInitResponse = init_resp.json().await?;
        if !init_data.accepted {
            return Err(ClientError::HttpStatus {
                status: 403,
                body: "transfer rejected by peer".to_string(),
            });
        }

        let completed_set: HashSet<u64> = init_data.completed_chunks.into_iter().collect();
        let mut initial_bytes = 0u64;
        for &idx in &completed_set {
            if idx < total_chunks {
                let offset = idx.saturating_mul(CHUNK_SIZE);
                let chunk_len = file_size.saturating_sub(offset).min(CHUNK_SIZE);
                initial_bytes = initial_bytes.saturating_add(chunk_len);
            }
        }
        let bytes_sent = Arc::new(AtomicU64::new(initial_bytes.min(file_size)));

        (on_progress)(SendProgress {
            transfer_id: transfer_id.clone(),
            file_name: file_name.clone(),
            bytes_sent: bytes_sent.load(Ordering::SeqCst),
            total_bytes: file_size,
            state: TransferState::Active,
        });

        let remaining_chunks: Vec<u64> = (0..total_chunks)
            .filter(|idx| !completed_set.contains(idx))
            .collect();

        let semaphore = Arc::new(Semaphore::new(DEFAULT_CHUNK_CONCURRENCY));
        let mut join_set: JoinSet<Result<(), ClientError>> = JoinSet::new();

        for chunk_index in remaining_chunks {
            while join_set.len() >= DEFAULT_CHUNK_CONCURRENCY {
                if let Some(res) = join_set.join_next().await {
                    handle_chunk_join_result(
                        res,
                        &control,
                        &mut join_set,
                        &transfer_id,
                        &file_name,
                        &bytes_sent,
                        file_size,
                        &on_progress,
                    )?;
                }
            }

            if control.is_paused() {
                (on_progress)(SendProgress {
                    transfer_id: transfer_id.clone(),
                    file_name: file_name.clone(),
                    bytes_sent: bytes_sent.load(Ordering::SeqCst),
                    total_bytes: file_size,
                    state: TransferState::Paused,
                });
            }
            if !control.wait_if_paused().await {
                join_set.abort_all();
                (on_progress)(SendProgress {
                    transfer_id: transfer_id.clone(),
                    file_name: file_name.clone(),
                    bytes_sent: bytes_sent.load(Ordering::SeqCst),
                    total_bytes: file_size,
                    state: TransferState::Interrupted,
                });
                return Err(ClientError::Cancelled);
            }

            let permit = Arc::clone(&semaphore)
                .acquire_owned()
                .await
                .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))?;

            if !control.wait_if_paused().await {
                drop(permit);
                join_set.abort_all();
                (on_progress)(SendProgress {
                    transfer_id: transfer_id.clone(),
                    file_name: file_name.clone(),
                    bytes_sent: bytes_sent.load(Ordering::SeqCst),
                    total_bytes: file_size,
                    state: TransferState::Interrupted,
                });
                return Err(ClientError::Cancelled);
            }

            let task_http = http.clone();
            let task_base = base.clone();
            let task_id = transfer_id.clone();
            let task_name = file_name.clone();
            let task_path = file_path.to_path_buf();
            let task_control = Arc::clone(&control);
            let task_sent = Arc::clone(&bytes_sent);
            let task_cb = Arc::clone(&on_progress);

            join_set.spawn(async move {
                let _permit = permit;
                if !task_control.wait_if_paused().await {
                    return Err(ClientError::Cancelled);
                }

                let offset = chunk_index.saturating_mul(CHUNK_SIZE);
                let chunk_len = file_size.saturating_sub(offset).min(CHUNK_SIZE) as usize;

                let (chunk_data, chunk_sha256) = tokio::task::spawn_blocking(move || {
                    read_chunk_and_hash(&task_path, offset, chunk_len)
                })
                .await
                .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))??;

                if !task_control.wait_if_paused().await {
                    return Err(ClientError::Cancelled);
                }

                let chunk_url =
                    format!("{task_base}/api/v1/transfers/{task_id}/chunks/{chunk_index}");
                let resp = task_http
                    .put(&chunk_url)
                    .header("X-Chunk-Sha256", &chunk_sha256)
                    .body(chunk_data)
                    .send()
                    .await?;
                let status = resp.status();
                if !status.is_success() {
                    let body = resp.text().await.unwrap_or_default();
                    return Err(ClientError::HttpStatus {
                        status: status.as_u16(),
                        body,
                    });
                }

                let new_sent = task_sent
                    .fetch_add(chunk_len as u64, Ordering::SeqCst)
                    .saturating_add(chunk_len as u64)
                    .min(file_size);

                (task_cb)(SendProgress {
                    transfer_id: task_id,
                    file_name: task_name,
                    bytes_sent: new_sent,
                    total_bytes: file_size,
                    state: TransferState::Active,
                });

                Ok(())
            });
        }

        while let Some(res) = join_set.join_next().await {
            handle_chunk_join_result(
                res,
                &control,
                &mut join_set,
                &transfer_id,
                &file_name,
                &bytes_sent,
                file_size,
                &on_progress,
            )?;
        }

        if !control.wait_if_paused().await {
            (on_progress)(SendProgress {
                transfer_id: transfer_id.clone(),
                file_name: file_name.clone(),
                bytes_sent: bytes_sent.load(Ordering::SeqCst),
                total_bytes: file_size,
                state: TransferState::Interrupted,
            });
            return Err(ClientError::Cancelled);
        }

        let hash_path = file_path.to_path_buf();
        let file_sha256 = tokio::task::spawn_blocking(move || sha256_file_streaming(&hash_path))
            .await
            .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))??;

        let complete_url = format!("{base}/api/v1/transfers/{transfer_id}/complete");
        let complete_req = TransferCompleteRequest {
            file_sha256: Some(file_sha256),
        };
        let complete_resp = http.post(&complete_url).json(&complete_req).send().await?;
        let complete_status = complete_resp.status();
        if !complete_status.is_success() {
            let body = complete_resp.text().await.unwrap_or_default();
            return Err(ClientError::HttpStatus {
                status: complete_status.as_u16(),
                body,
            });
        }

        (on_progress)(SendProgress {
            transfer_id: transfer_id.clone(),
            file_name,
            bytes_sent: file_size,
            total_bytes: file_size,
            state: TransferState::Completed,
        });

        Ok(transfer_id)
    }

    pub async fn send_folder(
        &self,
        addr: SocketAddr,
        expected_server_fp: &str,
        dir_path: &Path,
        control: Arc<TransferControl>,
        on_progress: Arc<dyn Fn(SendProgress) + Send + Sync>,
    ) -> Result<Vec<String>, ClientError> {
        let dir_meta = tokio::fs::metadata(dir_path).await?;
        if !dir_meta.is_dir() {
            return Err(ClientError::InvalidPath(format!(
                "path is not a directory: {}",
                dir_path.display()
            )));
        }

        let root_name = dir_path
            .file_name()
            .and_then(|n| n.to_str())
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                ClientError::InvalidPath(format!(
                    "directory has no valid UTF-8 name: {}",
                    dir_path.display()
                ))
            })?
            .to_string();

        let dir_owned = dir_path.to_path_buf();
        let files: Vec<(PathBuf, String)> = tokio::task::spawn_blocking(move || {
            let mut collected = Vec::new();
            for entry in WalkDir::new(&dir_owned)
                .follow_links(false)
                .sort_by_file_name()
            {
                let entry = entry.map_err(|e| {
                    std::io::Error::new(std::io::ErrorKind::Other, e.to_string())
                })?;
                if entry.file_type().is_file() {
                    let rel = entry.path().strip_prefix(&dir_owned).map_err(|e| {
                        std::io::Error::new(std::io::ErrorKind::InvalidInput, e.to_string())
                    })?;
                    let mut parts = vec![root_name.clone()];
                    for comp in rel.components() {
                        parts.push(comp.as_os_str().to_string_lossy().into_owned());
                    }
                    collected.push((entry.path().to_path_buf(), parts.join("/")));
                }
            }
            Ok::<_, std::io::Error>(collected)
        })
        .await
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::Other, e.to_string()))??;

        let mut transfer_ids = Vec::with_capacity(files.len());
        for (path, rel_path) in files {
            if !control.wait_if_paused().await {
                return Err(ClientError::Cancelled);
            }
            let id = self
                .send_file(
                    addr,
                    expected_server_fp,
                    &path,
                    &rel_path,
                    Arc::clone(&control),
                    Arc::clone(&on_progress),
                )
                .await?;
            transfer_ids.push(id);
        }

        Ok(transfer_ids)
    }

    pub async fn send_clipboard(
        &self,
        addr: SocketAddr,
        expected_server_fp: &str,
        event: &ClipboardEvent,
    ) -> Result<(), ClientError> {
        let http = self.build_http_client(Some(expected_server_fp))?;
        let url = format!("{}/api/v1/clipboard", base_url(addr));
        let resp = http.post(&url).json(event).send().await?;
        let status = resp.status();
        if !status.is_success() {
            let body = resp.text().await.unwrap_or_default();
            return Err(ClientError::HttpStatus {
                status: status.as_u16(),
                body,
            });
        }
        Ok(())
    }
}

#[allow(clippy::too_many_arguments)]
fn handle_chunk_join_result(
    res: Result<Result<(), ClientError>, JoinError>,
    control: &TransferControl,
    join_set: &mut JoinSet<Result<(), ClientError>>,
    transfer_id: &str,
    file_name: &str,
    bytes_sent: &AtomicU64,
    file_size: u64,
    on_progress: &Arc<dyn Fn(SendProgress) + Send + Sync>,
) -> Result<(), ClientError> {
    match res {
        Ok(Ok(())) => {
            if control.is_cancelled() {
                join_set.abort_all();
                (on_progress)(SendProgress {
                    transfer_id: transfer_id.to_string(),
                    file_name: file_name.to_string(),
                    bytes_sent: bytes_sent.load(Ordering::SeqCst),
                    total_bytes: file_size,
                    state: TransferState::Interrupted,
                });
                return Err(ClientError::Cancelled);
            }
            Ok(())
        }
        Ok(Err(err)) => {
            join_set.abort_all();
            let final_state = if matches!(err, ClientError::Cancelled) {
                TransferState::Interrupted
            } else {
                TransferState::Failed
            };
            (on_progress)(SendProgress {
                transfer_id: transfer_id.to_string(),
                file_name: file_name.to_string(),
                bytes_sent: bytes_sent.load(Ordering::SeqCst),
                total_bytes: file_size,
                state: final_state,
            });
            Err(err)
        }
        Err(join_err) => {
            join_set.abort_all();
            if control.is_cancelled() || join_err.is_cancelled() {
                (on_progress)(SendProgress {
                    transfer_id: transfer_id.to_string(),
                    file_name: file_name.to_string(),
                    bytes_sent: bytes_sent.load(Ordering::SeqCst),
                    total_bytes: file_size,
                    state: TransferState::Interrupted,
                });
                return Err(ClientError::Cancelled);
            }
            Err(ClientError::Io(std::io::Error::new(
                std::io::ErrorKind::Other,
                join_err.to_string(),
            )))
        }
    }
}

fn base_url(addr: SocketAddr) -> String {
    match addr {
        SocketAddr::V4(v4) => format!("https://{}:{}", v4.ip(), v4.port()),
        SocketAddr::V6(v6) => format!("https://[{}]:{}", v6.ip(), v6.port()),
    }
}

fn read_chunk_and_hash(path: &Path, offset: u64, len: usize) -> std::io::Result<(Vec<u8>, String)> {
    let mut file = File::open(path)?;
    file.seek(SeekFrom::Start(offset))?;
    let mut buf = vec![0u8; len];
    file.read_exact(&mut buf)?;
    let hash = hex::encode(Sha256::digest(&buf));
    Ok((buf, hash))
}

fn sha256_file_streaming(path: &Path) -> std::io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; STREAM_HASH_BUF_SIZE];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}
