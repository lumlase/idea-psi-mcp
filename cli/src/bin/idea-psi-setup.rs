//! One-command installer & status inspector for wiring Agent IDEA MCP and Skills
//! across all major AI Coding CLIs and IDEs without clobbering existing settings.

use std::collections::BTreeSet;
use std::env;
use std::fs::{self, File};
use std::io;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::time::{SystemTime, UNIX_EPOCH};

use idea_psi_mcp_cli::control_client;
use serde_json::{Map, Value, json};

const DEFAULT_NATIVE_URL: &str = "http://127.0.0.1:64342/stream";
const DEFAULT_CONTROL_URL: &str = "http://127.0.0.1:64344/mcp";

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum McpFormat {
    /// JSON object with `"mcpServers": { "<name>": { "type": "http", "url": ... } }`
    JsonMcpServersHttp,
    /// JSON object with `"mcpServers": { "<name>": { "serverUrl": ... } }` (Antigravity / Windsurf)
    JsonMcpServersServerUrl,
    /// JSON object with `"mcpServers": { "<name>": { "url": ... } }` (Cursor / Pi / OMP / Gemini)
    JsonMcpServersUrl,
    /// JSON object with `"mcp": { "<name>": { "type": "remote", "url": ... } }` (OpenCode)
    JsonOpenCodeRemote,
    /// TOML file with `[mcp_servers.idea]` and `[mcp_servers.idea_control]` (Codex)
    CodexToml,
}

#[derive(Clone, Debug)]
struct ClientSpec {
    id: &'static str,
    display_name: &'static str,
    detect_dir: PathBuf,
    mcp_config_path: PathBuf,
    mcp_format: McpFormat,
    skill_dir: PathBuf,
    pi_extension_dir: Option<PathBuf>,
}

fn client_specs(home: &Path) -> Vec<ClientSpec> {
    vec![
        ClientSpec {
            id: "claude",
            display_name: "Claude Code",
            detect_dir: home.join(".claude"),
            mcp_config_path: home.join(".claude.json"),
            mcp_format: McpFormat::JsonMcpServersHttp,
            skill_dir: home.join(".claude/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "codex",
            display_name: "OpenAI Codex",
            detect_dir: home.join(".codex"),
            mcp_config_path: home.join(".codex/config.toml"),
            mcp_format: McpFormat::CodexToml,
            skill_dir: home.join(".codex/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "antigravity",
            display_name: "Antigravity CLI/IDE",
            detect_dir: home.join(".gemini/antigravity-cli"),
            mcp_config_path: home.join(".gemini/antigravity-cli/mcp_config.json"),
            mcp_format: McpFormat::JsonMcpServersServerUrl,
            skill_dir: home.join(".gemini/config/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "gemini",
            display_name: "Gemini CLI",
            detect_dir: home.join(".gemini"),
            mcp_config_path: home.join(".gemini/settings.json"),
            mcp_format: McpFormat::JsonMcpServersUrl,
            skill_dir: home.join(".gemini/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "cursor",
            display_name: "Cursor",
            detect_dir: home.join(".cursor"),
            mcp_config_path: home.join(".cursor/mcp.json"),
            mcp_format: McpFormat::JsonMcpServersUrl,
            skill_dir: home.join(".cursor/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "opencode",
            display_name: "OpenCode",
            detect_dir: home.join(".config/opencode"),
            mcp_config_path: home.join(".config/opencode/opencode.json"),
            mcp_format: McpFormat::JsonOpenCodeRemote,
            skill_dir: home.join(".config/opencode/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "omo",
            display_name: "OmO",
            detect_dir: home.join(".omo"),
            mcp_config_path: home.join(".omo/agent/mcp.json"),
            mcp_format: McpFormat::JsonMcpServersHttp,
            skill_dir: home.join(".omo/agent/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "pi",
            display_name: "Pi",
            detect_dir: home.join(".pi"),
            mcp_config_path: home.join(".pi/agent/mcp.json"),
            mcp_format: McpFormat::JsonMcpServersUrl,
            skill_dir: home.join(".pi/agent/skills/idea-psi-mcp"),
            pi_extension_dir: Some(home.join(".pi/agent/extensions/idea-psi-mcp")),
        },
        ClientSpec {
            id: "omp",
            display_name: "OMP",
            detect_dir: home.join(".omp"),
            mcp_config_path: home.join(".omp/agent/mcp.json"),
            mcp_format: McpFormat::JsonMcpServersUrl,
            skill_dir: home.join(".omp/agent/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "minimax",
            display_name: "MiniMax Code",
            detect_dir: home.join(".minimax"),
            mcp_config_path: home.join(".minimax/mcp.json"),
            mcp_format: McpFormat::JsonMcpServersHttp,
            skill_dir: home.join(".minimax/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
        ClientSpec {
            id: "windsurf",
            display_name: "Windsurf",
            detect_dir: home.join(".codeium/windsurf"),
            mcp_config_path: home.join(".codeium/windsurf/mcp_config.json"),
            mcp_format: McpFormat::JsonMcpServersServerUrl,
            skill_dir: home.join(".codeium/windsurf/skills/idea-psi-mcp"),
            pi_extension_dir: None,
        },
    ]
}

fn timestamp_suffix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn backup_if_exists(path: &Path) -> io::Result<Option<PathBuf>> {
    if !path.is_file() {
        return Ok(None);
    }
    let bak = PathBuf::from(format!(
        "{}.bak-idea-psi-mcp-{}",
        path.display(),
        timestamp_suffix()
    ));
    fs::copy(path, &bak)?;
    Ok(Some(bak))
}

fn write_atomic(path: &Path, content: &str) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let tmp = PathBuf::from(format!(
        "{}.tmp-idea-psi-mcp-{}",
        path.display(),
        std::process::id()
    ));
    fs::write(&tmp, content)?;
    fs::rename(&tmp, path)
}

fn mcp_entry(format: McpFormat, url: &str) -> Value {
    match format {
        McpFormat::JsonMcpServersHttp => json!({ "type": "http", "url": url }),
        McpFormat::JsonMcpServersServerUrl => json!({ "serverUrl": url }),
        McpFormat::JsonMcpServersUrl => json!({ "url": url }),
        McpFormat::JsonOpenCodeRemote => json!({ "type": "remote", "url": url, "enabled": true }),
        McpFormat::CodexToml => Value::Null,
    }
}

fn container_key(format: McpFormat) -> &'static str {
    match format {
        McpFormat::JsonOpenCodeRemote => "mcp",
        _ => "mcpServers",
    }
}

fn merge_json_mcp(
    existing: Option<&str>,
    format: McpFormat,
    native_url: &str,
    control_url: &str,
) -> Result<String, String> {
    let mut root: Value = match existing {
        Some(raw) if !raw.trim().is_empty() => {
            serde_json::from_str(raw).map_err(|e| format!("invalid JSON: {e}"))?
        }
        _ => json!({}),
    };
    let obj = root
        .as_object_mut()
        .ok_or_else(|| "root JSON must be an object".to_string())?;
    let key = container_key(format);
    if !obj.contains_key(key) {
        obj.insert(key.to_string(), Value::Object(Map::new()));
    }
    let servers = obj
        .get_mut(key)
        .and_then(Value::as_object_mut)
        .ok_or_else(|| format!("'{key}' must be a JSON object"))?;
    servers.insert("idea".to_string(), mcp_entry(format, native_url));
    servers.insert("idea_control".to_string(), mcp_entry(format, control_url));

    serde_json::to_string_pretty(&root)
        .map(|s| format!("{s}\n"))
        .map_err(|e| e.to_string())
}

fn remove_json_mcp(existing: &str, format: McpFormat) -> Result<(String, bool), String> {
    let mut root: Value =
        serde_json::from_str(existing).map_err(|e| format!("invalid JSON: {e}"))?;
    let Some(servers) = root
        .as_object_mut()
        .and_then(|o| o.get_mut(container_key(format)))
        .and_then(Value::as_object_mut)
    else {
        return Ok((existing.to_string(), false));
    };
    let removed_native = servers.remove("idea").is_some();
    let removed_control = servers.remove("idea_control").is_some();
    if !removed_native && !removed_control {
        return Ok((existing.to_string(), false));
    }
    let rendered = serde_json::to_string_pretty(&root)
        .map(|s| format!("{s}\n"))
        .map_err(|e| e.to_string())?;
    Ok((rendered, true))
}

fn upsert_toml_section(content: &str, header: &str, url: &str, extra_lines: &[&str]) -> String {
    let mut lines: Vec<String> = content.lines().map(ToString::to_string).collect();
    let target_header = format!("[{header}]");

    let mut section_start = None;
    let mut section_end = lines.len();
    for (idx, line) in lines.iter().enumerate() {
        let trimmed = line.trim();
        if trimmed == target_header {
            section_start = Some(idx);
            continue;
        }
        if section_start.is_some() && trimmed.starts_with('[') && trimmed.ends_with(']') {
            section_end = idx;
            break;
        }
    }

    let url_line = format!("url = \"{url}\"");
    if let Some(start) = section_start {
        let mut replaced_url = false;
        for line in &mut lines[start + 1..section_end] {
            let trimmed = line.trim();
            if trimmed.starts_with("url") && trimmed.contains('=') {
                *line = url_line.clone();
                replaced_url = true;
                break;
            }
        }
        if !replaced_url {
            lines.insert(start + 1, url_line);
        }
        let mut out = lines.join("\n");
        if !out.ends_with('\n') {
            out.push('\n');
        }
        return out;
    }

    let mut out = content.to_string();
    if !out.is_empty() && !out.ends_with('\n') {
        out.push('\n');
    }
    if !out.is_empty() && !out.ends_with("\n\n") {
        out.push('\n');
    }
    out.push_str(&target_header);
    out.push('\n');
    out.push_str(&url_line);
    out.push('\n');
    for extra in extra_lines {
        out.push_str(extra);
        out.push('\n');
    }
    out
}

fn remove_toml_section(content: &str, header: &str) -> (String, bool) {
    let target_header = format!("[{header}]");
    let mut out = Vec::new();
    let mut skipping = false;
    let mut removed = false;
    for line in content.lines() {
        let trimmed = line.trim();
        if trimmed == target_header {
            skipping = true;
            removed = true;
            continue;
        }
        if skipping && trimmed.starts_with('[') && trimmed.ends_with(']') {
            skipping = false;
        }
        if !skipping {
            out.push(line);
        }
    }
    if !removed {
        return (content.to_string(), false);
    }
    let mut rendered = out.join("\n");
    while rendered.ends_with("\n\n\n") {
        rendered.pop();
    }
    if !rendered.is_empty() && !rendered.ends_with('\n') {
        rendered.push('\n');
    }
    (rendered, true)
}

fn merge_codex_toml(existing: Option<&str>, native_url: &str, control_url: &str) -> String {
    let base = existing.unwrap_or("");
    let s1 = upsert_toml_section(base, "mcp_servers.idea", native_url, &[]);
    upsert_toml_section(
        &s1,
        "mcp_servers.idea_control",
        control_url,
        &["startup_timeout_sec = 30"],
    )
}

fn has_mcp_entries(spec: &ClientSpec) -> (bool, bool) {
    let Ok(raw) = fs::read_to_string(&spec.mcp_config_path) else {
        return (false, false);
    };
    match spec.mcp_format {
        McpFormat::CodexToml => {
            let has_native = raw.lines().any(|l| l.trim() == "[mcp_servers.idea]");
            let has_control = raw
                .lines()
                .any(|l| l.trim() == "[mcp_servers.idea_control]");
            (has_native, has_control)
        }
        _ => {
            let Ok(val) = serde_json::from_str::<Value>(&raw) else {
                return (false, false);
            };
            let Some(servers) = val
                .get(container_key(spec.mcp_format))
                .and_then(Value::as_object)
            else {
                return (false, false);
            };
            (
                servers.contains_key("idea"),
                servers.contains_key("idea_control"),
            )
        }
    }
}

fn copy_dir_recursive(src: &Path, dst: &Path) -> io::Result<()> {
    fs::create_dir_all(dst)?;
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let ty = entry.file_type()?;
        let dst_path = dst.join(entry.file_name());
        if ty.is_dir() {
            copy_dir_recursive(&entry.path(), &dst_path)?;
        } else {
            fs::copy(entry.path(), dst_path)?;
        }
    }
    Ok(())
}

fn install_skill(
    src: &Path,
    dst: &Path,
    use_symlink: bool,
    dry_run: bool,
) -> Result<String, String> {
    if !src.join("SKILL.md").is_file() {
        return Err(format!("Skill source missing SKILL.md: {}", src.display()));
    }
    if dry_run {
        return Ok(format!(
            "[dry-run] would install skill {} -> {}",
            src.display(),
            dst.display()
        ));
    }
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    if fs::symlink_metadata(dst).is_ok() {
        let meta = fs::symlink_metadata(dst).map_err(|e| e.to_string())?;
        if meta.file_type().is_symlink() || meta.is_file() {
            fs::remove_file(dst).map_err(|e| e.to_string())?;
        } else {
            fs::remove_dir_all(dst).map_err(|e| e.to_string())?;
        }
    }
    if use_symlink {
        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(src, dst).map_err(|e| e.to_string())?;
        }
        #[cfg(not(unix))]
        {
            copy_dir_recursive(src, dst).map_err(|e| e.to_string())?;
        }
        Ok(format!("linked skill -> {}", dst.display()))
    } else {
        copy_dir_recursive(src, dst).map_err(|e| e.to_string())?;
        Ok(format!("installed skill -> {}", dst.display()))
    }
}

fn discover_skills_source() -> Option<PathBuf> {
    let cwd = env::current_dir().ok()?;
    let candidates = [
        cwd.join("skills/idea-psi-mcp"),
        cwd.join("../skills/idea-psi-mcp"),
        env::current_exe()
            .ok()
            .and_then(|p| p.parent().map(|d| d.join("../../skills/idea-psi-mcp")))
            .unwrap_or_default(),
    ];
    candidates
        .into_iter()
        .find(|p| p.join("SKILL.md").is_file())
}

fn discover_pi_extension_source() -> Option<PathBuf> {
    let cwd = env::current_dir().ok()?;
    let candidates = [
        cwd.join("extras/pi-extension"),
        cwd.join("../extras/pi-extension"),
        env::current_exe()
            .ok()
            .and_then(|p| p.parent().map(|d| d.join("../../extras/pi-extension")))
            .unwrap_or_default(),
    ];
    candidates
        .into_iter()
        .find(|p| p.join("index.ts").is_file())
}

fn copy_pi_extension_runtime(src: &Path, dst: &Path) -> io::Result<()> {
    fs::create_dir_all(dst)?;
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let name = entry.file_name();
        let name_str = name.to_string_lossy();
        if matches!(
            name_str.as_ref(),
            "tests" | "node_modules" | "dist" | ".git"
        ) {
            continue;
        }
        let dst_path = dst.join(&name);
        if entry.file_type()?.is_dir() {
            copy_dir_recursive(&entry.path(), &dst_path)?;
        } else {
            fs::copy(entry.path(), dst_path)?;
        }
    }
    Ok(())
}

fn install_pi_extension(
    src: &Path,
    dst: &Path,
    use_symlink: bool,
    dry_run: bool,
) -> Result<String, String> {
    if !src.join("index.ts").is_file() {
        return Err(format!(
            "Pi extension source missing index.ts: {}",
            src.display()
        ));
    }
    if dry_run {
        return Ok(format!(
            "[dry-run] would install pi extension {} -> {}",
            src.display(),
            dst.display()
        ));
    }
    if let Some(parent) = dst.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    if fs::symlink_metadata(dst).is_ok() {
        let meta = fs::symlink_metadata(dst).map_err(|e| e.to_string())?;
        if meta.file_type().is_symlink() || meta.is_file() {
            fs::remove_file(dst).map_err(|e| e.to_string())?;
        } else {
            fs::remove_dir_all(dst).map_err(|e| e.to_string())?;
        }
    }
    if use_symlink {
        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(src, dst).map_err(|e| e.to_string())?;
        }
        #[cfg(not(unix))]
        {
            copy_pi_extension_runtime(src, dst).map_err(|e| e.to_string())?;
        }
        Ok(format!("linked pi extension -> {}", dst.display()))
    } else {
        copy_pi_extension_runtime(src, dst).map_err(|e| e.to_string())?;
        Ok(format!("installed pi extension -> {}", dst.display()))
    }
}

fn select_clients(specs: &[ClientSpec], filter: &str) -> Result<Vec<ClientSpec>, String> {
    match filter {
        "detected" => Ok(specs
            .iter()
            .filter(|s| s.detect_dir.exists() || s.mcp_config_path.exists())
            .cloned()
            .collect()),
        "all" => Ok(specs.to_vec()),
        csv => {
            let wanted: BTreeSet<&str> = csv
                .split(',')
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .collect();
            let mut out = Vec::new();
            for id in &wanted {
                let Some(found) = specs.iter().find(|s| s.id == *id) else {
                    let valid: Vec<&str> = specs.iter().map(|s| s.id).collect();
                    return Err(format!(
                        "Unknown client '{id}'. Supported: {}",
                        valid.join(", ")
                    ));
                };
                out.push(found.clone());
            }
            Ok(out)
        }
    }
}

fn cmd_status(home: &Path, control_url: &str, json_output: bool) -> ExitCode {
    let specs = client_specs(home);
    let agent = ureq::AgentBuilder::new()
        .timeout(std::time::Duration::from_secs(2))
        .build();
    let health = control_client::post_control(&agent, control_url, "health", json!({}), 1)
        .ok()
        .filter(|r| r.rpc_error.is_none() && !r.is_error)
        .map(|r| r.value);
    let plugin_version = health
        .as_ref()
        .and_then(|v| v.get("pluginVersion"))
        .and_then(Value::as_str)
        .map(ToString::to_string);

    let mut rows = Vec::new();
    for spec in &specs {
        let detected = spec.detect_dir.exists() || spec.mcp_config_path.exists();
        let (has_native, has_control) = has_mcp_entries(spec);
        let has_skill = spec.skill_dir.join("SKILL.md").is_file();
        let has_pi_ext = spec
            .pi_extension_dir
            .as_ref()
            .map(|dir| dir.join("index.ts").is_file());
        rows.push(json!({
            "id": spec.id,
            "name": spec.display_name,
            "detected": detected,
            "mcpConfigPath": spec.mcp_config_path,
            "ideaMcpConfigured": has_native,
            "ideaControlConfigured": has_control,
            "skillInstalled": has_skill,
            "skillPath": spec.skill_dir,
            "piExtensionInstalled": has_pi_ext,
            "piExtensionPath": spec.pi_extension_dir,
        }));
    }

    if json_output {
        let doc = json!({
            "controlUrl": control_url,
            "controlReachable": health.is_some(),
            "pluginVersion": plugin_version,
            "clients": rows,
        });
        println!("{}", serde_json::to_string_pretty(&doc).unwrap());
        return ExitCode::SUCCESS;
    }

    println!(
        "IDEA-PSI-MCP Runtime: {} (control={})",
        plugin_version
            .as_deref()
            .map(|v| format!("ONLINE v{v}"))
            .unwrap_or_else(|| "OFFLINE".to_string()),
        control_url
    );
    println!(
        "{:<13} {:<19} {:<9} {:<9} {:<10} {:<7} {:<7}",
        "CLIENT", "NAME", "DETECTED", "IDEA_MCP", "CONTROL", "SKILL", "PI_EXT"
    );
    for row in &rows {
        let pi_ext_cell = match row["piExtensionInstalled"].as_bool() {
            Some(true) => "yes",
            Some(false) => "-",
            None => "n/a",
        };
        println!(
            "{:<13} {:<19} {:<9} {:<9} {:<10} {:<7} {:<7}",
            row["id"].as_str().unwrap_or(""),
            row["name"].as_str().unwrap_or(""),
            if row["detected"].as_bool().unwrap_or(false) {
                "yes"
            } else {
                "no"
            },
            if row["ideaMcpConfigured"].as_bool().unwrap_or(false) {
                "yes"
            } else {
                "-"
            },
            if row["ideaControlConfigured"].as_bool().unwrap_or(false) {
                "yes"
            } else {
                "-"
            },
            if row["skillInstalled"].as_bool().unwrap_or(false) {
                "yes"
            } else {
                "-"
            },
            pi_ext_cell,
        );
    }
    ExitCode::SUCCESS
}

#[allow(clippy::too_many_arguments)]
fn cmd_install(
    home: &Path,
    clients_filter: &str,
    native_url: &str,
    control_url: &str,
    skills_src: Option<&Path>,
    pi_ext_src: Option<&Path>,
    use_symlink: bool,
    dry_run: bool,
    install_mcp: bool,
    install_skills: bool,
    install_pi_ext: bool,
) -> Result<(), String> {
    let specs = client_specs(home);
    let selected = select_clients(&specs, clients_filter)?;
    if selected.is_empty() {
        println!(
            "No AI CLI clients detected under {}. Pass --clients claude,codex,... to initialize explicitly.",
            home.display()
        );
        return Ok(());
    }
    let resolved_skills = if install_skills {
        skills_src
            .map(PathBuf::from)
            .or_else(discover_skills_source)
            .ok_or_else(|| {
                "Could not find skills/idea-psi-mcp; pass --skills-src DIR or --no-skills"
                    .to_string()
            })?
    } else {
        PathBuf::new()
    };
    let resolved_pi_ext = if install_pi_ext {
        pi_ext_src
            .map(PathBuf::from)
            .or_else(discover_pi_extension_source)
    } else {
        None
    };

    for spec in &selected {
        println!("==> {} ({})", spec.display_name, spec.id);
        if install_mcp {
            let existing = fs::read_to_string(&spec.mcp_config_path).ok();
            let updated = match spec.mcp_format {
                McpFormat::CodexToml => {
                    merge_codex_toml(existing.as_deref(), native_url, control_url)
                }
                fmt => merge_json_mcp(existing.as_deref(), fmt, native_url, control_url)?,
            };
            if dry_run {
                println!(
                    "  [dry-run] would update MCP config: {}",
                    spec.mcp_config_path.display()
                );
            } else {
                if let Some(bak) =
                    backup_if_exists(&spec.mcp_config_path).map_err(|e| e.to_string())?
                {
                    println!("  backup: {}", bak.display());
                }
                write_atomic(&spec.mcp_config_path, &updated).map_err(|e| e.to_string())?;
                println!("  updated MCP config: {}", spec.mcp_config_path.display());
            }
        }
        if install_skills {
            let msg = install_skill(&resolved_skills, &spec.skill_dir, use_symlink, dry_run)?;
            println!("  {msg}");
        }
        if install_pi_ext && let Some(ext_dst) = spec.pi_extension_dir.as_deref() {
            if let Some(ext_src) = resolved_pi_ext.as_deref() {
                let msg = install_pi_extension(ext_src, ext_dst, use_symlink, dry_run)?;
                println!("  {msg}");
            } else {
                println!(
                    "  [skip] Pi extension source not found (pass --pi-extension-src DIR to install into {})",
                    ext_dst.display()
                );
            }
        }
    }
    Ok(())
}

fn cmd_uninstall(
    home: &Path,
    clients_filter: &str,
    dry_run: bool,
    remove_mcp: bool,
    remove_skills: bool,
    remove_pi_ext: bool,
) -> Result<(), String> {
    let specs = client_specs(home);
    let selected = select_clients(&specs, clients_filter)?;
    for spec in &selected {
        if remove_mcp && spec.mcp_config_path.is_file() {
            let raw = fs::read_to_string(&spec.mcp_config_path).map_err(|e| e.to_string())?;
            let (updated, changed) = match spec.mcp_format {
                McpFormat::CodexToml => {
                    let (s1, c1) = remove_toml_section(&raw, "mcp_servers.idea");
                    let (s2, c2) = remove_toml_section(&s1, "mcp_servers.idea_control");
                    (s2, c1 || c2)
                }
                fmt => remove_json_mcp(&raw, fmt)?,
            };
            if changed {
                if dry_run {
                    println!(
                        "[dry-run] would remove idea MCP entries from {}",
                        spec.mcp_config_path.display()
                    );
                } else {
                    let _ = backup_if_exists(&spec.mcp_config_path);
                    write_atomic(&spec.mcp_config_path, &updated).map_err(|e| e.to_string())?;
                    println!(
                        "removed idea MCP entries from {}",
                        spec.mcp_config_path.display()
                    );
                }
            }
        }
        if remove_skills && fs::symlink_metadata(&spec.skill_dir).is_ok() {
            if dry_run {
                println!("[dry-run] would remove skill {}", spec.skill_dir.display());
            } else {
                let meta = fs::symlink_metadata(&spec.skill_dir).map_err(|e| e.to_string())?;
                if meta.file_type().is_symlink() || meta.is_file() {
                    fs::remove_file(&spec.skill_dir).map_err(|e| e.to_string())?;
                } else {
                    fs::remove_dir_all(&spec.skill_dir).map_err(|e| e.to_string())?;
                }
                println!("removed skill {}", spec.skill_dir.display());
            }
        }
        if remove_pi_ext
            && let Some(ext_dst) = spec.pi_extension_dir.as_deref()
            && fs::symlink_metadata(ext_dst).is_ok()
        {
            if dry_run {
                println!("[dry-run] would remove pi extension {}", ext_dst.display());
            } else {
                let meta = fs::symlink_metadata(ext_dst).map_err(|e| e.to_string())?;
                if meta.file_type().is_symlink() || meta.is_file() {
                    fs::remove_file(ext_dst).map_err(|e| e.to_string())?;
                } else {
                    fs::remove_dir_all(ext_dst).map_err(|e| e.to_string())?;
                }
                println!("removed pi extension {}", ext_dst.display());
            }
        }
    }
    Ok(())
}

fn auto_detect_plugins_dir(home: &Path) -> Option<PathBuf> {
    let mut roots = vec![
        home.join(".local/share/JetBrains"),
        home.join("Library/Application Support/JetBrains"),
    ];
    if let Some(app_data) = env::var_os("APPDATA").map(PathBuf::from) {
        roots.push(app_data.join("JetBrains"));
    }
    for root in roots {
        let Ok(entries) = fs::read_dir(&root) else {
            continue;
        };
        let mut dirs: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                p.is_dir()
                    && p.file_name()
                        .and_then(|n| n.to_str())
                        .is_some_and(|n| n.starts_with("IntelliJIdea"))
            })
            .collect();
        dirs.sort();
        dirs.reverse();
        if let Some(latest) = dirs.into_iter().next() {
            return Some(latest);
        }
    }
    None
}

fn cmd_install_plugin(
    home: &Path,
    zip_path: &Path,
    plugins_dir: Option<&Path>,
    dry_run: bool,
) -> Result<(), String> {
    if !zip_path.is_file() {
        return Err(format!("Plugin zip not found: {}", zip_path.display()));
    }
    let target_dir = plugins_dir
        .map(PathBuf::from)
        .or_else(|| auto_detect_plugins_dir(home))
        .ok_or_else(|| {
            "Could not detect JetBrains IntelliJIdea plugins directory; pass --plugins-dir DIR"
                .to_string()
        })?;
    if dry_run {
        println!(
            "[dry-run] would extract {} into {}",
            zip_path.display(),
            target_dir.display()
        );
        return Ok(());
    }
    let file = File::open(zip_path).map_err(|e| e.to_string())?;
    let mut archive = zip::ZipArchive::new(file).map_err(|e| e.to_string())?;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).map_err(|e| e.to_string())?;
        let Some(rel) = entry.enclosed_name() else {
            return Err(format!("Unsafe zip entry: {}", entry.name()));
        };
        let out_path = target_dir.join(rel);
        if entry.is_dir() {
            fs::create_dir_all(&out_path).map_err(|e| e.to_string())?;
        } else {
            if let Some(parent) = out_path.parent() {
                fs::create_dir_all(parent).map_err(|e| e.to_string())?;
            }
            let mut out = File::create(&out_path).map_err(|e| e.to_string())?;
            io::copy(&mut entry, &mut out).map_err(|e| e.to_string())?;
        }
    }
    println!(
        "Installed plugin into {} (restart IntelliJ IDEA to load)",
        target_dir.join("idea-psi-mcp").display()
    );
    Ok(())
}

fn print_help() {
    println!(
        "idea-psi-setup - One-command MCP, Skill & Pi Extension installer for AI Coding CLIs\n\
         \n\
         USAGE:\n\
           idea-psi-setup status [--control-url URL] [--json]\n\
           idea-psi-setup install [--clients detected|all|claude,codex,...] [--native-url URL]\n\
                                    [--control-url URL] [--skills-src DIR] [--pi-extension-src DIR]\n\
                                    [--link] [--dry-run] [--no-mcp] [--no-skills] [--no-pi-extension]\n\
           idea-psi-setup uninstall [--clients detected|all|...] [--dry-run]\n\
                                      [--no-mcp] [--no-skills] [--no-pi-extension]\n\
           idea-psi-setup install-plugin --zip FILE [--plugins-dir DIR] [--dry-run]\n\
         \n\
         SUPPORTED CLIENTS:\n\
           claude, codex, antigravity, gemini, cursor, opencode, omo, pi, omp, minimax, windsurf"
    );
}

fn main() -> ExitCode {
    let mut args = env::args().skip(1);
    let Some(subcmd) = args.next() else {
        print_help();
        return ExitCode::from(2);
    };
    let home = env::var_os("HOME")
        .or_else(|| env::var_os("USERPROFILE"))
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."));

    match subcmd.as_str() {
        "-h" | "--help" => {
            print_help();
            ExitCode::SUCCESS
        }
        "status" => {
            let mut control_url = DEFAULT_CONTROL_URL.to_string();
            let mut json_output = false;
            while let Some(arg) = args.next() {
                match arg.as_str() {
                    "--control-url" => control_url = args.next().unwrap_or_default(),
                    "--json" => json_output = true,
                    other => {
                        eprintln!("unknown argument: {other}");
                        return ExitCode::from(2);
                    }
                }
            }
            cmd_status(&home, &control_url, json_output)
        }
        "install" => {
            let mut clients = "detected".to_string();
            let mut native_url = DEFAULT_NATIVE_URL.to_string();
            let mut control_url = DEFAULT_CONTROL_URL.to_string();
            let mut skills_src: Option<PathBuf> = None;
            let mut pi_ext_src: Option<PathBuf> = None;
            let mut use_symlink = false;
            let mut dry_run = false;
            let mut install_mcp = true;
            let mut install_skills = true;
            let mut install_pi_ext = true;
            while let Some(arg) = args.next() {
                match arg.as_str() {
                    "--clients" => clients = args.next().unwrap_or_default(),
                    "--native-url" => native_url = args.next().unwrap_or_default(),
                    "--control-url" => control_url = args.next().unwrap_or_default(),
                    "--skills-src" => {
                        skills_src = Some(PathBuf::from(args.next().unwrap_or_default()))
                    }
                    "--pi-extension-src" => {
                        pi_ext_src = Some(PathBuf::from(args.next().unwrap_or_default()))
                    }
                    "--link" => use_symlink = true,
                    "--dry-run" => dry_run = true,
                    "--no-mcp" => install_mcp = false,
                    "--no-skills" => install_skills = false,
                    "--no-pi-extension" => install_pi_ext = false,
                    other => {
                        eprintln!("unknown argument: {other}");
                        return ExitCode::from(2);
                    }
                }
            }
            match cmd_install(
                &home,
                &clients,
                &native_url,
                &control_url,
                skills_src.as_deref(),
                pi_ext_src.as_deref(),
                use_symlink,
                dry_run,
                install_mcp,
                install_skills,
                install_pi_ext,
            ) {
                Ok(()) => ExitCode::SUCCESS,
                Err(e) => {
                    eprintln!("error: {e}");
                    ExitCode::from(1)
                }
            }
        }
        "uninstall" => {
            let mut clients = "detected".to_string();
            let mut dry_run = false;
            let mut remove_mcp = true;
            let mut remove_skills = true;
            let mut remove_pi_ext = true;
            while let Some(arg) = args.next() {
                match arg.as_str() {
                    "--clients" => clients = args.next().unwrap_or_default(),
                    "--dry-run" => dry_run = true,
                    "--no-mcp" => remove_mcp = false,
                    "--no-skills" => remove_skills = false,
                    "--no-pi-extension" => remove_pi_ext = false,
                    other => {
                        eprintln!("unknown argument: {other}");
                        return ExitCode::from(2);
                    }
                }
            }
            match cmd_uninstall(
                &home,
                &clients,
                dry_run,
                remove_mcp,
                remove_skills,
                remove_pi_ext,
            ) {
                Ok(()) => ExitCode::SUCCESS,
                Err(e) => {
                    eprintln!("error: {e}");
                    ExitCode::from(1)
                }
            }
        }
        "install-plugin" => {
            let mut zip_path: Option<PathBuf> = None;
            let mut plugins_dir: Option<PathBuf> = None;
            let mut dry_run = false;
            while let Some(arg) = args.next() {
                match arg.as_str() {
                    "--zip" => zip_path = Some(PathBuf::from(args.next().unwrap_or_default())),
                    "--plugins-dir" => {
                        plugins_dir = Some(PathBuf::from(args.next().unwrap_or_default()))
                    }
                    "--dry-run" => dry_run = true,
                    other => {
                        eprintln!("unknown argument: {other}");
                        return ExitCode::from(2);
                    }
                }
            }
            let Some(zip) = zip_path else {
                eprintln!("--zip FILE is required");
                return ExitCode::from(2);
            };
            match cmd_install_plugin(&home, &zip, plugins_dir.as_deref(), dry_run) {
                Ok(()) => ExitCode::SUCCESS,
                Err(e) => {
                    eprintln!("error: {e}");
                    ExitCode::from(1)
                }
            }
        }
        other => {
            eprintln!("unknown subcommand: {other}");
            print_help();
            ExitCode::from(2)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    #[test]
    fn json_merge_preserves_existing_servers_and_uninstall_removes_only_idea() {
        let existing = r#"{
  "theme": "dark",
  "mcpServers": {
    "other": { "url": "https://example.com/mcp" }
  }
}"#;
        let merged = merge_json_mcp(
            Some(existing),
            McpFormat::JsonMcpServersHttp,
            DEFAULT_NATIVE_URL,
            DEFAULT_CONTROL_URL,
        )
        .unwrap();
        let val: Value = serde_json::from_str(&merged).unwrap();
        assert_eq!(val["theme"], "dark");
        assert_eq!(val["mcpServers"]["other"]["url"], "https://example.com/mcp");
        assert_eq!(val["mcpServers"]["idea"]["url"], DEFAULT_NATIVE_URL);
        assert_eq!(
            val["mcpServers"]["idea_control"]["url"],
            DEFAULT_CONTROL_URL
        );

        let (cleaned, changed) = remove_json_mcp(&merged, McpFormat::JsonMcpServersHttp).unwrap();
        assert!(changed);
        let val2: Value = serde_json::from_str(&cleaned).unwrap();
        assert_eq!(
            val2["mcpServers"]["other"]["url"],
            "https://example.com/mcp"
        );
        assert!(val2["mcpServers"].get("idea").is_none());
        assert!(val2["mcpServers"].get("idea_control").is_none());
    }

    #[test]
    fn codex_toml_upsert_is_idempotent_and_preserves_other_sections() {
        let base =
            "model = \"gpt-5\"\n\n[mcp_servers.other]\nurl = \"https://other.example/mcp\"\n";
        let first = merge_codex_toml(Some(base), DEFAULT_NATIVE_URL, DEFAULT_CONTROL_URL);
        assert!(first.contains("model = \"gpt-5\""));
        assert!(first.contains("[mcp_servers.other]"));
        assert!(first.contains("[mcp_servers.idea]\nurl = \"http://127.0.0.1:64342/stream\""));
        assert!(first.contains("[mcp_servers.idea_control]\nurl = \"http://127.0.0.1:64344/mcp\""));

        let second = merge_codex_toml(
            Some(&first),
            "http://127.0.0.1:65000/stream",
            DEFAULT_CONTROL_URL,
        );
        assert_eq!(second.matches("[mcp_servers.idea]").count(), 1);
        assert!(second.contains("http://127.0.0.1:65000/stream"));

        let (after_remove, c1) = remove_toml_section(&second, "mcp_servers.idea");
        let (after_remove2, c2) = remove_toml_section(&after_remove, "mcp_servers.idea_control");
        assert!(c1 && c2);
        assert!(after_remove2.contains("[mcp_servers.other]"));
        assert!(!after_remove2.contains("[mcp_servers.idea]"));
    }

    #[test]
    fn end_to_end_install_and_uninstall_in_sandbox_home() {
        let tmp = TempDir::new().unwrap();
        let home = tmp.path();
        fs::create_dir_all(home.join(".claude")).unwrap();
        fs::create_dir_all(home.join(".codex")).unwrap();
        fs::create_dir_all(home.join(".pi/agent")).unwrap();
        fs::write(home.join(".claude.json"), "{\"user\":\"keep\"}\n").unwrap();
        fs::write(home.join(".codex/config.toml"), "model = \"o3\"\n").unwrap();

        let skill_src = home.join("repo/skills/idea-psi-mcp");
        fs::create_dir_all(skill_src.join("references")).unwrap();
        fs::write(skill_src.join("SKILL.md"), "# Agent IDEA\n").unwrap();
        fs::write(
            skill_src.join("references/tool-contract.md"),
            "# Contract\n",
        )
        .unwrap();

        let pi_ext_src = home.join("repo/extras/pi-extension");
        fs::create_dir_all(pi_ext_src.join("src")).unwrap();
        fs::create_dir_all(pi_ext_src.join("tests")).unwrap();
        fs::write(pi_ext_src.join("index.ts"), "export default () => {};\n").unwrap();
        fs::write(pi_ext_src.join("src/client.ts"), "export const x = 1;\n").unwrap();
        fs::write(pi_ext_src.join("tests/ignore.test.ts"), "// test\n").unwrap();

        // Dry run must not mutate anything
        cmd_install(
            home,
            "detected",
            DEFAULT_NATIVE_URL,
            DEFAULT_CONTROL_URL,
            Some(&skill_src),
            Some(&pi_ext_src),
            false,
            true,
            true,
            true,
            true,
        )
        .unwrap();
        assert!(!home.join(".claude/skills/idea-psi-mcp/SKILL.md").exists());
        assert!(
            !home
                .join(".pi/agent/extensions/idea-psi-mcp/index.ts")
                .exists()
        );

        // Real install
        cmd_install(
            home,
            "detected",
            DEFAULT_NATIVE_URL,
            DEFAULT_CONTROL_URL,
            Some(&skill_src),
            Some(&pi_ext_src),
            false,
            false,
            true,
            true,
            true,
        )
        .unwrap();
        assert!(home.join(".claude/skills/idea-psi-mcp/SKILL.md").is_file());
        assert!(
            home.join(".codex/skills/idea-psi-mcp/references/tool-contract.md")
                .is_file()
        );
        assert!(
            home.join(".pi/agent/extensions/idea-psi-mcp/index.ts")
                .is_file()
        );
        assert!(
            home.join(".pi/agent/extensions/idea-psi-mcp/src/client.ts")
                .is_file()
        );
        assert!(
            !home
                .join(".pi/agent/extensions/idea-psi-mcp/tests")
                .exists()
        );
        let claude_json: Value =
            serde_json::from_str(&fs::read_to_string(home.join(".claude.json")).unwrap()).unwrap();
        assert_eq!(claude_json["user"], "keep");
        assert_eq!(
            claude_json["mcpServers"]["idea_control"]["url"],
            DEFAULT_CONTROL_URL
        );

        // Uninstall cleanly removes only idea entries, skills, and pi extension
        cmd_uninstall(home, "detected", false, true, true, true).unwrap();
        assert!(!home.join(".claude/skills/idea-psi-mcp").exists());
        assert!(!home.join(".codex/skills/idea-psi-mcp").exists());
        assert!(!home.join(".pi/agent/extensions/idea-psi-mcp").exists());
        let claude_after: Value =
            serde_json::from_str(&fs::read_to_string(home.join(".claude.json")).unwrap()).unwrap();
        assert_eq!(claude_after["user"], "keep");
        assert!(claude_after["mcpServers"].get("idea").is_none());
    }
}
