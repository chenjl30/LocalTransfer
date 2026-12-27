use crate::protocol::{ClipboardEvent, MAX_CLIPBOARD_IMAGE_BYTES};
use arboard::{Clipboard, ImageData};
use base64::Engine as _;
use image::codecs::png::PngEncoder;
use image::{ExtendedColorType, ImageEncoder, ImageFormat};
use sha2::{Digest, Sha256};
use std::borrow::Cow;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

pub const ANTI_LOOP_WINDOW_MS: u64 = 2000;

#[derive(Debug, thiserror::Error)]
pub enum ClipboardError {
    #[error("clipboard access error: {0}")]
    Clipboard(String),
    #[error("image codec error: {0}")]
    Image(String),
    #[error("invalid base64 payload: {0}")]
    Base64(#[from] base64::DecodeError),
    #[error("invalid UTF-8 text payload: {0}")]
    Utf8(#[from] std::string::FromUtf8Error),
    #[error("unsupported clipboard content type: {0}")]
    UnsupportedContentType(String),
    #[error("clipboard payload size {size} exceeds maximum {max} bytes")]
    PayloadTooLarge { size: usize, max: usize },
    #[error("clipboard watcher error: {0}")]
    Watcher(String),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ClipboardPayload {
    Text(String),
    ImagePng(Vec<u8>),
}

#[derive(Debug)]
pub struct AntiLoopGuard {
    window: Duration,
    recent: HashMap<String, Instant>,
}

impl AntiLoopGuard {
    pub fn new(window_ms: u64) -> Self {
        Self {
            window: Duration::from_millis(window_ms),
            recent: HashMap::new(),
        }
    }

    pub fn record_applied(&mut self, hash: &str) {
        self.record_applied_at(hash, Instant::now());
    }

    pub fn record_applied_at(&mut self, hash: &str, now: Instant) {
        let window = self.window;
        self.recent
            .retain(|_, ts| now.saturating_duration_since(*ts) <= window);
        let trimmed = hash.trim();
        if !trimmed.is_empty() {
            self.recent.insert(trimmed.to_ascii_lowercase(), now);
        }
    }

    pub fn should_ignore(&self, hash: &str) -> bool {
        self.should_ignore_at(hash, Instant::now())
    }

    pub fn should_ignore_at(&self, hash: &str, now: Instant) -> bool {
        let key = hash.trim().to_ascii_lowercase();
        match self.recent.get(&key) {
            Some(recorded_at) => now.saturating_duration_since(*recorded_at) <= self.window,
            None => false,
        }
    }
}

pub fn sha256_hex(bytes: &[u8]) -> String {
    hex::encode(Sha256::digest(bytes))
}

fn encode_rgba_to_png(rgba: &[u8], width: u32, height: u32) -> Result<Vec<u8>, ClipboardError> {
    let mut png_bytes = Vec::new();
    let encoder = PngEncoder::new(&mut png_bytes);
    encoder
        .write_image(rgba, width, height, ExtendedColorType::Rgba8)
        .map_err(|e| ClipboardError::Image(e.to_string()))?;
    Ok(png_bytes)
}

pub fn read_system_clipboard() -> Result<Option<(ClipboardPayload, String)>, ClipboardError> {
    let mut clipboard =
        Clipboard::new().map_err(|e| ClipboardError::Clipboard(e.to_string()))?;

    match clipboard.get_text() {
        Ok(text) if !text.is_empty() => {
            let hash = sha256_hex(text.as_bytes());
            return Ok(Some((ClipboardPayload::Text(text), hash)));
        }
        Ok(_) => {}
        Err(arboard::Error::ContentNotAvailable) => {}
        Err(e) => return Err(ClipboardError::Clipboard(e.to_string())),
    }

    match clipboard.get_image() {
        Ok(img) if img.width > 0 && img.height > 0 => {
            let width = u32::try_from(img.width)
                .map_err(|_| ClipboardError::Image("image width overflow".to_string()))?;
            let height = u32::try_from(img.height)
                .map_err(|_| ClipboardError::Image("image height overflow".to_string()))?;
            let png_bytes = encode_rgba_to_png(img.bytes.as_ref(), width, height)?;
            if png_bytes.len() > MAX_CLIPBOARD_IMAGE_BYTES {
                return Err(ClipboardError::PayloadTooLarge {
                    size: png_bytes.len(),
                    max: MAX_CLIPBOARD_IMAGE_BYTES,
                });
            }
            let hash = sha256_hex(&png_bytes);
            Ok(Some((ClipboardPayload::ImagePng(png_bytes), hash)))
        }
        Ok(_) | Err(arboard::Error::ContentNotAvailable) => Ok(None),
        Err(e) => Err(ClipboardError::Clipboard(e.to_string())),
    }
}

pub fn set_system_clipboard_text(
    guard: &Mutex<AntiLoopGuard>,
    text: &str,
) -> Result<(), ClipboardError> {
    let hash = sha256_hex(text.as_bytes());
    {
        let mut g = guard.lock().expect("anti_loop mutex poisoned");
        g.record_applied(&hash);
    }
    let mut clipboard =
        Clipboard::new().map_err(|e| ClipboardError::Clipboard(e.to_string()))?;
    clipboard
        .set_text(text.to_string())
        .map_err(|e| ClipboardError::Clipboard(e.to_string()))?;
    Ok(())
}

pub fn apply_remote_clipboard(
    guard: &Mutex<AntiLoopGuard>,
    event: &ClipboardEvent,
) -> Result<(), ClipboardError> {
    let decoded = base64::engine::general_purpose::STANDARD.decode(event.payload_base64.as_bytes())?;
    if decoded.len() > MAX_CLIPBOARD_IMAGE_BYTES {
        return Err(ClipboardError::PayloadTooLarge {
            size: decoded.len(),
            max: MAX_CLIPBOARD_IMAGE_BYTES,
        });
    }

    match event.content_type.as_str() {
        "text/plain" => {
            let text = String::from_utf8(decoded)?;
            let actual_hash = sha256_hex(text.as_bytes());
            {
                let mut g = guard.lock().expect("anti_loop mutex poisoned");
                g.record_applied(&actual_hash);
                if !event.content_hash.is_empty() {
                    g.record_applied(&event.content_hash);
                }
            }
            let mut clipboard =
                Clipboard::new().map_err(|e| ClipboardError::Clipboard(e.to_string()))?;
            clipboard
                .set_text(text)
                .map_err(|e| ClipboardError::Clipboard(e.to_string()))?;
            Ok(())
        }
        "image/png" => {
            let decoded_hash = sha256_hex(&decoded);
            let dyn_img = image::load_from_memory_with_format(&decoded, ImageFormat::Png)
                .map_err(|e| ClipboardError::Image(e.to_string()))?;
            let rgba = dyn_img.to_rgba8();
            let width = rgba.width();
            let height = rgba.height();
            let raw_rgba = rgba.into_raw();

            // Precompute the local PNG re-encoding hash so when WM_CLIPBOARDUPDATE triggers
            // read_system_clipboard(), the resulting PNG SHA-256 is suppressed even if the
            // remote sender used a different PNG encoder/compression level.
            let reencoded_hash = encode_rgba_to_png(&raw_rgba, width, height)
                .ok()
                .map(|bytes| sha256_hex(&bytes));

            {
                let mut g = guard.lock().expect("anti_loop mutex poisoned");
                g.record_applied(&decoded_hash);
                if !event.content_hash.is_empty() {
                    g.record_applied(&event.content_hash);
                }
                if let Some(ref re_hash) = reencoded_hash {
                    g.record_applied(re_hash);
                }
            }

            let mut clipboard =
                Clipboard::new().map_err(|e| ClipboardError::Clipboard(e.to_string()))?;
            let image_data = ImageData {
                width: width as usize,
                height: height as usize,
                bytes: Cow::Owned(raw_rgba),
            };
            clipboard
                .set_image(image_data)
                .map_err(|e| ClipboardError::Clipboard(e.to_string()))?;
            Ok(())
        }
        other => Err(ClipboardError::UnsupportedContentType(other.to_string())),
    }
}

#[cfg(windows)]
pub fn start_clipboard_watcher(
    on_change: Arc<dyn Fn() + Send + Sync>,
) -> Result<(), ClipboardError> {
    use std::cell::RefCell;
    use std::ptr;
    use std::sync::mpsc;
    use windows_sys::Win32::Foundation::{
        GetLastError, ERROR_CLASS_ALREADY_EXISTS, HWND, LPARAM, LRESULT, WPARAM,
    };
    use windows_sys::Win32::System::DataExchange::{
        AddClipboardFormatListener, RemoveClipboardFormatListener,
    };
    use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetMessageW,
        PostQuitMessage, RegisterClassW, TranslateMessage, HWND_MESSAGE, MSG, WM_CLIPBOARDUPDATE,
        WM_DESTROY, WNDCLASSW,
    };

    thread_local! {
        static WATCHER_CALLBACK: RefCell<Option<Arc<dyn Fn() + Send + Sync>>> = const { RefCell::new(None) };
    }

    unsafe extern "system" fn clipboard_wnd_proc(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_CLIPBOARDUPDATE => {
                let callback = WATCHER_CALLBACK.with(|cell| cell.borrow().clone());
                if let Some(cb) = callback {
                    let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(move || {
                        (cb)();
                    }));
                }
                0
            }
            WM_DESTROY => {
                let _ = RemoveClipboardFormatListener(hwnd);
                PostQuitMessage(0);
                0
            }
            _ => DefWindowProcW(hwnd, msg, wparam, lparam),
        }
    }

    let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<(), String>>(1);

    std::thread::Builder::new()
        .name("localtransfer-clipboard-watcher".to_string())
        .spawn(move || {
            WATCHER_CALLBACK.with(|cell| {
                *cell.borrow_mut() = Some(on_change);
            });

            unsafe {
                let hinstance = GetModuleHandleW(ptr::null());
                let class_name: Vec<u16> = "LocalTransferClipboardWatcher\0"
                    .encode_utf16()
                    .collect();

                let wnd_class = WNDCLASSW {
                    style: 0,
                    lpfnWndProc: Some(clipboard_wnd_proc),
                    cbClsExtra: 0,
                    cbWndExtra: 0,
                    hInstance: hinstance,
                    hIcon: ptr::null_mut(),
                    hCursor: ptr::null_mut(),
                    hbrBackground: ptr::null_mut(),
                    lpszMenuName: ptr::null(),
                    lpszClassName: class_name.as_ptr(),
                };

                if RegisterClassW(&wnd_class) == 0 {
                    let err = GetLastError();
                    if err != ERROR_CLASS_ALREADY_EXISTS {
                        let _ = ready_tx.send(Err(format!(
                            "RegisterClassW failed with Win32 error {err}"
                        )));
                        return;
                    }
                }

                let hwnd = CreateWindowExW(
                    0,
                    class_name.as_ptr(),
                    ptr::null(),
                    0,
                    0,
                    0,
                    0,
                    0,
                    HWND_MESSAGE,
                    ptr::null_mut(),
                    hinstance,
                    ptr::null(),
                );

                if hwnd.is_null() {
                    let err = GetLastError();
                    let _ = ready_tx.send(Err(format!(
                        "CreateWindowExW(HWND_MESSAGE) failed with Win32 error {err}"
                    )));
                    return;
                }

                if AddClipboardFormatListener(hwnd) == 0 {
                    let err = GetLastError();
                    let _ = DestroyWindow(hwnd);
                    let _ = ready_tx.send(Err(format!(
                        "AddClipboardFormatListener failed with Win32 error {err}"
                    )));
                    return;
                }

                let _ = ready_tx.send(Ok(()));

                let mut msg: MSG = std::mem::zeroed();
                while GetMessageW(&mut msg, ptr::null_mut(), 0, 0) > 0 {
                    TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }

                let _ = RemoveClipboardFormatListener(hwnd);
                let _ = DestroyWindow(hwnd);
            }

            WATCHER_CALLBACK.with(|cell| {
                *cell.borrow_mut() = None;
            });
        })
        .map_err(|e| ClipboardError::Watcher(format!("failed to spawn watcher thread: {e}")))?;

    match ready_rx.recv() {
        Ok(Ok(())) => Ok(()),
        Ok(Err(msg)) => Err(ClipboardError::Watcher(msg)),
        Err(e) => Err(ClipboardError::Watcher(format!(
            "watcher thread exited before initialization: {e}"
        ))),
    }
}

#[cfg(not(windows))]
pub fn start_clipboard_watcher(
    _on_change: Arc<dyn Fn() + Send + Sync>,
) -> Result<(), ClipboardError> {
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_anti_loop_suppresses_same_hash_within_2s_and_allows_different_hash() {
        let mut guard = AntiLoopGuard::new(ANTI_LOOP_WINDOW_MS);
        let t0 = Instant::now();
        let hash_a = sha256_hex(b"hello from android");
        let hash_b = sha256_hex(b"different local copy");

        guard.record_applied_at(&hash_a, t0);

        // Same hash (even with uppercase hex) is suppressed within 2000ms
        assert!(guard.should_ignore_at(&hash_a, t0));
        assert!(guard.should_ignore_at(&hash_a.to_ascii_uppercase(), t0 + Duration::from_millis(500)));
        assert!(guard.should_ignore_at(&hash_a, t0 + Duration::from_millis(ANTI_LOOP_WINDOW_MS)));

        // Different hash is never suppressed
        assert!(!guard.should_ignore_at(&hash_b, t0));
        assert!(!guard.should_ignore_at(&hash_b, t0 + Duration::from_millis(100)));
    }

    #[test]
    fn test_anti_loop_expires_after_window() {
        let mut guard = AntiLoopGuard::new(ANTI_LOOP_WINDOW_MS);
        let t0 = Instant::now();
        let hash_a = sha256_hex(b"expiring clipboard entry");

        guard.record_applied_at(&hash_a, t0);

        // Just before expiration -> suppressed
        assert!(guard.should_ignore_at(&hash_a, t0 + Duration::from_millis(ANTI_LOOP_WINDOW_MS - 1)));
        // After expiration -> allowed again
        assert!(!guard.should_ignore_at(&hash_a, t0 + Duration::from_millis(ANTI_LOOP_WINDOW_MS + 1)));
    }
}
