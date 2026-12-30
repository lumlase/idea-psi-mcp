//! Fast CLI client for IDEA control-plane in-memory shadow PSI diagnostics (0.1.42+ & 0.1.43+ batch).

use std::collections::BTreeSet;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};
use std::time::Duration;

use idea_psi_mcp_cli::control_client::{
    ControlCallResponse, discover_project_path, post_control, probe_v4_or_worktree_roots,
    resolve_control_url, resolve_relative_file,
};
use serde_json::{Value, json};

const MAX_SINGLE_BYTES: usize = 256 * 1024;
const MAX_BATCH_FILES: usize = 8;
const MAX_BATCH_BYTES: usize = 512 * 1024;
const MIN_TIMEOUT_MS: u64 = 500;
const MAX_TIMEOUT_MS: u64 = 15_000;
const DEFAULT_TIMEOUT_MS: u64 = 8_000;

#[cfg(test)]
use idea_psi_mcp_cli::control_client::select_longest_ancestor_project;

#[derive(Debug, PartialEq, Eq)]
struct CliArgs {
    control_url: String,
    project: Option<PathBuf>,
    files: Vec<String>,
    git_diff: bool,
    git_base: Option<String>,
    errors_only: bool,
    physical: bool,
    timeout_ms: u64,
    pretty: bool,
    help: bool,
}

#[derive(Debug)]
struct PreparedFile {
    rel_file_path: String,
    content: Option<String>,
}

fn parse_args<I>(iter: I) -> Result<CliArgs, String>
where
    I: IntoIterator<Item = String>,
{
    let mut out = CliArgs {
        control_url: resolve_control_url(),
        project: None,
        files: Vec::new(),
        git_diff: false,
        git_base: None,
        errors_only: false,
        physical: false,
        timeout_ms: DEFAULT_TIMEOUT_MS,
        pretty: false,
        help: false,
    };

    let mut it = iter.into_iter();
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "--control-url" => {
                let v = it.next().ok_or("--control-url requires a value")?;
                out.control_url = v;
            }
            "--project" => {
                let v = it.next().ok_or("--project requires a value")?;
                out.project = Some(PathBuf::from(v));
            }
            "--file" => {
                let v = it.next().ok_or("--file requires a value")?;
                out.files.push(v);
            }
            "--git-diff" => out.git_diff = true,
            "--git-base" => {
                let v = it.next().ok_or("--git-base requires a value")?;
                if v.trim().is_empty() {
                    return Err("--git-base requires a non-empty ref".to_string());
                }
                out.git_base = Some(v);
                out.git_diff = true;
            }
            "--errors-only" => out.errors_only = true,
            "--physical" => out.physical = true,
            "--timeout-ms" => {
                let raw = it.next().ok_or("--timeout-ms requires a value")?;
                let parsed: u64 = raw
                    .parse()
                    .map_err(|_| format!("invalid --timeout-ms: {raw}"))?;
                if !(MIN_TIMEOUT_MS..=MAX_TIMEOUT_MS).contains(&parsed) {
                    return Err(format!(
                        "--timeout-ms must be between {MIN_TIMEOUT_MS} and {MAX_TIMEOUT_MS}"
                    ));
                }
                out.timeout_ms = parsed;
            }
            "--pretty" => out.pretty = true,
            "-h" | "--help" => {
                out.help = true;
                return Ok(out);
            }
            other => return Err(format!("unknown argument: {other}")),
        }
    }

    if out.files.is_empty() && !out.git_diff {
        return Err("at least one --file <path> or --git-diff is required".to_string());
    }
    if out.files.len() > MAX_BATCH_FILES {
        return Err(format!(
            "at most {MAX_BATCH_FILES} --file arguments allowed"
        ));
    }
    Ok(out)
}

fn is_jvm_source_path(path: &Path) -> bool {
    matches!(
        path.extension()
            .and_then(|e| e.to_str())
            .map(|e| e.to_ascii_lowercase())
            .as_deref(),
        Some("java" | "kt" | "kts" | "groovy")
    )
}

fn git_top_level(cwd: &Path) -> Result<PathBuf, String> {
    let out = Command::new("git")
        .args(["-C", &cwd.to_string_lossy(), "rev-parse", "--show-toplevel"])
        .output()
        .map_err(|e| format!("failed to run git rev-parse: {e}"))?;
    if !out.status.success() {
        return Err(format!(
            "--git-diff requires a git repository ({})",
            String::from_utf8_lossy(&out.stderr).trim()
        ));
    }
    let top = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if top.is_empty() {
        return Err("git rev-parse --show-toplevel returned empty output".to_string());
    }
    Ok(fs::canonicalize(&top).unwrap_or_else(|_| PathBuf::from(top)))
}

fn collect_git_changed_jvm_files(
    cwd: &Path,
    git_base: Option<&str>,
) -> Result<Vec<PathBuf>, String> {
    let top = git_top_level(cwd)?;
    let mut rel_candidates: BTreeSet<String> = BTreeSet::new();

    // 1. Working tree modified/staged/untracked files (`git status --porcelain -z`)
    let st_out = Command::new("git")
        .args([
            "-C",
            &top.to_string_lossy(),
            "status",
            "--porcelain=v1",
            "-z",
            "--untracked-files=all",
        ])
        .output()
        .map_err(|e| format!("failed to run git status: {e}"))?;
    if !st_out.status.success() {
        return Err(format!(
            "git status failed: {}",
            String::from_utf8_lossy(&st_out.stderr).trim()
        ));
    }
    let bytes = &st_out.stdout;
    let mut parts = bytes.split(|&b| b == 0).filter(|s| !s.is_empty());
    while let Some(rec) = parts.next() {
        let s = String::from_utf8_lossy(rec);
        if s.len() < 4 {
            continue;
        }
        let status_xy = &s[..2];
        let mut path_str = s[3..].to_string();
        if status_xy.starts_with('R') || status_xy.starts_with('C') {
            if let Some(orig) = parts.next() {
                let _ = orig;
            }
            // For `-z` in porcelain=v1, the first record is the new path; skip old path token.
            path_str = s[3..].to_string();
        }
        if status_xy.contains('D') {
            continue;
        }
        rel_candidates.insert(path_str);
    }

    // 2. Optional `--git-base <REF>` committed diff (`git diff --name-only --diff-filter=ACMR -z <ref> --`)
    if let Some(base_ref) = git_base {
        let diff_out = Command::new("git")
            .args([
                "-C",
                &top.to_string_lossy(),
                "diff",
                "--name-only",
                "--diff-filter=ACMR",
                "-z",
                base_ref,
                "--",
            ])
            .output()
            .map_err(|e| format!("failed to run git diff: {e}"))?;
        if !diff_out.status.success() {
            return Err(format!(
                "git diff {base_ref} failed: {}",
                String::from_utf8_lossy(&diff_out.stderr).trim()
            ));
        }
        for token in diff_out.stdout.split(|&b| b == 0).filter(|s| !s.is_empty()) {
            rel_candidates.insert(String::from_utf8_lossy(token).into_owned());
        }
    }

    let mut out = Vec::new();
    for rel in rel_candidates {
        let abs = top.join(&rel);
        if is_jvm_source_path(&abs) && abs.is_file() {
            out.push(abs);
        }
    }
    Ok(out)
}

fn prepare_file(
    raw_file: &str,
    cwd: &Path,
    project_path: &Path,
    active_workspace_root: Option<&Path>,
    physical: bool,
    running_total_bytes: &mut usize,
) -> Result<PreparedFile, String> {
    let (rel_str, abs) = resolve_relative_file(raw_file, cwd, project_path, active_workspace_root)?;
    if physical {
        let meta =
            fs::metadata(&abs).map_err(|e| format!("failed to stat {}: {e}", abs.display()))?;
        if !meta.is_file() {
            return Err(format!("not a regular file: {}", abs.display()));
        }
        return Ok(PreparedFile {
            rel_file_path: rel_str,
            content: None,
        });
    }

    let bytes = fs::read(&abs).map_err(|e| format!("failed to read {}: {e}", abs.display()))?;
    if bytes.len() > MAX_SINGLE_BYTES {
        return Err(format!(
            "file '{}' exceeds 256 KiB limit ({} bytes)",
            rel_str,
            bytes.len()
        ));
    }
    if bytes.contains(&0u8) {
        return Err(format!("binary NUL byte detected in '{rel_str}'"));
    }
    *running_total_bytes += bytes.len();
    if *running_total_bytes > MAX_BATCH_BYTES {
        return Err(format!(
            "batch total exceeds 512 KiB limit ({} bytes)",
            *running_total_bytes
        ));
    }

    let content =
        String::from_utf8(bytes).map_err(|_| format!("invalid UTF-8 content in '{rel_str}'"))?;
    Ok(PreparedFile {
        rel_file_path: rel_str,
        content: Some(content),
    })
}

fn is_unknown_tool_rpc(rpc_err: &Option<(i64, String)>) -> bool {
    match rpc_err {
        Some((code, msg)) => {
            *code == -32602 || *code == -32601 || msg.to_ascii_lowercase().contains("unknown tool")
        }
        None => false,
    }
}

fn format_pretty(summary: &Value) -> String {
    let mut lines = Vec::new();
    let mode = summary
        .get("mode")
        .and_then(Value::as_str)
        .unwrap_or("SHADOW");
    let ok = summary.get("ok").and_then(Value::as_bool).unwrap_or(false);
    lines.push(format!("mode={mode} ok={ok}"));
    if let Some(results) = summary.get("results").and_then(Value::as_array) {
        for r in results {
            let fp = r.get("filePath").and_then(Value::as_str).unwrap_or("?");
            let errs = r.get("errorCount").and_then(Value::as_u64).unwrap_or(0);
            let warns = r.get("warningCount").and_then(Value::as_u64).unwrap_or(0);
            let hit = r
                .get("shadowCacheHit")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let source_mode = r
                .get("sourceMode")
                .and_then(Value::as_str)
                .map(|m| format!(" sourceMode={m}"))
                .unwrap_or_default();
            let unbound_warn = if r.get("moduleBound").and_then(Value::as_bool) == Some(false) {
                " [WARN moduleBound=false: classpath unresolved; syntax-only reliable]"
            } else {
                ""
            };
            lines.push(format!(
                "  {fp}: errors={errs} warnings={warns} cacheHit={hit}{source_mode}{unbound_warn}"
            ));
            if let Some(probs) = r.get("problems").and_then(Value::as_array) {
                for p in probs.iter().take(10) {
                    let l = p.get("line").and_then(Value::as_u64).unwrap_or(0);
                    let c = p.get("column").and_then(Value::as_u64).unwrap_or(0);
                    let sev = p.get("severity").and_then(Value::as_str).unwrap_or("?");
                    let desc = p.get("description").and_then(Value::as_str).unwrap_or("");
                    lines.push(format!("    [{sev}] L{l}:{c} {desc}"));
                }
            }
        }
    } else {
        let fp = summary
            .get("filePath")
            .and_then(Value::as_str)
            .unwrap_or("?");
        let errs = summary
            .get("errorCount")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let warns = summary
            .get("warningCount")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let source_mode = summary
            .get("sourceMode")
            .and_then(Value::as_str)
            .map(|m| format!(" sourceMode={m}"))
            .unwrap_or_default();
        let unbound_warn = if summary.get("moduleBound").and_then(Value::as_bool) == Some(false) {
            " [WARN moduleBound=false: classpath unresolved; syntax-only reliable]"
        } else {
            ""
        };
        lines.push(format!(
            "  {fp}: errors={errs} warnings={warns}{source_mode}{unbound_warn}"
        ));
        if let Some(probs) = summary.get("problems").and_then(Value::as_array) {
            for p in probs.iter().take(20) {
                let l = p.get("line").and_then(Value::as_u64).unwrap_or(0);
                let c = p.get("column").and_then(Value::as_u64).unwrap_or(0);
                let sev = p.get("severity").and_then(Value::as_str).unwrap_or("?");
                let desc = p.get("description").and_then(Value::as_str).unwrap_or("");
                lines.push(format!("    [{sev}] L{l}:{c} {desc}"));
            }
        }
    }
    lines.join("\n")
}

fn run() -> Result<bool, String> {
    let args = parse_args(env::args().skip(1))?;
    if args.help {
        println!(
            "usage: idea-psi-shadow [--control-url URL] [--project PATH] (--file PATH ... | --git-diff [--git-base REF]) [--errors-only] [--physical] [--timeout-ms 500..15000] [--pretty]"
        );
        return Ok(true);
    }

    let cwd = fs::canonicalize(env::current_dir().map_err(|e| format!("cwd error: {e}"))?)
        .map_err(|e| format!("cwd canonicalize error: {e}"))?;
    let mut candidate_files: Vec<String> = args.files.clone();
    if args.git_diff {
        let changed = collect_git_changed_jvm_files(&cwd, args.git_base.as_deref())?;
        for abs in changed {
            let s = abs.to_string_lossy().into_owned();
            if !candidate_files.contains(&s) {
                candidate_files.push(s);
            }
        }
        if candidate_files.is_empty() {
            let empty_val = json!({
                "ok": true,
                "mode": "NO_CHANGED_JVM_FILES",
                "physicalFileModified": false,
                "fileCount": 0,
                "results": []
            });
            if args.pretty {
                println!("mode=NO_CHANGED_JVM_FILES ok=true fileCount=0");
            } else {
                println!("{}", serde_json::to_string(&empty_val).unwrap());
            }
            return Ok(true);
        }
    }

    let agent = ureq::AgentBuilder::new()
        .timeout(Duration::from_millis(args.timeout_ms + 5000))
        .build();

    let (probe_roots, active_ws_root) = probe_v4_or_worktree_roots(&cwd);
    let project_path = discover_project_path(
        &agent,
        &args.control_url,
        args.project.as_deref(),
        &cwd,
        &probe_roots,
    )?;

    let project_buf = PathBuf::from(&project_path);
    let mut total_bytes = 0usize;
    let mut prepared = Vec::with_capacity(candidate_files.len().min(MAX_BATCH_FILES));
    let mut skipped_files: Vec<Value> = Vec::new();
    for raw in &candidate_files {
        if args.git_diff && prepared.len() >= MAX_BATCH_FILES {
            skipped_files.push(json!({
                "filePath": raw,
                "reason": "BATCH_FILE_LIMIT_EXCEEDED"
            }));
            continue;
        }
        let mut candidate_total = total_bytes;
        match prepare_file(
            raw,
            &cwd,
            &project_buf,
            active_ws_root.as_deref(),
            args.physical,
            &mut candidate_total,
        ) {
            Ok(item) => {
                total_bytes = candidate_total;
                prepared.push(item);
            }
            Err(reason) if args.git_diff => {
                skipped_files.push(json!({
                    "filePath": raw,
                    "reason": reason
                }));
            }
            Err(reason) => return Err(reason),
        }
    }

    if prepared.is_empty() {
        let skipped_val = json!({
            "ok": false,
            "mode": "ALL_CHANGED_JVM_FILES_SKIPPED",
            "physicalFileModified": false,
            "fileCount": 0,
            "skippedFiles": skipped_files,
            "results": []
        });
        if args.pretty {
            println!("mode=ALL_CHANGED_JVM_FILES_SKIPPED ok=false");
        } else {
            println!("{}", serde_json::to_string(&skipped_val).unwrap());
        }
        return Ok(false);
    }

    let (mut final_val, total_errors, all_ok) = if prepared.len() == 1 {
        let item = &prepared[0];
        let mut rpc_args = json!({
            "projectPath": project_path,
            "filePath": item.rel_file_path,
            "errorsOnly": args.errors_only,
            "timeoutMs": args.timeout_ms,
        });
        if let Some(ref txt) = item.content {
            rpc_args
                .as_object_mut()
                .unwrap()
                .insert("content".to_string(), Value::String(txt.clone()));
        }
        let ControlCallResponse {
            is_error: is_err,
            value: val,
            rpc_error: rpc_err,
        } = post_control(&agent, &args.control_url, "shadow_diagnostics", rpc_args, 2)?;
        if let Some((_, msg)) = rpc_err {
            return Err(format!("shadow_diagnostics RPC error: {msg}"));
        }
        let ok = !is_err && val.get("ok").and_then(Value::as_bool).unwrap_or(false);
        let errs = val.get("errorCount").and_then(Value::as_u64).unwrap_or(0);
        (val, errs, ok)
    } else {
        let batch_items: Vec<Value> = prepared
            .iter()
            .map(|p| {
                let mut m = json!({ "filePath": p.rel_file_path });
                if let Some(ref txt) = p.content {
                    m.as_object_mut()
                        .unwrap()
                        .insert("content".to_string(), Value::String(txt.clone()));
                }
                m
            })
            .collect();
        let ControlCallResponse {
            is_error: is_err,
            value: val,
            rpc_error: rpc_err,
        } = post_control(
            &agent,
            &args.control_url,
            "shadow_diagnostics_many",
            json!({
                "projectPath": project_path,
                "files": batch_items,
                "errorsOnly": args.errors_only,
                "timeoutMs": args.timeout_ms,
            }),
            2,
        )?;
        if is_unknown_tool_rpc(&rpc_err) {
            let mut results = Vec::with_capacity(prepared.len());
            let mut total_errs = 0u64;
            let mut total_warns = 0u64;
            let mut ok_all = true;
            for (idx, item) in prepared.iter().enumerate() {
                let mut s_args = json!({
                    "projectPath": project_path,
                    "filePath": item.rel_file_path,
                    "errorsOnly": args.errors_only,
                    "timeoutMs": args.timeout_ms,
                });
                if let Some(ref txt) = item.content {
                    s_args
                        .as_object_mut()
                        .unwrap()
                        .insert("content".to_string(), Value::String(txt.clone()));
                }
                let ControlCallResponse {
                    is_error: s_err,
                    value: s_val,
                    rpc_error: s_rpc,
                } = post_control(
                    &agent,
                    &args.control_url,
                    "shadow_diagnostics",
                    s_args,
                    10 + idx as u64,
                )?;
                if let Some((_, msg)) = s_rpc {
                    return Err(format!("shadow_diagnostics fallback RPC error: {msg}"));
                }
                if s_err || s_val.get("ok").and_then(Value::as_bool) != Some(true) {
                    ok_all = false;
                }
                total_errs += s_val.get("errorCount").and_then(Value::as_u64).unwrap_or(0);
                total_warns += s_val
                    .get("warningCount")
                    .and_then(Value::as_u64)
                    .unwrap_or(0);
                results.push(s_val);
            }
            let agg = json!({
                "ok": ok_all,
                "mode": "IN_MEMORY_SHADOW_FALLBACK",
                "physicalFileModified": false,
                "projectPath": project_path,
                "fileCount": results.len(),
                "totalErrors": total_errs,
                "totalWarnings": total_warns,
                "results": results,
            });
            (agg, total_errs, ok_all)
        } else if let Some((_, msg)) = rpc_err {
            return Err(format!("shadow_diagnostics_many RPC error: {msg}"));
        } else {
            let ok = !is_err && val.get("ok").and_then(Value::as_bool).unwrap_or(false);
            let errs = val.get("totalErrors").and_then(Value::as_u64).unwrap_or(0);
            (val, errs, ok)
        }
    };

    if !skipped_files.is_empty()
        && let Some(obj) = final_val.as_object_mut()
    {
        obj.insert("skippedFiles".to_string(), Value::Array(skipped_files));
    }

    if args.pretty {
        println!("{}", format_pretty(&final_val));
    } else {
        println!("{}", serde_json::to_string(&final_val).unwrap());
    }
    Ok(all_ok && total_errors == 0)
}

fn main() -> ExitCode {
    match run() {
        Ok(true) => ExitCode::SUCCESS,
        Ok(false) => ExitCode::from(1),
        Err(err) => {
            eprintln!("idea-psi-shadow: {err}");
            ExitCode::from(2)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    #[test]
    fn parses_cli_flags_and_bounds() {
        let parsed = parse_args([
            "--control-url".into(),
            "http://127.0.0.1:64354/mcp".into(),
            "--project".into(),
            "/repo".into(),
            "--file".into(),
            "a.java".into(),
            "--file".into(),
            "b.kt".into(),
            "--errors-only".into(),
            "--physical".into(),
            "--timeout-ms".into(),
            "5000".into(),
            "--pretty".into(),
        ])
        .unwrap();
        assert_eq!(parsed.files, vec!["a.java", "b.kt"]);
        assert!(parsed.errors_only);
        assert!(parsed.physical);
        assert!(parsed.pretty);
        assert_eq!(parsed.timeout_ms, 5000);

        assert!(parse_args([]).is_err());
        assert!(
            parse_args([
                "--file".into(),
                "a".into(),
                "--timeout-ms".into(),
                "100".into()
            ])
            .is_err()
        );
        let too_many: Vec<String> = (0..9)
            .flat_map(|i| ["--file".into(), format!("f{i}.java")])
            .collect();
        assert!(parse_args(too_many).is_err());
    }

    #[test]
    fn selects_longest_matching_ancestor_project() {
        let open = vec![
            "/workspace/monorepo".to_string(),
            "/workspace/monorepo/services/orders".to_string(),
        ];
        let matched = select_longest_ancestor_project(
            &[PathBuf::from(
                "/workspace/monorepo/services/orders/orders-api",
            )],
            &open,
        );
        assert_eq!(
            matched.as_deref(),
            Some("/workspace/monorepo/services/orders")
        );
    }

    #[test]
    fn prepare_file_rejects_binary_and_oversize() {
        let dir = TempDir::new().unwrap();
        let src = dir.path().join("src");
        fs::create_dir_all(&src).unwrap();
        fs::write(src.join("Main.java"), "class Main {}\n").unwrap();
        fs::write(src.join("Bin.java"), b"abc\0def").unwrap();
        fs::write(src.join("Big.java"), vec![b'a'; MAX_SINGLE_BYTES + 1]).unwrap();

        let mut total = 0;
        let ok = prepare_file(
            "src/Main.java",
            dir.path(),
            dir.path(),
            None,
            false,
            &mut total,
        )
        .unwrap();
        assert_eq!(ok.rel_file_path, "src/Main.java");
        assert!(ok.content.is_some());
        let phys = prepare_file(
            "src/Main.java",
            dir.path(),
            dir.path(),
            None,
            true,
            &mut total,
        )
        .unwrap();
        assert!(phys.content.is_none());
        assert!(
            prepare_file(
                "src/Bin.java",
                dir.path(),
                dir.path(),
                None,
                false,
                &mut total
            )
            .is_err()
        );
        assert!(
            prepare_file(
                "src/Big.java",
                dir.path(),
                dir.path(),
                None,
                false,
                &mut total
            )
            .is_err()
        );
    }

    #[test]
    fn parses_git_diff_and_git_base_flags() {
        let gd = parse_args(["--git-diff".into()]).unwrap();
        assert!(gd.git_diff);
        assert_eq!(gd.git_base, None);
        assert!(gd.files.is_empty());

        let gb =
            parse_args(["--git-base".into(), "HEAD~1".into(), "--errors-only".into()]).unwrap();
        assert!(gb.git_diff);
        assert_eq!(gb.git_base.as_deref(), Some("HEAD~1"));
        assert!(gb.errors_only);

        assert!(parse_args(["--git-base".into(), "".into()]).is_err());
    }

    #[test]
    fn filters_jvm_extensions_case_insensitively() {
        assert!(is_jvm_source_path(Path::new("src/Main.java")));
        assert!(is_jvm_source_path(Path::new("src/App.kt")));
        assert!(is_jvm_source_path(Path::new("build.gradle.kts")));
        assert!(is_jvm_source_path(Path::new("Script.GROOVY")));
        assert!(!is_jvm_source_path(Path::new("README.md")));
        assert!(!is_jvm_source_path(Path::new("index.ts")));
        assert!(!is_jvm_source_path(Path::new("main.rs")));
    }

    #[test]
    fn collects_changed_and_untracked_jvm_files_excluding_deleted_and_non_jvm() {
        let dir = TempDir::new().unwrap();
        let repo = dir.path();
        assert!(
            Command::new("git")
                .args(["-C", &repo.to_string_lossy(), "init", "-q", "-b", "main"])
                .status()
                .unwrap()
                .success()
        );
        assert!(
            Command::new("git")
                .args([
                    "-C",
                    &repo.to_string_lossy(),
                    "config",
                    "user.email",
                    "t@t.local"
                ])
                .status()
                .unwrap()
                .success()
        );
        assert!(
            Command::new("git")
                .args(["-C", &repo.to_string_lossy(), "config", "user.name", "T"])
                .status()
                .unwrap()
                .success()
        );

        let src = repo.join("src");
        fs::create_dir_all(&src).unwrap();
        fs::write(src.join("Keep.java"), "class Keep {}\n").unwrap();
        fs::write(src.join("ToDelete.java"), "class ToDelete {}\n").unwrap();
        fs::write(repo.join("README.md"), "# init\n").unwrap();
        assert!(
            Command::new("git")
                .args(["-C", &repo.to_string_lossy(), "add", "."])
                .status()
                .unwrap()
                .success()
        );
        assert!(
            Command::new("git")
                .args(["-C", &repo.to_string_lossy(), "commit", "-qm", "init"])
                .status()
                .unwrap()
                .success()
        );

        // Modify Keep.java, add New.kt, delete ToDelete.java, modify README.md
        fs::write(src.join("Keep.java"), "class Keep { int x = 1; }\n").unwrap();
        fs::write(src.join("New.kt"), "class New\n").unwrap();
        fs::remove_file(src.join("ToDelete.java")).unwrap();
        fs::write(repo.join("README.md"), "# updated\n").unwrap();

        let collected = collect_git_changed_jvm_files(repo, None).unwrap();
        let names: Vec<String> = collected
            .iter()
            .filter_map(|p| p.file_name().map(|n| n.to_string_lossy().into_owned()))
            .collect();
        assert_eq!(names, vec!["Keep.java", "New.kt"]);
    }

    #[test]
    fn format_pretty_warns_when_module_unbound() {
        let single_unbound = format_pretty(&json!({
            "ok": true,
            "mode": "IN_MEMORY_SHADOW",
            "sourceMode": "OPEN_PROJECT_PSI",
            "filePath": "a.kt",
            "errorCount": 2,
            "warningCount": 0,
            "moduleBound": false,
            "problems": []
        }));
        assert!(single_unbound.contains("sourceMode=OPEN_PROJECT_PSI"));
        assert!(
            single_unbound
                .contains("[WARN moduleBound=false: classpath unresolved; syntax-only reliable]")
        );

        let batch_mixed = format_pretty(&json!({
            "ok": true,
            "mode": "IN_MEMORY_SHADOW_BATCH",
            "results": [
                {"filePath": "unbound.kt", "errorCount": 1, "warningCount": 0, "shadowCacheHit": false, "moduleBound": false},
                {"filePath": "bound.java", "errorCount": 0, "warningCount": 1, "shadowCacheHit": true, "moduleBound": true}
            ]
        }));
        let unbound_line = batch_mixed
            .lines()
            .find(|l| l.contains("unbound.kt"))
            .unwrap();
        let bound_line = batch_mixed
            .lines()
            .find(|l| l.contains("bound.java"))
            .unwrap();
        assert!(
            unbound_line
                .contains("[WARN moduleBound=false: classpath unresolved; syntax-only reliable]")
        );
        assert!(!bound_line.contains("WARN moduleBound=false"));
    }
}
