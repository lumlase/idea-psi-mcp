//! Apply the verified pending plugin only after IDEA has already stopped. Never restarts IDEA.

use std::env;
use std::fs;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use agent_idea_linux_server_mode::{FlockGuard, home_dir, proc_uid_comm_exists, sha256_file};
use regex::Regex;
use serde_json::Value;
use tempfile::NamedTempFile;
use zip::ZipArchive;

const FALLBACK_DATA_DIR: &str = "IntelliJIdea2026.3";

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

fn default_target_from_product_info(
    product_info_path: &Path,
    share_jetbrains_base: &Path,
) -> PathBuf {
    let data_dir =
        read_data_dir_name(product_info_path).unwrap_or_else(|_| FALLBACK_DATA_DIR.to_string());
    share_jetbrains_base
        .join(data_dir)
        .join("agent-idea/lib/agent-idea.jar")
}

fn apply_pending(
    root: &Path,
    state_base: &Path,
    target: &Path,
    idea_running_check: &dyn Fn() -> bool,
) -> Result<Option<String>, String> {
    let manifest = root.join("pending-plugin.json");
    if !manifest.exists() {
        return Ok(None);
    }

    let _lock = FlockGuard::lock_exclusive(&root.join("install.lock"))
        .map_err(|e| format!("Failed to lock install.lock: {e}"))?;

    if idea_running_check() {
        return Ok(Some(
            "Pending IDEA plugin preserved: backend is running".to_string(),
        ));
    }

    let raw = fs::read_to_string(&manifest)
        .map_err(|e| format!("Failed to read pending-plugin.json: {e}"))?;
    let meta: Value =
        serde_json::from_str(&raw).map_err(|e| format!("Invalid pending-plugin.json: {e}"))?;
    let version = meta
        .get("version")
        .and_then(Value::as_str)
        .unwrap_or("0.1.54");
    let default_cand = root.join(format!("agent-idea-{version}.jar"));
    let candidate = meta
        .get("candidatePath")
        .and_then(Value::as_str)
        .map(PathBuf::from)
        .unwrap_or(default_cand);

    let canon_cand = fs::canonicalize(&candidate)
        .map_err(|_| "Pending candidate outside local state".to_string())?;
    let canon_base = fs::canonicalize(state_base)
        .map_err(|_| "Pending candidate outside local state".to_string())?;
    if !canon_cand.starts_with(&canon_base) {
        return Err("Pending candidate outside local state".to_string());
    }

    let expected_cand_sha = meta
        .get("candidateSha256")
        .and_then(Value::as_str)
        .ok_or("Missing candidateSha256")?;
    let expected_before_sha = meta
        .get("installedBeforeSha256")
        .and_then(Value::as_str)
        .ok_or("Missing installedBeforeSha256")?;

    let cand_sha =
        sha256_file(&canon_cand).map_err(|e| format!("Failed to hash candidate: {e}"))?;
    if cand_sha != expected_cand_sha {
        return Err("Pending IDEA plugin checksum mismatch".to_string());
    }

    let target_sha =
        sha256_file(target).map_err(|e| format!("Failed to hash target plugin: {e}"))?;
    if target_sha == expected_cand_sha {
        fs::rename(&manifest, root.join("applied-plugin.json"))
            .map_err(|e| format!("Failed to mark applied-plugin.json: {e}"))?;
        return Ok(None);
    }
    if target_sha != expected_before_sha {
        return Err("Installed IDEA plugin changed; preserve newer owner update".to_string());
    }

    let cand_file =
        fs::File::open(&canon_cand).map_err(|e| format!("Failed to open candidate jar: {e}"))?;
    let mut archive =
        ZipArchive::new(cand_file).map_err(|e| format!("Invalid candidate zip: {e}"))?;
    let mut xml = String::new();
    archive
        .by_name("META-INF/plugin.xml")
        .map_err(|_| "Pending candidate missing META-INF/plugin.xml".to_string())?
        .read_to_string(&mut xml)
        .map_err(|e| format!("Failed to read plugin.xml: {e}"))?;
    if !xml.contains(&format!("<version>{version}</version>")) {
        return Err("Pending version mismatch".to_string());
    }

    let backup = root.join(format!("agent-idea-install-backup-{version}.jar"));
    fs::copy(target, &backup).map_err(|e| format!("Failed to backup installed plugin: {e}"))?;

    let target_parent = target
        .parent()
        .ok_or("Target plugin path has no parent directory")?;
    let mut staged = tempfile::Builder::new()
        .prefix(".agent-idea-")
        .suffix(".jar")
        .tempfile_in(target_parent)
        .map_err(|e| format!("Failed to create temp jar: {e}"))?;
    {
        let mut src = fs::File::open(&canon_cand)
            .map_err(|e| format!("Failed to open candidate jar: {e}"))?;
        std::io::copy(&mut src, staged.as_file_mut())
            .map_err(|e| format!("Failed to stage candidate jar: {e}"))?;
        let perms = fs::metadata(&canon_cand)
            .map_err(|e| format!("Failed to stat candidate jar: {e}"))?
            .permissions();
        staged
            .as_file()
            .set_permissions(perms)
            .map_err(|e| format!("Failed to set staged jar permissions: {e}"))?;
    }

    if idea_running_check() {
        return Err("IDEA started during preparation; update deferred".to_string());
    }

    NamedTempFile::persist(staged, target)
        .map_err(|e| format!("Failed to replace target plugin: {e}"))?;
    fs::rename(&manifest, root.join("applied-plugin.json"))
        .map_err(|e| format!("Failed to rename pending-plugin.json: {e}"))?;

    Ok(Some(format!("Installed verified IDEA plugin {version}")))
}

fn main() -> ExitCode {
    let home = home_dir();
    let default_state_base = env::var_os("XDG_STATE_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".local/state"));
    let default_root = default_state_base.join("agent-idea/pending");
    let default_share_jb = env::var_os("XDG_DATA_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".local/share"))
        .join("JetBrains");
    let default_product_info = env::var_os("IDEA_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| default_share_jb.join("Toolbox/apps/intellij-idea"))
        .join("product-info.json");

    let root = env::var_os("AGENT_IDEA_PLUGIN_STATE_DIR")
        .or_else(|| env::var_os("LUMLASE_IDEA_PLUGIN_STATE_DIR"))
        .map(PathBuf::from)
        .unwrap_or(default_root);
    let state_base = env::var_os("AGENT_IDEA_STATE_BASE")
        .or_else(|| env::var_os("LUMLASE_IDEA_STATE_BASE"))
        .map(PathBuf::from)
        .unwrap_or(default_state_base);
    let target = env::var_os("AGENT_IDEA_PLUGIN_TARGET")
        .or_else(|| env::var_os("LUMLASE_IDEA_PLUGIN_TARGET"))
        .map(PathBuf::from)
        .unwrap_or_else(|| {
            default_target_from_product_info(&default_product_info, &default_share_jb)
        });

    let uid = unsafe { libc::getuid() };
    let check = || proc_uid_comm_exists(uid, "idea");
    match apply_pending(&root, &state_base, &target, &check) {
        Ok(Some(msg)) => {
            println!("{msg}");
            ExitCode::SUCCESS
        }
        Ok(None) => ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("{err}");
            ExitCode::from(1)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::io::Write;
    use tempfile::TempDir;
    use zip::write::SimpleFileOptions;

    fn make_jar(path: &Path, version: &str, payload: &[u8]) -> String {
        let file = fs::File::create(path).unwrap();
        let mut zip = zip::ZipWriter::new(file);
        zip.start_file("META-INF/plugin.xml", SimpleFileOptions::default())
            .unwrap();
        zip.write_all(
            format!("<idea-plugin><version>{version}</version></idea-plugin>").as_bytes(),
        )
        .unwrap();
        zip.start_file("data.bin", SimpleFileOptions::default())
            .unwrap();
        zip.write_all(payload).unwrap();
        zip.finish().unwrap();
        sha256_file(path).unwrap()
    }

    #[test]
    fn installs_verified_plugin_atomically_and_rejects_bad_checksum() {
        let dir = TempDir::new().unwrap();
        let root = dir.path().join("state/pending");
        let base = dir.path().join("state");
        fs::create_dir_all(&root).unwrap();
        let target = dir.path().join("agent-idea.jar");
        let cand = root.join("agent-idea-0.1.54.jar");

        let before_sha = make_jar(&target, "0.1.53", b"old");
        let cand_sha = make_jar(&cand, "0.1.54", b"new");

        fs::write(
            root.join("pending-plugin.json"),
            serde_json::to_string(&json!({
                "version": "0.1.54",
                "candidatePath": cand,
                "candidateSha256": "0".repeat(64),
                "installedBeforeSha256": before_sha,
            }))
            .unwrap(),
        )
        .unwrap();
        assert!(apply_pending(&root, &base, &target, &|| false).is_err());

        fs::write(
            root.join("pending-plugin.json"),
            serde_json::to_string(&json!({
                "version": "0.1.54",
                "candidatePath": cand,
                "candidateSha256": cand_sha,
                "installedBeforeSha256": before_sha,
            }))
            .unwrap(),
        )
        .unwrap();
        let ok = apply_pending(&root, &base, &target, &|| false).unwrap();
        assert_eq!(ok.as_deref(), Some("Installed verified IDEA plugin 0.1.54"));
        assert_eq!(sha256_file(&target).unwrap(), cand_sha);
    }
}
