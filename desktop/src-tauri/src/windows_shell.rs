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
}
