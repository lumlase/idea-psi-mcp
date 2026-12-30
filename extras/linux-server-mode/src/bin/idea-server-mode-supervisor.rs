//! Supervisor wrapper for IntelliJ IDEA remote serverMode.

use std::env;
use std::fs;
use std::os::unix::process::CommandExt;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};
use std::thread;
use std::time::Duration;

use agent_idea_linux_server_mode::{home_dir, proc_uid_joined_cmdline_exists};
use regex::Regex;
use serde_json::Value;

fn lock_state_dir(idea_system_dir: &Path) -> PathBuf {
    idea_system_dir
        .parent()
        .unwrap_or_else(|| Path::new("."))
        .join(".idea-server-mode-stale-locks")
}

fn read_data_dir_name(product_info_path: &Path) -> Result<String, String> {
    let raw = fs::read_to_string(product_info_path)
        .map_err(|e| format!("failed to read {}: {e}", product_info_path.display()))?;
    let val: Value =
        serde_json::from_str(&raw).map_err(|e| format!("invalid product-info.json: {e}"))?;
    let name = val
        .get("dataDirectoryName")
        .and_then(Value::as_str)
        .ok_or("missing dataDirectoryName")?;
    let re = Regex::new(r"^[A-Za-z0-9._-]+$").unwrap();
    if !re.is_match(name) {
        return Err(format!("unsafe dataDirectoryName: {name}"));
    }
    Ok(name.to_string())
}

fn main() -> ExitCode {
    let home = home_dir();
    let idea_home = env::var_os("IDEA_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".local/share/JetBrains/Toolbox/apps/intellij-idea"));
    let idea_bin = env::var_os("AGENT_IDEA_BIN")
        .map(PathBuf::from)
        .unwrap_or_else(|| idea_home.join("bin/idea"));
    let product_info = idea_home.join("product-info.json");
    let lock_guard = env::var_os("AGENT_IDEA_LOCK_GUARD")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".local/libexec/idea-server-mode-lock-guard"));
    let pending_installer = env::var_os("AGENT_IDEA_PENDING_INSTALLER")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".local/libexec/idea-install-pending-plugin"));

    let data_dir = match read_data_dir_name(&product_info) {
        Ok(name) => name,
        Err(err) => {
            eprintln!("idea-server-mode-supervisor: {err}");
            return ExitCode::from(1);
        }
    };
    let cache_base = env::var_os("XDG_CACHE_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".cache"));
    let idea_system_dir = cache_base.join("JetBrains").join(&data_dir);
    let quarantine_root = lock_state_dir(&idea_system_dir);

    loop {
        let status = match Command::new(&lock_guard)
            .args([
                idea_system_dir.as_path(),
                quarantine_root.as_path(),
                idea_bin.as_path(),
            ])
            .status()
        {
            Ok(st) => st,
            Err(err) => {
                eprintln!("idea-server-mode-supervisor: lock guard failed: {err}");
                return ExitCode::from(1);
            }
        };
        match status.code() {
            Some(0) => break,
            Some(10) => thread::sleep(Duration::from_secs(5)),
            Some(code) => return ExitCode::from(code as u8),
            None => return ExitCode::from(1),
        }
    }

    let uid = unsafe { libc::getuid() };
    let expected_cmdline = format!("{} serverMode", idea_bin.display());
    while proc_uid_joined_cmdline_exists(uid, &expected_cmdline) {
        thread::sleep(Duration::from_secs(5));
    }

    if pending_installer.is_file() {
        match Command::new(&pending_installer).status() {
            Ok(st) if st.success() => {}
            Ok(st) => return ExitCode::from(st.code().unwrap_or(1) as u8),
            Err(err) => {
                eprintln!("idea-server-mode-supervisor: plugin installer failed: {err}");
                return ExitCode::from(1);
            }
        }
    }

    let err = Command::new(&idea_bin).arg("serverMode").exec();
    eprintln!("idea-server-mode-supervisor: exec failed: {err}");
    ExitCode::from(1)
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    #[test]
    fn lock_state_dir_is_sibling_of_idea_system_dir() {
        let system_dir = Path::new("/cache/JetBrains/IntelliJIdea2026.3");
        assert_eq!(
            lock_state_dir(system_dir),
            PathBuf::from("/cache/JetBrains/.idea-server-mode-stale-locks")
        );
    }

    #[test]
    fn read_data_dir_name_validates_pattern() {
        let dir = TempDir::new().unwrap();
        let valid = dir.path().join("valid.json");
        fs::write(&valid, r#"{"dataDirectoryName":"IntelliJIdea2026.3"}"#).unwrap();
        assert_eq!(read_data_dir_name(&valid).unwrap(), "IntelliJIdea2026.3");

        let bad = dir.path().join("bad.json");
        fs::write(&bad, r#"{"dataDirectoryName":"../escape"}"#).unwrap();
        assert!(read_data_dir_name(&bad).is_err());
    }
}
