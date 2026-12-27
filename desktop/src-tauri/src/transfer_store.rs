use crate::protocol::{TransferInitRequest, TransferInitResponse};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::{BTreeSet, HashMap};
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

pub const TMP_DIR_NAME: &str = ".localtransfer-tmp";

const QUICK_FP_WINDOW: u64 = 64 * 1024;
const STREAM_HASH_BUF_SIZE: usize = 64 * 1024;

#[derive(Debug, thiserror::Error)]
pub enum StoreError {
    #[error("invalid path: {0}")]
    InvalidPath(String),
    #[error("insufficient disk space: required {required} bytes, available {available} bytes")]
    InsufficientSpace { required: u64, available: u64 },
    #[error("hash mismatch: expected {expected}, actual {actual}")]
    HashMismatch { expected: String, actual: String },
    #[error("transfer not found: {0}")]
    NotFound(String),
    #[error("incomplete transfer: {missing} chunk(s) missing")]
    IncompleteTransfer { missing: usize },
    #[error("invalid chunk index {index} for total {total}")]
    InvalidChunkIndex { index: u64, total: u64 },
    #[error("transfer metadata mismatch: {0}")]
    MetadataMismatch(String),
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("JSON error: {0}")]
    Json(#[from] serde_json::Error),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct TransferMeta {
    transfer_id: String,
    file_name: String,
    relative_path: String,
    file_size: u64,
    chunk_size: u64,
    total_chunks: u64,
    file_sha256: Option<String>,
    completed_chunks: BTreeSet<u64>,
    updated_at_secs: u64,
}

impl TransferMeta {
    fn remaining_bytes(&self) -> u64 {
        let mut completed_bytes = 0u64;
        for &index in &self.completed_chunks {
            if index < self.total_chunks {
                let offset = index.saturating_mul(self.chunk_size);
                let chunk_len = self.file_size.saturating_sub(offset).min(self.chunk_size);
                completed_bytes = completed_bytes.saturating_add(chunk_len);
            }
        }
        self.file_size.saturating_sub(completed_bytes)
    }

    fn missing_chunk_count(&self) -> u64 {
        let valid_completed = self
            .completed_chunks
            .range(..self.total_chunks)
            .count() as u64;
        self.total_chunks.saturating_sub(valid_completed)
    }

    fn required_additional_space(&self, existing_part_len: u64) -> u64 {
        let remaining_chunks_bytes = self.remaining_bytes();
        let unallocated_bytes = self.file_size.saturating_sub(existing_part_len);
        remaining_chunks_bytes.min(unallocated_bytes)
    }
}

pub fn sanitize_relative_path(raw: &str) -> Result<PathBuf, StoreError> {
    if raw.is_empty() {
        return Err(StoreError::InvalidPath("path cannot be empty".to_string()));
    }
    if raw.contains('\0') || raw.bytes().any(|b| b < 0x20) {
        return Err(StoreError::InvalidPath(
            "path contains NUL or control characters".to_string(),
        ));
    }
    if raw.starts_with('/') || raw.starts_with('\\') {
        return Err(StoreError::InvalidPath(format!(
            "absolute or leading-slash path rejected: {raw}"
        )));
    }
    if raw.contains(':') {
        return Err(StoreError::InvalidPath(format!(
            "drive prefix or colon rejected: {raw}"
        )));
    }

    let mut clean = PathBuf::new();
    for segment in raw.split(|c| c == '/' || c == '\\') {
        if segment.is_empty() || segment == "." || segment == ".." {
            return Err(StoreError::InvalidPath(format!(
                "invalid path segment in: {raw}"
            )));
        }
        if segment.ends_with('.') || segment.ends_with(' ') {
            return Err(StoreError::InvalidPath(format!(
                "trailing dot or space rejected in segment: {segment}"
            )));
        }
        if segment
            .chars()
            .any(|c| matches!(c, '<' | '>' | ':' | '"' | '|' | '?' | '*'))
        {
            return Err(StoreError::InvalidPath(format!(
                "invalid filename character in segment: {segment}"
            )));
        }
        if is_windows_reserved_name(segment) {
            return Err(StoreError::InvalidPath(format!(
                "reserved Windows device name rejected: {segment}"
            )));
        }
        if segment.eq_ignore_ascii_case(TMP_DIR_NAME) {
            return Err(StoreError::InvalidPath(format!(
                "internal staging directory segment rejected: {segment}"
            )));
        }
        clean.push(segment);
    }

    if clean.as_os_str().is_empty() {
        return Err(StoreError::InvalidPath("path resolved to empty".to_string()));
    }

    Ok(clean)
}

fn is_windows_reserved_name(segment: &str) -> bool {
    let stem = segment.split('.').next().unwrap_or(segment);
    let upper = stem.to_ascii_uppercase();
    matches!(
        upper.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

fn validate_transfer_id(transfer_id: &str) -> Result<(), StoreError> {
    if transfer_id.is_empty() || transfer_id.len() > 128 {
        return Err(StoreError::InvalidPath(format!(
            "invalid transfer_id length: {}",
            transfer_id.len()
        )));
    }
    if !transfer_id
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    {
        return Err(StoreError::InvalidPath(format!(
            "invalid characters in transfer_id: {transfer_id}"
        )));
    }
    Ok(())
}

pub fn compute_quick_fingerprint(path: &Path) -> Result<String, StoreError> {
    let mut file = File::open(path)?;
    let file_size = file.metadata()?.len();
    let mut hasher = Sha256::new();

    if file_size <= QUICK_FP_WINDOW * 2 {
        let mut buf = vec![0u8; file_size as usize];
        file.read_exact(&mut buf)?;
        hasher.update(&buf);
    } else {
        let mut first = vec![0u8; QUICK_FP_WINDOW as usize];
        file.read_exact(&mut first)?;
        hasher.update(&first);

        file.seek(SeekFrom::Start(file_size - QUICK_FP_WINDOW))?;
        let mut last = vec![0u8; QUICK_FP_WINDOW as usize];
        file.read_exact(&mut last)?;
        hasher.update(&last);
    }

    hasher.update(file_size.to_be_bytes());
    Ok(hex::encode(hasher.finalize()))
}

pub fn compute_transfer_id(file_name: &str, file_size: u64, quick_fp: &str) -> String {
    let input = format!("{file_name}:{file_size}:{quick_fp}");
    let full_hex = hex::encode(Sha256::digest(input.as_bytes()));
    full_hex[..32].to_string()
}

pub fn offset_for_chunk(index: u64, chunk_size: u64) -> Result<u64, StoreError> {
    index.checked_mul(chunk_size).ok_or_else(|| {
        StoreError::InvalidPath(format!("chunk offset overflow: {index} * {chunk_size}"))
    })
}

pub struct TransferStore {
    save_dir: PathBuf,
    locks: Mutex<HashMap<String, Arc<Mutex<()>>>>,
    rename_lock: Mutex<()>,
}

impl TransferStore {
    pub fn new(save_dir: PathBuf) -> Self {
        Self {
            save_dir,
            locks: Mutex::new(HashMap::new()),
            rename_lock: Mutex::new(()),
        }
    }

    pub fn save_dir(&self) -> &Path {
        &self.save_dir
    }

    fn tmp_dir(&self) -> PathBuf {
        self.save_dir.join(TMP_DIR_NAME)
    }

    fn part_path(&self, transfer_id: &str) -> PathBuf {
        self.tmp_dir().join(format!("{transfer_id}.part"))
    }

    fn meta_path(&self, transfer_id: &str) -> PathBuf {
        self.tmp_dir().join(format!("{transfer_id}.meta.json"))
    }

    fn lock_for(&self, transfer_id: &str) -> Arc<Mutex<()>> {
        let mut map = self.locks.lock().expect("transfer locks mutex poisoned");
        Arc::clone(
            map.entry(transfer_id.to_string())
                .or_insert_with(|| Arc::new(Mutex::new(()))),
        )
    }

    pub fn init_transfer(
        &self,
        req: &TransferInitRequest,
    ) -> Result<TransferInitResponse, StoreError> {
        validate_transfer_id(&req.transfer_id)?;

        // Validate file_name is a single safe filename component
        let clean_name = sanitize_relative_path(&req.file_name)?;
        if clean_name.components().count() != 1 {
            return Err(StoreError::InvalidPath(format!(
                "file_name must be a single path component: {}",
                req.file_name
            )));
        }

        // Validate relative_path (fall back to file_name if relative_path equals file_name)
        let clean_rel = sanitize_relative_path(&req.relative_path)?;
        let normalized_rel = path_to_posix_string(&clean_rel);

        if req.chunk_size == 0 {
            return Err(StoreError::MetadataMismatch(
                "chunk_size must be greater than 0".to_string(),
            ));
        }

        let expected_total_chunks = if req.file_size == 0 {
            0
        } else {
            req.file_size.div_ceil(req.chunk_size)
        };
        if req.total_chunks != expected_total_chunks {
            return Err(StoreError::MetadataMismatch(format!(
                "total_chunks {} does not match expected {} for file_size {} and chunk_size {}",
                req.total_chunks, expected_total_chunks, req.file_size, req.chunk_size
            )));
        }

        fs::create_dir_all(&self.save_dir)?;
        fs::create_dir_all(self.tmp_dir())?;

        let lock = self.lock_for(&req.transfer_id);
        let _guard = lock.lock().expect("per-transfer mutex poisoned");

        let part_path = self.part_path(&req.transfer_id);
        let meta_path = self.meta_path(&req.transfer_id);

        if meta_path.exists() && part_path.exists() {
            let mut meta = read_meta(&meta_path)?;
            if meta.file_size != req.file_size
                || meta.chunk_size != req.chunk_size
                || meta.total_chunks != req.total_chunks
                || meta.relative_path != normalized_rel
            {
                return Err(StoreError::MetadataMismatch(format!(
                    "existing transfer {} has incompatible metadata",
                    req.transfer_id
                )));
            }

            let existing_part_len = fs::metadata(&part_path).map(|m| m.len()).unwrap_or(0);
            let required_space = meta.required_additional_space(existing_part_len);
            check_available_space(&self.save_dir, required_space)?;

            meta.updated_at_secs = unix_now_secs();
            write_meta_atomic(&meta_path, &meta)?;

            return Ok(TransferInitResponse {
                transfer_id: req.transfer_id.clone(),
                completed_chunks: meta.completed_chunks.iter().copied().collect(),
                accepted: true,
            });
        }

        check_available_space(&self.save_dir, req.file_size)?;

        // Create (or reset) the temporary .part file cleanly
        let _ = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(&part_path)?;

        let meta = TransferMeta {
            transfer_id: req.transfer_id.clone(),
            file_name: req.file_name.clone(),
            relative_path: normalized_rel,
            file_size: req.file_size,
            chunk_size: req.chunk_size,
            total_chunks: req.total_chunks,
            file_sha256: req.file_sha256.as_ref().map(|s| s.to_ascii_lowercase()),
            completed_chunks: BTreeSet::new(),
            updated_at_secs: unix_now_secs(),
        };
        write_meta_atomic(&meta_path, &meta)?;

        Ok(TransferInitResponse {
            transfer_id: req.transfer_id.clone(),
            completed_chunks: Vec::new(),
            accepted: true,
        })
    }

    pub fn write_chunk(
        &self,
        transfer_id: &str,
        index: u64,
        data: &[u8],
        expected_sha256: &str,
    ) -> Result<(), StoreError> {
        validate_transfer_id(transfer_id)?;

        // Verify SHA-256 outside the lock so concurrent chunk hashes run in parallel
        let actual_sha256 = hex::encode(Sha256::digest(data));
        if actual_sha256 != expected_sha256.to_ascii_lowercase() {
            return Err(StoreError::HashMismatch {
                expected: expected_sha256.to_string(),
                actual: actual_sha256,
            });
        }

        let lock = self.lock_for(transfer_id);
        let _guard = lock.lock().expect("per-transfer mutex poisoned");

        let meta_path = self.meta_path(transfer_id);
        let part_path = self.part_path(transfer_id);
        if !meta_path.exists() || !part_path.exists() {
            return Err(StoreError::NotFound(transfer_id.to_string()));
        }

        let mut meta = read_meta(&meta_path)?;
        if index >= meta.total_chunks {
            return Err(StoreError::InvalidChunkIndex {
                index,
                total: meta.total_chunks,
            });
        }

        let offset = offset_for_chunk(index, meta.chunk_size)?;
        let expected_len = meta.file_size.saturating_sub(offset).min(meta.chunk_size);
        if data.len() as u64 != expected_len {
            return Err(StoreError::MetadataMismatch(format!(
                "chunk {index} length mismatch: expected {expected_len}, got {}",
                data.len()
            )));
        }

        {
            let mut part_file = OpenOptions::new().write(true).open(&part_path)?;
            part_file.seek(SeekFrom::Start(offset))?;
            part_file.write_all(data)?;
            part_file.flush()?;
        }

        meta.completed_chunks.insert(index);
        meta.updated_at_secs = unix_now_secs();
        write_meta_atomic(&meta_path, &meta)?;

        Ok(())
    }

    pub fn complete_transfer(
        &self,
        transfer_id: &str,
        expected_file_sha256: Option<&str>,
    ) -> Result<PathBuf, StoreError> {
        validate_transfer_id(transfer_id)?;

        let lock = self.lock_for(transfer_id);
        let _guard = lock.lock().expect("per-transfer mutex poisoned");

        let meta_path = self.meta_path(transfer_id);
        let part_path = self.part_path(transfer_id);
        if !meta_path.exists() || !part_path.exists() {
            return Err(StoreError::NotFound(transfer_id.to_string()));
        }

        let meta = read_meta(&meta_path)?;

        let missing = meta.missing_chunk_count();
        if missing > 0 {
            return Err(StoreError::IncompleteTransfer {
                missing: usize::try_from(missing).unwrap_or(usize::MAX),
            });
        }

        let part_len = fs::metadata(&part_path)?.len();
        if part_len != meta.file_size {
            return Err(StoreError::MetadataMismatch(format!(
                "part file size {part_len} does not match expected {}",
                meta.file_size
            )));
        }

        let effective_hash = expected_file_sha256.or(meta.file_sha256.as_deref());
        if let Some(expected_hash) = effective_hash {
            let actual_hash = sha256_file(&part_path)?;
            if actual_hash != expected_hash.to_ascii_lowercase() {
                return Err(StoreError::HashMismatch {
                    expected: expected_hash.to_string(),
                    actual: actual_hash,
                });
            }
        }

        let rel_path = sanitize_relative_path(&meta.relative_path)?;
        let raw_target = self.save_dir.join(&rel_path);
        if let Some(parent) = raw_target.parent() {
            fs::create_dir_all(parent)?;
        }

        let final_path = {
            let _rename_guard = self.rename_lock.lock().expect("rename lock poisoned");
            let candidate = Self::resolve_non_colliding_path(&raw_target);
            fs::rename(&part_path, &candidate)?;
            candidate
        };

        let _ = fs::remove_file(&meta_path);

        Ok(final_path)
    }

    pub fn cleanup_stale(&self, max_age_secs: u64) -> Result<usize, StoreError> {
        let tmp_dir = self.tmp_dir();
        if !tmp_dir.exists() {
            return Ok(0);
        }

        let mut transfer_ids = BTreeSet::new();
        for entry in fs::read_dir(&tmp_dir)? {
            let entry = entry?;
            let name = entry.file_name();
            let Some(name_str) = name.to_str() else {
                continue;
            };
            if let Some(id) = name_str.strip_suffix(".meta.json") {
                if validate_transfer_id(id).is_ok() {
                    transfer_ids.insert(id.to_string());
                }
            } else if let Some(id) = name_str.strip_suffix(".part") {
                if validate_transfer_id(id).is_ok() {
                    transfer_ids.insert(id.to_string());
                }
            }
        }

        let now = SystemTime::now();
        let mut removed = 0usize;

        for id in transfer_ids {
            let lock = self.lock_for(&id);
            let _guard = lock.lock().expect("per-transfer mutex poisoned");

            let part_path = self.part_path(&id);
            let meta_path = self.meta_path(&id);

            let mut newest_mtime: Option<SystemTime> = None;
            for path in [&part_path, &meta_path] {
                if let Ok(md) = fs::metadata(path) {
                    if let Ok(modified) = md.modified() {
                        newest_mtime = Some(match newest_mtime {
                            Some(prev) if prev > modified => prev,
                            _ => modified,
                        });
                    }
                }
            }

            let Some(mtime) = newest_mtime else {
                continue;
            };

            let age_secs = now.duration_since(mtime).unwrap_or_default().as_secs();
            if age_secs > max_age_secs {
                let mut removed_any = false;
                if part_path.exists() && fs::remove_file(&part_path).is_ok() {
                    removed_any = true;
                }
                if meta_path.exists() && fs::remove_file(&meta_path).is_ok() {
                    removed_any = true;
                }
                if removed_any {
                    removed += 1;
                }
            }
        }

        Ok(removed)
    }

    pub fn resolve_non_colliding_path(target: &Path) -> PathBuf {
        if !target.exists() {
            return target.to_path_buf();
        }

        let parent = target.parent().unwrap_or_else(|| Path::new(""));
        let stem = target
            .file_stem()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_else(|| "file".to_string());
        let ext = target.extension().map(|e| e.to_string_lossy().into_owned());

        for counter in 1u64.. {
            let file_name = match &ext {
                Some(ext_str) => format!("{stem} ({counter}).{ext_str}"),
                None => format!("{stem} ({counter})"),
            };
            let candidate = parent.join(file_name);
            if !candidate.exists() {
                return candidate;
            }
        }

        unreachable!("u64 counter exhausted while resolving non-colliding path")
    }
}

fn check_available_space(dir: &Path, required: u64) -> Result<(), StoreError> {
    if required == 0 {
        return Ok(());
    }
    let available = fs2::available_space(dir)?;
    if available < required {
        return Err(StoreError::InsufficientSpace {
            required,
            available,
        });
    }
    Ok(())
}

fn path_to_posix_string(path: &Path) -> String {
    path.components()
        .map(|c| c.as_os_str().to_string_lossy().into_owned())
        .collect::<Vec<_>>()
        .join("/")
}

fn unix_now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn sha256_file(path: &Path) -> Result<String, StoreError> {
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

fn read_meta(path: &Path) -> Result<TransferMeta, StoreError> {
    let raw = fs::read_to_string(path)?;
    Ok(serde_json::from_str(&raw)?)
}

fn write_meta_atomic(dest: &Path, meta: &TransferMeta) -> Result<(), StoreError> {
    let bytes = serde_json::to_vec(meta)?;
    let parent = dest.parent().ok_or_else(|| {
        std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "metadata destination has no parent directory",
        )
    })?;
    fs::create_dir_all(parent)?;

    let file_name = dest
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("meta.json");
    let tmp_path = parent.join(format!(".{file_name}.{}.tmp", uuid::Uuid::new_v4()));

    {
        let mut f = File::create(&tmp_path)?;
        f.write_all(&bytes)?;
        f.sync_all()?;
    }

    if let Err(first_err) = fs::rename(&tmp_path, dest) {
        if dest.exists() {
            let _ = fs::remove_file(dest);
            if let Err(second_err) = fs::rename(&tmp_path, dest) {
                let _ = fs::remove_file(&tmp_path);
                return Err(second_err.into());
            }
        } else {
            let _ = fs::remove_file(&tmp_path);
            return Err(first_err.into());
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{CHUNK_SIZE, STALE_PART_MAX_AGE_SECS};
    use std::time::Duration;
    use tempfile::tempdir;

    fn sha256_hex(data: &[u8]) -> String {
        hex::encode(Sha256::digest(data))
    }

    #[test]
    fn test_sanitize_rejects_path_traversal_and_abs_paths() {
        let bad_paths = [
            "../evil.txt",
            "a/../../b",
            "/etc/passwd",
            "C:\\Windows\\a.dll",
            "foo\0bar",
            "",
            "\\leading\\path.txt",
            "dir/CON.txt",
            "dir/file?.txt",
            "dir/trailing.",
            ".localtransfer-tmp/foo.meta.json",
            ".localtransfer-tmp/foo.part",
            ".LOCALTRANSFER-TMP/evil.bin",
            "nested/.localtransfer-tmp/foo.part",
        ];
        for bad in bad_paths {
            assert!(
                matches!(sanitize_relative_path(bad), Err(StoreError::InvalidPath(_))),
                "expected InvalidPath for {bad:?}"
            );
        }

        let good = sanitize_relative_path("videos/2026/movie.mkv").expect("valid path");
        assert_eq!(
            good,
            PathBuf::from("videos").join("2026").join("movie.mkv")
        );
    }

    #[test]
    fn test_corrupted_chunk_rejected_and_retry_succeeds() {
        let dir = tempdir().expect("tempdir");
        let store = TransferStore::new(dir.path().to_path_buf());

        let chunk0 = b"hello localtransfer chunk zero!".to_vec();
        let req = TransferInitRequest {
            transfer_id: "tx_corrupt_001".to_string(),
            file_name: "note.txt".to_string(),
            relative_path: "note.txt".to_string(),
            file_size: chunk0.len() as u64,
            chunk_size: 1024,
            total_chunks: 1,
            file_sha256: Some(sha256_hex(&chunk0)),
        };

        let init = store.init_transfer(&req).expect("init");
        assert!(init.completed_chunks.is_empty());

        let expected_hash = sha256_hex(&chunk0);
        let mut corrupted = chunk0.clone();
        corrupted[0] ^= 0xFF;

        let err = store
            .write_chunk(&req.transfer_id, 0, &corrupted, &expected_hash)
            .expect_err("corrupted chunk must fail");
        assert!(matches!(err, StoreError::HashMismatch { .. }));

        // Chunk 0 must remain uncompleted after failed write
        let re_init = store.init_transfer(&req).expect("re-init");
        assert!(re_init.completed_chunks.is_empty());

        // Valid retry succeeds and completes cleanly
        store
            .write_chunk(&req.transfer_id, 0, &chunk0, &expected_hash)
            .expect("valid retry must succeed");
        let final_path = store
            .complete_transfer(&req.transfer_id, Some(&expected_hash))
            .expect("complete");
        assert_eq!(fs::read(&final_path).expect("read final"), chunk0);
    }

    #[test]
    fn test_chunk_offset_64bit_over_4gib() {
        assert_eq!(
            offset_for_chunk(1500, CHUNK_SIZE).expect("64-bit offset"),
            6_291_456_000u64
        );
        assert!(offset_for_chunk(u64::MAX, 2).is_err());
    }

    #[test]
    fn test_resume_skips_completed_chunks_and_completes_atomically() {
        let dir = tempdir().expect("tempdir");
        let store = TransferStore::new(dir.path().to_path_buf());

        let chunk_size = 16u64;
        let payload: Vec<u8> = (0u8..40u8).collect();
        let whole_hash = sha256_hex(&payload);
        let req = TransferInitRequest {
            transfer_id: "tx_resume_001".to_string(),
            file_name: "data.bin".to_string(),
            relative_path: "nested/data.bin".to_string(),
            file_size: payload.len() as u64,
            chunk_size,
            total_chunks: 3,
            file_sha256: Some(whole_hash.clone()),
        };

        let init1 = store.init_transfer(&req).expect("init 1");
        assert!(init1.completed_chunks.is_empty());

        // Write chunk 0 and chunk 2 (simulating out-of-order concurrent upload interrupted before chunk 1)
        let c0 = &payload[0..16];
        let c1 = &payload[16..32];
        let c2 = &payload[32..40];

        store
            .write_chunk(&req.transfer_id, 0, c0, &sha256_hex(c0))
            .expect("write c0");
        store
            .write_chunk(&req.transfer_id, 2, c2, &sha256_hex(c2))
            .expect("write c2");

        // Complete must fail while chunk 1 is missing
        assert!(matches!(
            store.complete_transfer(&req.transfer_id, Some(&whole_hash)),
            Err(StoreError::IncompleteTransfer { missing: 1 })
        ));

        // Resume init returns sorted completed chunks [0, 2]
        let init2 = store.init_transfer(&req).expect("resume init");
        assert_eq!(init2.completed_chunks, vec![0, 2]);

        // Upload only missing chunk 1 and complete
        store
            .write_chunk(&req.transfer_id, 1, c1, &sha256_hex(c1))
            .expect("write c1");
        let saved = store
            .complete_transfer(&req.transfer_id, Some(&whole_hash))
            .expect("complete");

        assert_eq!(saved, dir.path().join("nested").join("data.bin"));
        assert_eq!(fs::read(&saved).expect("read saved"), payload);
        assert!(!dir
            .path()
            .join(TMP_DIR_NAME)
            .join("tx_resume_001.part")
            .exists());
        assert!(!dir
            .path()
            .join(TMP_DIR_NAME)
            .join("tx_resume_001.meta.json")
            .exists());
    }

    #[test]
    fn test_collision_renaming_appends_numbered_suffix() {
        let dir = tempdir().expect("tempdir");

        let base_txt = dir.path().join("foo.txt");
        assert_eq!(TransferStore::resolve_non_colliding_path(&base_txt), base_txt);

        fs::write(&base_txt, b"v0").expect("write base");
        let first = TransferStore::resolve_non_colliding_path(&base_txt);
        assert_eq!(first, dir.path().join("foo (1).txt"));

        fs::write(&first, b"v1").expect("write v1");
        let second = TransferStore::resolve_non_colliding_path(&base_txt);
        assert_eq!(second, dir.path().join("foo (2).txt"));

        // Extensionless file
        let readme = dir.path().join("README");
        fs::write(&readme, b"doc").expect("write readme");
        assert_eq!(
            TransferStore::resolve_non_colliding_path(&readme),
            dir.path().join("README (1)")
        );
    }

    #[test]
    fn test_cleanup_stale_deletes_only_expired_parts() {
        let dir = tempdir().expect("tempdir");
        let store = TransferStore::new(dir.path().to_path_buf());

        let stale_req = TransferInitRequest {
            transfer_id: "tx_stale_001".to_string(),
            file_name: "old.bin".to_string(),
            relative_path: "old.bin".to_string(),
            file_size: 100,
            chunk_size: 100,
            total_chunks: 1,
            file_sha256: None,
        };
        let fresh_req = TransferInitRequest {
            transfer_id: "tx_fresh_001".to_string(),
            file_name: "new.bin".to_string(),
            relative_path: "new.bin".to_string(),
            file_size: 100,
            chunk_size: 100,
            total_chunks: 1,
            file_sha256: None,
        };

        store.init_transfer(&stale_req).expect("init stale");
        store.init_transfer(&fresh_req).expect("init fresh");

        let old_time = SystemTime::now() - Duration::from_secs(STALE_PART_MAX_AGE_SECS + 120);
        for suffix in [".part", ".meta.json"] {
            let p = dir
                .path()
                .join(TMP_DIR_NAME)
                .join(format!("tx_stale_001{suffix}"));
            let f = OpenOptions::new().write(true).open(&p).expect("open stale");
            f.set_modified(old_time).expect("set old mtime");
        }

        let removed = store
            .cleanup_stale(STALE_PART_MAX_AGE_SECS)
            .expect("cleanup stale");
        assert_eq!(removed, 1);

        assert!(!dir
            .path()
            .join(TMP_DIR_NAME)
            .join("tx_stale_001.part")
            .exists());
        assert!(!dir
            .path()
            .join(TMP_DIR_NAME)
            .join("tx_stale_001.meta.json")
            .exists());
        assert!(dir
            .path()
            .join(TMP_DIR_NAME)
            .join("tx_fresh_001.part")
            .exists());
        assert!(dir
            .path()
            .join(TMP_DIR_NAME)
            .join("tx_fresh_001.meta.json")
            .exists());
    }

    #[test]
    fn test_zero_byte_file_transfer_completes() {
        let dir = tempdir().expect("tempdir");
        let store = TransferStore::new(dir.path().to_path_buf());

        let empty_hash = sha256_hex(b"");
        let req = TransferInitRequest {
            transfer_id: "tx_empty_001".to_string(),
            file_name: "empty.txt".to_string(),
            relative_path: "empty.txt".to_string(),
            file_size: 0,
            chunk_size: CHUNK_SIZE,
            total_chunks: 0,
            file_sha256: Some(empty_hash.clone()),
        };

        let init = store.init_transfer(&req).expect("init empty");
        assert!(init.accepted);
        assert!(init.completed_chunks.is_empty());

        let saved = store
            .complete_transfer(&req.transfer_id, Some(&empty_hash))
            .expect("complete empty");
        assert_eq!(fs::read(&saved).expect("read empty"), b"");
    }

    #[test]
    fn test_quick_fingerprint_and_transfer_id_deterministic() {
        let dir = tempdir().expect("tempdir");

        // Small file (<= 128 KiB)
        let small = dir.path().join("small.bin");
        fs::write(&small, b"localtransfer-small-content").expect("write small");
        let fp1 = compute_quick_fingerprint(&small).expect("fp small");
        let fp2 = compute_quick_fingerprint(&small).expect("fp small 2");
        assert_eq!(fp1, fp2);
        assert_eq!(fp1.len(), 64);

        let tid = compute_transfer_id("small.bin", 27, &fp1);
        assert_eq!(tid.len(), 32);
        assert!(tid
            .chars()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));

        // Large file (> 128 KiB): modifying middle byte does not alter quick fingerprint,
        // modifying first or last 64 KiB does.
        let large = dir.path().join("large.bin");
        let mut bytes = vec![0x42u8; 200 * 1024];
        fs::write(&large, &bytes).expect("write large");
        let large_fp1 = compute_quick_fingerprint(&large).expect("fp large 1");

        bytes[100 * 1024] = 0x99;
        fs::write(&large, &bytes).expect("write large mid");
        let large_fp_mid = compute_quick_fingerprint(&large).expect("fp large mid");
        assert_eq!(large_fp1, large_fp_mid);

        bytes[200 * 1024 - 1] = 0x11;
        fs::write(&large, &bytes).expect("write large tail");
        let large_fp_tail = compute_quick_fingerprint(&large).expect("fp large tail");
        assert_ne!(large_fp1, large_fp_tail);
    }

    #[test]
    fn test_resume_space_calculation_bounds_by_existing_part_len() {
        let mut completed = BTreeSet::new();
        completed.insert(2); // Last chunk written out of order (8 bytes)

        let meta = TransferMeta {
            transfer_id: "tx_space_001".to_string(),
            file_name: "big.bin".to_string(),
            relative_path: "big.bin".to_string(),
            file_size: 40,
            chunk_size: 16,
            total_chunks: 3,
            file_sha256: None,
            completed_chunks: completed,
            updated_at_secs: 0,
        };

        // Chunks 0 (16B) + 1 (16B) are uncompleted = 32B remaining
        assert_eq!(meta.remaining_bytes(), 32);
        // When .part is empty (0B allocated), full remaining bytes are needed
        assert_eq!(meta.required_additional_space(0), 32);
        // When NTFS already zero-extended .part to full file_size (40B), 0 extra bytes are needed
        assert_eq!(meta.required_additional_space(40), 0);
        // When .part is partially allocated (e.g. 24B), required space is bounded by file_size - 24 = 16B
        assert_eq!(meta.required_additional_space(24), 16);
    }

    #[test]
    fn test_remaining_bytes_and_missing_count_are_o_completed_for_huge_total_chunks() {
        let mut completed = BTreeSet::new();
        completed.insert(0);
        completed.insert(9_999_999_999);
        completed.insert(10_000_000_000); // Out-of-range index must be ignored

        let meta = TransferMeta {
            transfer_id: "tx_huge_chunks".to_string(),
            file_name: "huge.bin".to_string(),
            relative_path: "huge.bin".to_string(),
            file_size: 10_000_000_000,
            chunk_size: 1,
            total_chunks: 10_000_000_000,
            file_sha256: None,
            completed_chunks: completed,
            updated_at_secs: 0,
        };

        assert_eq!(meta.remaining_bytes(), 9_999_999_998);
        assert_eq!(meta.missing_chunk_count(), 9_999_999_998);
    }
}
