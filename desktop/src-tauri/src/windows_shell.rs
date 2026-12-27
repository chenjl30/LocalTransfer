use std::path::{Path, PathBuf};
use std::process::Command;

#[cfg(windows)]
const FILE_SHELL_KEY: &str = r"Software\Classes\*\shell\LocalTransfer";
#[cfg(windows)]
const DIR_SHELL_KEY: &str = r"Software\Classes\Directory\shell\LocalTransfer";
#[cfg(windows)]
const MENU_DISPLAY_TEXT: &str = "通过 LocalTransfer 发送";

#[derive(Debug, thiserror::Error)]
pub enum ShellError {
    #[error("I/O or registry error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid executable path: {0}")]
    InvalidExePath(String),
    #[error("Windows shell/COM error: {0}")]
    Com(String),
}

/// Ensures Windows 10/11 recognizes this portable executable for native Toast notifications
/// by setting the process AUMID, writing HKCU AppUserModelId metadata, and creating/updating
/// a per-user Start Menu shortcut stamped with `System.AppUserModel.ID`.
#[cfg(windows)]
pub fn ensure_windows_notification_registration(
    app_id: &str,
    display_name: &str,
    exe_path: &Path,
) -> Result<(), ShellError> {
    use windows::core::{Interface, GUID, PCWSTR};
    use windows::Win32::Foundation::PROPERTYKEY;
    use windows::Win32::System::Com::StructuredStorage::PROPVARIANT;
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoUninitialize, IPersistFile, CLSCTX_INPROC_SERVER,
        COINIT_APARTMENTTHREADED,
    };
    use windows::Win32::UI::Shell::PropertiesSystem::IPropertyStore;
    use windows::Win32::UI::Shell::{
        IShellLinkW, SetCurrentProcessExplicitAppUserModelID, ShellLink,
    };
    use winreg::enums::HKEY_CURRENT_USER;
    use winreg::RegKey;

    const PKEY_APP_USER_MODEL_ID: PROPERTYKEY = PROPERTYKEY {
        fmtid: GUID::from_u128(0x9F4C2855_9F79_4B39_A8D0_E1D42DE1D5F3),
        pid: 5,
    };

    fn to_wide(s: &str) -> Vec<u16> {
        s.encode_utf16().chain(std::iter::once(0)).collect()
    }

    let exe_str = exe_path
        .to_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            ShellError::InvalidExePath(format!(
                "executable path is empty or non-UTF8: {}",
                exe_path.display()
            ))
        })?;

    // 1. Register AUMID display metadata under HKCU (no admin required)
    let hkcu = RegKey::predef(HKEY_CURRENT_USER);
    let aumid_key_path = format!(r"Software\Classes\AppUserModelId\{app_id}");
    if let Ok((aumid_key, _)) = hkcu.create_subkey(&aumid_key_path) {
        let _ = aumid_key.set_value("DisplayName", &display_name);
        let _ = aumid_key.set_value("ShowInSettings", &1u32);
    }

    // 2. Bind running process to the explicit AUMID
    let app_id_wide = to_wide(app_id);
    unsafe {
        let _ = SetCurrentProcessExplicitAppUserModelID(PCWSTR(app_id_wide.as_ptr()));
    }

    // 3. Create or refresh Start Menu Programs shortcut with System.AppUserModel.ID
    let appdata = std::env::var("APPDATA").map_err(|_| {
        ShellError::Io(std::io::Error::new(
            std::io::ErrorKind::NotFound,
            "APPDATA environment variable not set",
        ))
    })?;
    let programs_dir = PathBuf::from(appdata)
        .join("Microsoft")
        .join("Windows")
        .join("Start Menu")
        .join("Programs");
    std::fs::create_dir_all(&programs_dir)?;
    let shortcut_path = programs_dir.join(format!("{display_name}.lnk"));
    let shortcut_str = shortcut_path.to_str().ok_or_else(|| {
        ShellError::InvalidExePath(format!(
            "shortcut path is non-UTF8: {}",
            shortcut_path.display()
        ))
    })?;

    let exe_wide = to_wide(exe_str);
    let work_dir_wide = exe_path
        .parent()
        .and_then(|p| p.to_str())
        .map(to_wide);
    let desc_wide = to_wide(display_name);
    let shortcut_wide = to_wide(shortcut_str);

    unsafe {
        let hr = CoInitializeEx(None, COINIT_APARTMENTTHREADED);
        let should_uninit = hr.is_ok();

        let result: Result<(), ShellError> = (|| {
            let link: IShellLinkW = CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER)
                .map_err(|e| ShellError::Com(format!("CoCreateInstance(ShellLink): {e}")))?;

            link.SetPath(PCWSTR(exe_wide.as_ptr()))
                .map_err(|e| ShellError::Com(format!("IShellLinkW::SetPath: {e}")))?;
            if let Some(ref wd) = work_dir_wide {
                link.SetWorkingDirectory(PCWSTR(wd.as_ptr()))
                    .map_err(|e| ShellError::Com(format!("IShellLinkW::SetWorkingDirectory: {e}")))?;
            }
            link.SetDescription(PCWSTR(desc_wide.as_ptr()))
                .map_err(|e| ShellError::Com(format!("IShellLinkW::SetDescription: {e}")))?;
            link.SetIconLocation(PCWSTR(exe_wide.as_ptr()), 0)
                .map_err(|e| ShellError::Com(format!("IShellLinkW::SetIconLocation: {e}")))?;

            let store: IPropertyStore = link
                .cast()
                .map_err(|e| ShellError::Com(format!("cast IPropertyStore: {e}")))?;
            let prop_val = PROPVARIANT::from(app_id);
            store
                .SetValue(&PKEY_APP_USER_MODEL_ID, &prop_val)
                .map_err(|e| ShellError::Com(format!("IPropertyStore::SetValue: {e}")))?;
            store
                .Commit()
                .map_err(|e| ShellError::Com(format!("IPropertyStore::Commit: {e}")))?;

            let persist: IPersistFile = link
                .cast()
                .map_err(|e| ShellError::Com(format!("cast IPersistFile: {e}")))?;
            persist
                .Save(PCWSTR(shortcut_wide.as_ptr()), true)
                .map_err(|e| ShellError::Com(format!("IPersistFile::Save: {e}")))?;

            Ok(())
        })();

        if should_uninit {
            CoUninitialize();
        }
        result
    }
}

#[cfg(not(windows))]
pub fn ensure_windows_notification_registration(
    _app_id: &str,
    _display_name: &str,
    _exe_path: &Path,
) -> Result<(), ShellError> {
    Ok(())
}

fn xml_escape(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            _ => out.push(ch),
        }
    }
    out
}

pub fn build_toast_xml(title: &str, lines: &[&str]) -> String {
    let mut xml = String::from(r#"<toast><visual><binding template="ToastGeneric">"#);
    xml.push_str("<text>");
    xml.push_str(&xml_escape(title));
    xml.push_str("</text>");
    for line in lines {
        if !line.is_empty() {
            xml.push_str("<text>");
            xml.push_str(&xml_escape(line));
            xml.push_str("</text>");
        }
    }
    xml.push_str("</binding></visual></toast>");
    xml
}

/// Shows a native Windows 10/11 Toast notification using WinRT `ToastNotification`.
/// When `target_path` is provided, clicking the toast directly opens Windows Explorer
/// at that file (selected) or directory while the tray daemon is running.
#[cfg(windows)]
pub fn show_clickable_windows_toast(
    app_id: &str,
    title: &str,
    lines: &[&str],
    target_path: Option<PathBuf>,
) -> Result<(), ShellError> {
    use windows::core::{HSTRING, IInspectable};
    use windows::Data::Xml::Dom::XmlDocument;
    use windows::Foundation::TypedEventHandler;
    use windows::UI::Notifications::{ToastNotification, ToastNotificationManager};

    let xml_str = build_toast_xml(title, lines);
    let xml_doc = XmlDocument::new()
        .map_err(|e| ShellError::Com(format!("XmlDocument::new: {e}")))?;
    xml_doc
        .LoadXml(&HSTRING::from(xml_str))
        .map_err(|e| ShellError::Com(format!("XmlDocument::LoadXml: {e}")))?;

    let toast = ToastNotification::CreateToastNotification(&xml_doc)
        .map_err(|e| ShellError::Com(format!("ToastNotification::CreateToastNotification: {e}")))?;

    if let Some(path) = target_path {
        let handler = TypedEventHandler::<ToastNotification, IInspectable>::new(
            move |_sender, _args| {
                if let Err(err) = open_file_location(&path) {
                    eprintln!("LocalTransfer: failed to open path on toast click: {err}");
                }
                Ok(())
            },
        );
        toast
            .Activated(&handler)
            .map_err(|e| ShellError::Com(format!("ToastNotification::Activated: {e}")))?;
    }

    let notifier = ToastNotificationManager::CreateToastNotifierWithId(&HSTRING::from(app_id))
        .map_err(|e| ShellError::Com(format!("CreateToastNotifierWithId: {e}")))?;
    notifier
        .Show(&toast)
        .map_err(|e| ShellError::Com(format!("ToastNotifier::Show: {e}")))?;

    Ok(())
}

#[cfg(not(windows))]
pub fn show_clickable_windows_toast(
    _app_id: &str,
    _title: &str,
    _lines: &[&str],
    _target_path: Option<PathBuf>,
) -> Result<(), ShellError> {
    Err(ShellError::Com(
        "clickable Windows Toast API is only available on Windows".to_string(),
    ))
}

#[cfg(windows)]
pub fn set_context_menu_enabled(enabled: bool, exe_path: &Path) -> Result<(), ShellError> {
    use winreg::enums::HKEY_CURRENT_USER;
    use winreg::RegKey;

    let hkcu = RegKey::predef(HKEY_CURRENT_USER);
    let keys = [FILE_SHELL_KEY, DIR_SHELL_KEY];

    if enabled {
        let exe_str = exe_path
            .to_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                ShellError::InvalidExePath(format!(
                    "executable path is empty or non-UTF8: {}",
                    exe_path.display()
                ))
            })?;
        let command_value = format!("\"{exe_str}\" --send \"%1\"");
        let icon_value = format!("\"{exe_str}\",0");

        for base_path in keys {
            let (shell_key, _) = hkcu.create_subkey(base_path)?;
            shell_key.set_value("", &MENU_DISPLAY_TEXT)?;
            shell_key.set_value("Icon", &icon_value)?;

            let (cmd_key, _) = shell_key.create_subkey("command")?;
            cmd_key.set_value("", &command_value)?;
        }
    } else {
        for base_path in keys {
            match hkcu.delete_subkey_all(base_path) {
                Ok(()) => {}
                Err(err) if err.kind() == std::io::ErrorKind::NotFound => {}
                Err(err) => return Err(err.into()),
            }
        }
    }

    Ok(())
}

#[cfg(not(windows))]
pub fn set_context_menu_enabled(_enabled: bool, _exe_path: &Path) -> Result<(), ShellError> {
    Ok(())
}

#[cfg(windows)]
pub fn is_context_menu_enabled() -> bool {
    use winreg::enums::HKEY_CURRENT_USER;
    use winreg::RegKey;

    let hkcu = RegKey::predef(HKEY_CURRENT_USER);
    hkcu.open_subkey(FILE_SHELL_KEY).is_ok() && hkcu.open_subkey(DIR_SHELL_KEY).is_ok()
}

#[cfg(not(windows))]
pub fn is_context_menu_enabled() -> bool {
    false
}

pub fn open_directory(path: &Path) -> Result<(), ShellError> {
    let target = if path.is_file() {
        path.parent().unwrap_or(path)
    } else {
        if !path.exists() {
            std::fs::create_dir_all(path)?;
        }
        path
    };

    #[cfg(windows)]
    {
        Command::new("explorer.exe").arg(target).spawn()?;
    }

    #[cfg(target_os = "macos")]
    {
        Command::new("open").arg(target).spawn()?;
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        Command::new("xdg-open").arg(target).spawn()?;
    }

    Ok(())
}

pub fn open_file_location(path: &Path) -> Result<(), ShellError> {
    if path.is_file() {
        #[cfg(windows)]
        {
            Command::new("explorer.exe")
                .arg("/select,")
                .arg(path)
                .spawn()?;
            return Ok(());
        }

        #[cfg(not(windows))]
        {
            let parent = path.parent().unwrap_or(path);
            return open_directory(parent);
        }
    }

    if path.is_dir() {
        return open_directory(path);
    }

    // Never call create_dir_all on a missing/deleted file path; fall back to the nearest existing ancestor directory.
    let existing_dir = resolve_existing_parent_dir(path).ok_or_else(|| {
        ShellError::Io(std::io::Error::new(
            std::io::ErrorKind::NotFound,
            format!("no existing parent directory for {}", path.display()),
        ))
    })?;
    open_directory(&existing_dir)
}

pub(crate) fn resolve_existing_parent_dir(path: &Path) -> Option<PathBuf> {
    let mut current = path.parent();
    while let Some(dir) = current {
        if dir.is_dir() {
            return Some(dir.to_path_buf());
        }
        current = dir.parent();
    }
    None
}

/// Extract file/directory paths passed via `--send <path>` or `--send=<path>` CLI arguments.
pub fn parse_send_args(args: &[String]) -> Vec<PathBuf> {
    let mut paths = Vec::new();
    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if arg == "--send" {
            i += 1;
            while i < args.len() {
                let next = &args[i];
                if next.starts_with("--") {
                    break;
                }
                if !next.trim().is_empty() {
                    paths.push(PathBuf::from(next));
                }
                i += 1;
            }
            continue;
        }
        if let Some(rest) = arg.strip_prefix("--send=") {
            if !rest.trim().is_empty() {
                paths.push(PathBuf::from(rest));
            }
        }
        i += 1;
    }
    paths
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_send_args_extracts_multiple_paths() {
        let args = vec![
            "localtransfer.exe".to_string(),
            "--send".to_string(),
            r"C:\Users\Chen\movie.mkv".to_string(),
            "--send".to_string(),
            r"D:\Photos\Album 2026".to_string(),
            r"--send=C:\temp\notes.txt".to_string(),
        ];
        let parsed = parse_send_args(&args);
        assert_eq!(
            parsed,
            vec![
                PathBuf::from(r"C:\Users\Chen\movie.mkv"),
                PathBuf::from(r"D:\Photos\Album 2026"),
                PathBuf::from(r"C:\temp\notes.txt"),
            ]
        );

        // Multiple paths following a single --send flag
        let multi = vec![
            "localtransfer.exe".to_string(),
            "--send".to_string(),
            "a.bin".to_string(),
            "b.bin".to_string(),
            "--other-flag".to_string(),
            "ignored.bin".to_string(),
        ];
        assert_eq!(
            parse_send_args(&multi),
            vec![PathBuf::from("a.bin"), PathBuf::from("b.bin")]
        );

        // Plain launch without --send
        assert!(parse_send_args(&["localtransfer.exe".to_string()]).is_empty());
    }

    #[test]
    fn test_resolve_existing_parent_dir_never_creates_missing_file_folder() {
        let dir = tempfile::tempdir().expect("tempdir");
        let deleted_file = dir.path().join("photo.jpg");
        assert!(!deleted_file.exists());

        let resolved = resolve_existing_parent_dir(&deleted_file);
        assert_eq!(resolved.as_deref(), Some(dir.path()));
        assert!(
            !deleted_file.exists(),
            "resolving missing file location must not create a directory named after the file"
        );

        let nested_deleted = dir.path().join("removed_album").join("photo.jpg");
        let resolved_nested = resolve_existing_parent_dir(&nested_deleted);
        assert_eq!(resolved_nested.as_deref(), Some(dir.path()));
        assert!(!dir.path().join("removed_album").exists());
    }

    #[test]
    fn test_build_toast_xml_escapes_special_characters() {
        let xml = build_toast_xml(
            "收到新文件（来自 A&B）",
            &["report <final> \"v1\" 'ok'.pdf · 1.5 MB", "点击打开保存位置"],
        );
        assert!(xml.contains("收到新文件（来自 A&amp;B）"));
        assert!(xml.contains("report &lt;final&gt; &quot;v1&quot; &apos;ok&apos;.pdf · 1.5 MB"));
        assert!(xml.contains("点击打开保存位置"));
        assert!(xml.starts_with("<toast>"));
        assert!(xml.ends_with("</toast>"));
    }
}
