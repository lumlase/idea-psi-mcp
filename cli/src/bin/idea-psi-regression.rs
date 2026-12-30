//! Live read-only IDEA control-plane regression runner (replaces legacy version-pinned Python regression scripts).

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::time::{Duration, Instant};

use idea_psi_mcp_cli::control_client::{
    ControlCallResponse, list_control_tools, post_control, post_control_batch, resolve_control_url,
};
use serde::Serialize;
use serde_json::{Value, json};

const REQUEST_TIMEOUT_MS: u64 = 15_000;
const MAX_PROBE_FILE_BYTES: u64 = 256 * 1024;
const PREFERRED_PROBE_REL: &str =
    "engineering/ops/agent-idea/src/debugTest/java/demo/Debuggee.java";
const EXPECTED_CORE_TOOLS: &[&str] = &[
    "capabilities",
    "health",
    "projects",
    "shadow_diagnostics",
    "shadow_diagnostics_many",
    "symbol_context_readonly",
    "file_outline_readonly",
    "file_outline_many",
    "symbol_search_readonly",
    "call_hierarchy_readonly",
    "type_hierarchy_readonly",
];

#[derive(Debug, PartialEq, Eq)]
struct CliArgs {
    control_url: String,
    pretty: bool,
    help: bool,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct CheckResult {
    name: String,
    passed: bool,
    duration_ms: u64,
    detail: Value,
}

#[derive(Debug, Clone)]
struct ProbeTarget {
    project_path: String,
    rel_file: String,
    content: String,
}

#[derive(Debug, Clone)]
struct SymbolPos {
    name: String,
    line: u64,
    column: u64,
}

fn parse_args<I>(iter: I) -> Result<CliArgs, String>
where
    I: IntoIterator<Item = String>,
{
    let mut control_url = resolve_control_url();
    let mut pretty = false;
    let mut it = iter.into_iter();
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "-h" | "--help" => {
                return Ok(CliArgs {
                    control_url,
                    pretty,
                    help: true,
                });
            }
            "--pretty" => pretty = true,
            "--control-url" | "--url" => {
                control_url = it.next().ok_or("--control-url requires a value")?;
            }
            other => return Err(format!("unknown argument: {other}")),
        }
    }
    Ok(CliArgs {
        control_url,
        pretty,
        help: false,
    })
}

fn call_tool(
    agent: &ureq::Agent,
    url: &str,
    req_id: &mut u64,
    tool: &str,
    args: Value,
) -> Result<Value, String> {
    let id = *req_id;
    *req_id += 1;
    let ControlCallResponse {
        is_error,
        value,
        rpc_error,
    } = post_control(agent, url, tool, args, id)?;
    if let Some((code, msg)) = rpc_error {
        return Err(format!("{tool} RPC error ({code}): {msg}"));
    }
    if is_error {
        return Err(format!("{tool} returned isError=true: {value}"));
    }
    Ok(value)
}

fn find_first_java_file(root: &Path, max_depth: usize) -> Option<PathBuf> {
    let mut stack = vec![(root.to_path_buf(), 0usize)];
    while let Some((dir, depth)) = stack.pop() {
        let Ok(entries) = fs::read_dir(&dir) else {
            continue;
        };
        let mut paths: Vec<PathBuf> = entries.flatten().map(|e| e.path()).collect();
        paths.sort();
        for p in paths {
            let Ok(meta) = fs::symlink_metadata(&p) else {
                continue;
            };
            if meta.file_type().is_symlink() {
                continue;
            }
            if meta.is_dir() {
                let name = p.file_name().and_then(|s| s.to_str()).unwrap_or("");
                if !matches!(
                    name,
                    ".git" | ".idea" | ".gradle" | "build" | "target" | "node_modules" | "out"
                ) && depth < max_depth
                {
                    stack.push((p, depth + 1));
                }
            } else if meta.is_file()
                && p.extension().and_then(|e| e.to_str()) == Some("java")
                && meta.len() > 0
                && meta.len() <= MAX_PROBE_FILE_BYTES
            {
                return Some(p);
            }
        }
    }
    None
}

fn select_probe_target(open_projects: &[String]) -> Option<ProbeTarget> {
    for proj in open_projects {
        let preferred = Path::new(proj).join(PREFERRED_PROBE_REL);
        if preferred.is_file()
            && let Ok(content) = fs::read_to_string(&preferred)
        {
            return Some(ProbeTarget {
                project_path: proj.clone(),
                rel_file: PREFERRED_PROBE_REL.to_string(),
                content,
            });
        }
    }
    for proj in open_projects {
        let proj_path = Path::new(proj);
        if let Some(found) = find_first_java_file(proj_path, 8)
            && let Ok(rel) = found.strip_prefix(proj_path)
            && let Ok(content) = fs::read_to_string(&found)
        {
            return Some(ProbeTarget {
                project_path: proj.clone(),
                rel_file: rel.to_string_lossy().replace('\\', "/"),
                content,
            });
        }
    }
    None
}

fn extract_symbol_positions(items: &[Value]) -> (Option<SymbolPos>, Option<SymbolPos>) {
    let mut class_pos: Option<SymbolPos> = None;
    let mut method_pos: Option<SymbolPos> = None;
    for item in items {
        let kind = item.get("kind").and_then(Value::as_str).unwrap_or("");
        let name = item
            .get("name")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let line = item.get("line").and_then(Value::as_u64).unwrap_or(0);
        let column = item.get("column").and_then(Value::as_u64).unwrap_or(0);
        if line == 0 || column == 0 || name.is_empty() {
            continue;
        }
        if class_pos.is_none() && kind.to_ascii_lowercase().contains("class") {
            class_pos = Some(SymbolPos {
                name: name.clone(),
                line,
                column,
            });
        }
        if method_pos.is_none() && kind.to_ascii_lowercase().contains("method") {
            method_pos = Some(SymbolPos { name, line, column });
        }
    }
    (class_pos, method_pos)
}

fn semver_at_least_0_1(version: &str, min_patch: u64) -> bool {
    let mut parts = version.trim().split('.');
    let Some(major) = parts.next().and_then(|s| s.parse::<u64>().ok()) else {
        return false;
    };
    let Some(minor) = parts.next().and_then(|s| s.parse::<u64>().ok()) else {
        return false;
    };
    let Some(patch_raw) = parts.next() else {
        return false;
    };
    let patch_digits: String = patch_raw
        .chars()
        .take_while(|c| c.is_ascii_digit())
        .collect();
    let Ok(patch) = patch_digits.parse::<u64>() else {
        return false;
    };
    (major, minor, patch) >= (0, 1, min_patch)
}

fn record_check<F>(name: &str, f: F) -> CheckResult
where
    F: FnOnce() -> Result<Value, String>,
{
    let started = Instant::now();
    match f() {
        Ok(detail) => CheckResult {
            name: name.to_string(),
            passed: true,
            duration_ms: started.elapsed().as_millis() as u64,
            detail,
        },
        Err(err) => CheckResult {
            name: name.to_string(),
            passed: false,
            duration_ms: started.elapsed().as_millis() as u64,
            detail: json!({ "error": err }),
        },
    }
}

fn run_suite(control_url: &str) -> (bool, Value) {
    let total_start = Instant::now();
    let agent = ureq::AgentBuilder::new()
        .timeout(Duration::from_millis(REQUEST_TIMEOUT_MS))
        .build();
    let mut req_id = 1u64;
    let mut checks: Vec<CheckResult> = Vec::new();

    // 1. Baseline health
    let mut plugin_version = String::new();
    let mut baseline_failures = 0u64;
    let c_health_init = record_check("health_baseline", || {
        let val = call_tool(&agent, control_url, &mut req_id, "health", json!({}))?;
        let ver = val
            .get("pluginVersion")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| "health missing pluginVersion".to_string())?;
        plugin_version = ver.to_string();
        baseline_failures = val.get("failures").and_then(Value::as_u64).unwrap_or(0);
        let f_leases = val
            .get("activeFileLeases")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let s_leases = val
            .get("activeSemanticLeases")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        Ok(json!({
            "pluginVersion": plugin_version,
            "failures": baseline_failures,
            "activeFileLeases": f_leases,
            "activeSemanticLeases": s_leases,
        }))
    });
    checks.push(c_health_init);

    // 2. tools/list
    let mut advertised_tools: Vec<String> = Vec::new();
    checks.push(record_check("tools_list", || {
        let id = req_id;
        req_id += 1;
        let tools = list_control_tools(&agent, control_url, id)?;
        let missing: Vec<&str> = EXPECTED_CORE_TOOLS
            .iter()
            .copied()
            .filter(|expected| !tools.iter().any(|t| t == expected))
            .collect();
        if !missing.is_empty() {
            return Err(format!("missing expected tools: {missing:?}"));
        }
        advertised_tools = tools.clone();
        Ok(json!({ "toolCount": tools.len() }))
    }));

    // 3. capabilities (empty + exact toolName schema lookup)
    checks.push(record_check("capabilities", || {
        let all_caps = call_tool(&agent, control_url, &mut req_id, "capabilities", json!({}))?;
        if all_caps.get("ok").and_then(Value::as_bool) != Some(true) {
            return Err(format!("capabilities({{}}) returned ok!=true: {all_caps}"));
        }
        let first_tool = all_caps
            .get("tools")
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(|t| t.get("name"))
            .and_then(Value::as_str)
            .unwrap_or("read_file")
            .to_string();
        let exact = call_tool(
            &agent,
            control_url,
            &mut req_id,
            "capabilities",
            json!({ "toolName": first_tool }),
        )?;
        if exact.get("ok").and_then(Value::as_bool) != Some(true) {
            return Err(format!("capabilities(toolName) returned ok!=true: {exact}"));
        }
        let has_schema = exact
            .get("tools")
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(|t| t.get("inputSchema"))
            .is_some();
        if !has_schema {
            return Err(format!(
                "capabilities(toolName) missing inputSchema: {exact}"
            ));
        }
        Ok(json!({ "schemaVerifiedTool": first_tool, "totalTools": all_caps.get("totalTools") }))
    }));

    // 4. projects + dynamic Java probe selection
    let mut probe_target: Option<ProbeTarget> = None;
    checks.push(record_check("projects_discovery", || {
        let val = call_tool(&agent, control_url, &mut req_id, "projects", json!({}))?;
        if val.get("ok").and_then(Value::as_bool) != Some(true) {
            return Err(format!("projects returned ok!=true: {val}"));
        }
        let open: Vec<String> = val
            .get("projects")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(|p| {
                        p.get("projectPath")
                            .and_then(Value::as_str)
                            .map(str::to_string)
                    })
                    .collect()
            })
            .unwrap_or_default();
        if open.is_empty() {
            return Err("no open projects in IDEA instance".to_string());
        }
        let target = select_probe_target(&open).ok_or_else(|| {
            format!("could not find a readable .java probe file inside open projects {open:?}")
        })?;
        let detail = json!({
            "openProjects": open.len(),
            "selectedProject": target.project_path,
            "probeFile": target.rel_file,
        });
        probe_target = Some(target);
        Ok(detail)
    }));

    // 5-11. Outline, search, semantic queries, shadow diagnostics on the probe file
    let mut class_pos: Option<SymbolPos> = None;
    let mut method_pos: Option<SymbolPos> = None;
    if let Some(ref target) = probe_target {
        checks.push(record_check("file_outline_readonly", || {
            let phys = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "file_outline_readonly",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "includeFields": false,
                    "maxDepth": 2,
                    "maxItems": 60,
                }),
            )?;
            if phys.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!("physical file_outline_readonly failed: {phys}"));
            }
            let shadow = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "file_outline_readonly",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "content": target.content,
                    "includeFields": false,
                    "maxDepth": 2,
                    "maxItems": 60,
                }),
            )?;
            if shadow.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!("shadow file_outline_readonly failed: {shadow}"));
            }
            let items = phys
                .get("items")
                .and_then(Value::as_array)
                .ok_or_else(|| "outline missing items array".to_string())?;
            let (cp, mp) = extract_symbol_positions(items);
            class_pos = cp;
            method_pos = mp;
            Ok(json!({
                "physicalSourceMode": phys.get("sourceMode"),
                "shadowSourceMode": shadow.get("sourceMode"),
                "itemCount": items.len(),
            }))
        }));

        checks.push(record_check("file_outline_many", || {
            let batch = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "file_outline_many",
                json!({
                    "projectPath": target.project_path,
                    "files": [{ "filePath": target.rel_file }],
                    "includeFields": false,
                    "maxDepth": 2,
                    "maxItems": 60,
                }),
            )?;
            if batch.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!("file_outline_many failed: {batch}"));
            }
            Ok(json!({
                "fileCount": batch.get("fileCount"),
                "totalItems": batch.get("totalItems"),
            }))
        }));

        let search_query = class_pos
            .as_ref()
            .map(|c| c.name.as_str())
            .unwrap_or("Main")
            .to_string();
        checks.push(record_check("symbol_search_readonly", || {
            let val = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "symbol_search_readonly",
                json!({
                    "projectPath": target.project_path,
                    "query": search_query,
                    "kind": "all",
                    "includeLibraries": false,
                    "limit": 10,
                }),
            )?;
            if val.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!("symbol_search_readonly failed: {val}"));
            }
            Ok(json!({
                "query": val.get("query"),
                "count": val.get("count"),
            }))
        }));

        if let Some(sym) = method_pos.as_ref().or(class_pos.as_ref()) {
            checks.push(record_check("symbol_context_readonly", || {
                let val = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "symbol_context_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "line": sym.line,
                        "column": sym.column,
                        "impact": false,
                        "maxResults": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if val.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("symbol_context_readonly failed: {val}"));
                }
                Ok(json!({
                    "symbolName": sym.name,
                    "line": sym.line,
                    "column": sym.column,
                }))
            }));
        }

        if let Some(ref mpos) = method_pos {
            checks.push(record_check("call_hierarchy_readonly", || {
                let inc = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "call_hierarchy_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "line": mpos.line,
                        "column": mpos.column,
                        "direction": "incoming",
                        "depth": 1,
                        "maxNodes": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if inc.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("call_hierarchy incoming failed: {inc}"));
                }
                let out = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "call_hierarchy_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "line": mpos.line,
                        "column": mpos.column,
                        "direction": "outgoing",
                        "depth": 1,
                        "maxNodes": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if out.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("call_hierarchy outgoing failed: {out}"));
                }
                Ok(json!({
                    "method": mpos.name,
                    "incomingNodes": inc.get("nodeCount"),
                    "outgoingNodes": out.get("nodeCount"),
                }))
            }));

            let has_both_calls = advertised_tools.iter().any(|t| t == "symbol_body_readonly");
            checks.push(record_check("call_hierarchy_both", || {
                if !has_both_calls {
                    return Ok(json!({
                        "skipped": true,
                        "reason": "REQUIRES_PLUGIN_0_1_51",
                    }));
                }
                let both = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "call_hierarchy_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "line": mpos.line,
                        "column": mpos.column,
                        "direction": "both",
                        "depth": 1,
                        "maxNodes": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if both.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("call_hierarchy both failed: {both}"));
                }
                Ok(json!({
                    "method": mpos.name,
                    "nodeCount": both.get("nodeCount"),
                    "edgeCount": both.get("edgeCount"),
                }))
            }));

            let has_symbol_body = advertised_tools.iter().any(|t| t == "symbol_body_readonly");
            checks.push(record_check("symbol_body_readonly", || {
                if !has_symbol_body {
                    return Ok(json!({
                        "skipped": true,
                        "reason": "REQUIRES_PLUGIN_0_1_51",
                    }));
                }
                let by_pos = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "symbol_body_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "line": mpos.line,
                        "column": mpos.column,
                        "includeDoc": true,
                        "maxLines": 100,
                    }),
                )?;
                if by_pos.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("symbol_body_readonly(pos) failed: {by_pos}"));
                }
                let shadow = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "symbol_body_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "symbolName": mpos.name,
                        "content": target.content,
                        "includeDoc": true,
                        "maxLines": 100,
                    }),
                )?;
                if shadow.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("symbol_body_readonly(shadow) failed: {shadow}"));
                }
                Ok(json!({
                    "symbol": mpos.name,
                    "returnedLines": by_pos.get("returnedLines"),
                    "shadowSourceMode": shadow.get("sourceMode"),
                }))
            }));
        }

        if let Some(ref cpos) = class_pos {
            checks.push(record_check("type_hierarchy_readonly", || {
                let val = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "type_hierarchy_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "line": cpos.line,
                        "column": cpos.column,
                        "direction": "both",
                        "depth": 1,
                        "maxNodes": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if val.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("type_hierarchy_readonly failed: {val}"));
                }
                Ok(json!({
                    "class": cpos.name,
                    "nodeCount": val.get("nodeCount"),
                    "edgeCount": val.get("edgeCount"),
                }))
            }));
        }

        checks.push(record_check("shadow_diagnostics", || {
            let val = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "shadow_diagnostics",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "content": target.content,
                    "errorsOnly": false,
                    "timeoutMs": 8000,
                }),
            )?;
            if val.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!("shadow_diagnostics failed: {val}"));
            }
            if val.get("physicalFileModified").and_then(Value::as_bool) != Some(false) {
                return Err("shadow_diagnostics violated physicalFileModified=false".to_string());
            }
            Ok(json!({
                "mode": val.get("mode"),
                "errorCount": val.get("errorCount"),
                "warningCount": val.get("warningCount"),
                "physicalFileModified": val.get("physicalFileModified"),
            }))
        }));
    }

    let supports_0152 = semver_at_least_0_1(&plugin_version, 52);
    checks.push(record_check("jsonrpc_batch", || {
        if !supports_0152 {
            return Ok(json!({
                "skipped": true,
                "reason": "REQUIRES_PLUGIN_0_1_52",
                "pluginVersion": plugin_version,
            }));
        }
        let mut batch_calls: Vec<(&str, Value)> =
            vec![("health", json!({})), ("projects", json!({}))];
        if let Some(ref target) = probe_target {
            batch_calls.push((
                "file_outline_readonly",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "includeFields": false,
                    "maxDepth": 1,
                    "maxItems": 20,
                }),
            ));
        }
        let start_id = req_id;
        req_id += batch_calls.len() as u64;
        let responses = post_control_batch(&agent, control_url, &batch_calls, start_id)?;
        for (idx, resp) in responses.iter().enumerate() {
            if let Some((_, msg)) = &resp.rpc_error {
                return Err(format!("batch item {idx} RPC error: {msg}"));
            }
            let item_ok = if batch_calls[idx].0 == "health" {
                resp.value.get("pluginVersion").is_some()
            } else {
                resp.value.get("ok").and_then(Value::as_bool) == Some(true)
            };
            if resp.is_error || !item_ok {
                return Err(format!(
                    "batch item {idx} ({}) failed: {}",
                    batch_calls[idx].0, resp.value
                ));
            }
        }
        Ok(json!({
            "batchItems": responses.len(),
            "pluginVersion": responses[0].value.get("pluginVersion"),
        }))
    }));

    checks.push(record_check("symbol_name_resolution", || {
        if !supports_0152 {
            return Ok(json!({
                "skipped": true,
                "reason": "REQUIRES_PLUGIN_0_1_52",
                "pluginVersion": plugin_version,
            }));
        }
        let Some(ref target) = probe_target else {
            return Ok(json!({ "skipped": true, "reason": "NO_PROBE_TARGET" }));
        };
        let mut tested = Vec::new();
        if let Some(ref mpos) = method_pos {
            let sym_val = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "symbol_context_readonly",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "symbolName": mpos.name,
                    "impact": false,
                    "maxResults": 10,
                    "timeoutMs": 5000,
                }),
            )?;
            if sym_val.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!(
                    "symbol_context_readonly(symbolName) failed: {sym_val}"
                ));
            }
            tested.push("symbol_context_readonly");

            let calls_val = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "call_hierarchy_readonly",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "symbolName": mpos.name,
                    "direction": "both",
                    "depth": 1,
                    "maxNodes": 20,
                    "timeoutMs": 5000,
                }),
            )?;
            if calls_val.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!(
                    "call_hierarchy_readonly(symbolName) failed: {calls_val}"
                ));
            }
            tested.push("call_hierarchy_readonly");
        }
        if let Some(ref cpos) = class_pos {
            let types_val = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "type_hierarchy_readonly",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "symbolName": cpos.name,
                    "direction": "both",
                    "depth": 1,
                    "maxNodes": 20,
                    "timeoutMs": 5000,
                }),
            )?;
            if types_val.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!(
                    "type_hierarchy_readonly(symbolName) failed: {types_val}"
                ));
            }
            tested.push("type_hierarchy_readonly");
        }
        Ok(json!({ "tested": tested }))
    }));

    let supports_0153 = semver_at_least_0_1(&plugin_version, 53);
    checks.push(record_check("compact_and_scoped_queries", || {
        if !supports_0153 {
            return Ok(json!({
                "skipped": true,
                "reason": "REQUIRES_PLUGIN_0_1_53",
                "pluginVersion": plugin_version,
            }));
        }
        let health_val = call_tool(&agent, control_url, &mut req_id, "health", json!({}))?;
        let compact_count = health_val
            .get("transport")
            .and_then(|t| t.get("compactResponses"))
            .and_then(Value::as_u64)
            .unwrap_or(0);
        if compact_count == 0 {
            return Err("expected transport.compactResponses > 0 on 0.1.53+".to_string());
        }
        let mut search_scope_mode = Value::Null;
        let mut symbol_scope_mode = Value::Null;
        if let Some(ref target) = probe_target {
            let prefix = Path::new(&target.rel_file)
                .parent()
                .map(|p| p.to_string_lossy().into_owned())
                .unwrap_or_else(|| "engineering".to_string());
            let srch = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "symbol_search_readonly",
                json!({
                    "projectPath": target.project_path,
                    "query": class_pos.as_ref().map(|c| c.name.as_str()).unwrap_or("Debuggee"),
                    "kind": "all",
                    "pathPrefix": prefix,
                    "limit": 10,
                    "timeoutMs": 5000,
                }),
            )?;
            if srch.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!("scoped symbol_search_readonly failed: {srch}"));
            }
            if srch.get("timedOut").and_then(Value::as_bool) != Some(false) {
                return Err(format!(
                    "symbol_search_readonly unexpected timedOut: {srch}"
                ));
            }
            search_scope_mode = srch.get("scopeMode").cloned().unwrap_or(Value::Null);

            if let Some(ref mpos) = method_pos {
                let sym = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "symbol_context_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "symbolName": mpos.name,
                        "pathPrefix": prefix,
                        "excludeTests": true,
                        "maxResults": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if sym.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!("scoped symbol_context_readonly failed: {sym}"));
                }
                symbol_scope_mode = sym.get("scopeMode").cloned().unwrap_or(Value::Null);
            }
        }
        Ok(json!({
            "compactResponses": compact_count,
            "searchScopeMode": search_scope_mode,
            "symbolScopeMode": symbol_scope_mode,
        }))
    }));

    let supports_0154 = semver_at_least_0_1(&plugin_version, 54);
    checks.push(record_check(
        "physical_diagnostics_and_scoped_hierarchies",
        || {
            if !supports_0154 {
                return Ok(json!({
                    "skipped": true,
                    "reason": "REQUIRES_PLUGIN_0_1_54",
                    "pluginVersion": plugin_version,
                }));
            }
            let Some(ref target) = probe_target else {
                return Ok(json!({ "skipped": true, "reason": "NO_PROBE_TARGET" }));
            };
            let phys_diag = call_tool(
                &agent,
                control_url,
                &mut req_id,
                "shadow_diagnostics",
                json!({
                    "projectPath": target.project_path,
                    "filePath": target.rel_file,
                    "errorsOnly": false,
                    "timeoutMs": 8000,
                }),
            )?;
            if phys_diag.get("ok").and_then(Value::as_bool) != Some(true) {
                return Err(format!("physical shadow_diagnostics failed: {phys_diag}"));
            }
            if phys_diag.get("sourceMode").and_then(Value::as_str) != Some("OPEN_PROJECT_PSI") {
                return Err(format!(
                    "expected sourceMode=OPEN_PROJECT_PSI on omitted content: {phys_diag}"
                ));
            }
            let prefix = Path::new(&target.rel_file)
                .parent()
                .map(|p| p.to_string_lossy().into_owned())
                .unwrap_or_else(|| "engineering".to_string());
            let mut tested_hierarchies = Vec::new();
            if let Some(ref mpos) = method_pos {
                let calls_val = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "call_hierarchy_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "symbolName": mpos.name,
                        "pathPrefix": prefix,
                        "excludeTests": true,
                        "direction": "both",
                        "depth": 1,
                        "maxNodes": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if calls_val.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!(
                        "scoped call_hierarchy_readonly failed: {calls_val}"
                    ));
                }
                tested_hierarchies.push("call_hierarchy_readonly");
            }
            if let Some(ref cpos) = class_pos {
                let types_val = call_tool(
                    &agent,
                    control_url,
                    &mut req_id,
                    "type_hierarchy_readonly",
                    json!({
                        "projectPath": target.project_path,
                        "filePath": target.rel_file,
                        "symbolName": cpos.name,
                        "pathPrefix": prefix,
                        "excludeTests": true,
                        "direction": "both",
                        "depth": 1,
                        "maxNodes": 20,
                        "timeoutMs": 5000,
                    }),
                )?;
                if types_val.get("ok").and_then(Value::as_bool) != Some(true) {
                    return Err(format!(
                        "scoped type_hierarchy_readonly failed: {types_val}"
                    ));
                }
                tested_hierarchies.push("type_hierarchy_readonly");
            }
            Ok(json!({
                "sourceMode": phys_diag.get("sourceMode"),
                "testedHierarchies": tested_hierarchies,
            }))
        },
    ));

    // 12. Final health & lease-leak guard
    checks.push(record_check("health_final", || {
        let val = call_tool(&agent, control_url, &mut req_id, "health", json!({}))?;
        let f_leases = val
            .get("activeFileLeases")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let s_leases = val
            .get("activeSemanticLeases")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        let end_failures = val.get("failures").and_then(Value::as_u64).unwrap_or(0);
        if f_leases != 0 || s_leases != 0 {
            return Err(format!(
                "lease leak detected after readonly regression: file={f_leases} semantic={s_leases}"
            ));
        }
        if end_failures > baseline_failures {
            return Err(format!(
                "IDEA failure counter grew during regression: before={baseline_failures} after={end_failures}"
            ));
        }
        Ok(json!({
            "activeFileLeases": f_leases,
            "activeSemanticLeases": s_leases,
            "baselineFailures": baseline_failures,
            "endFailures": end_failures,
        }))
    }));

    let passed_count = checks.iter().filter(|c| c.passed).count();
    let all_ok = passed_count == checks.len();
    let report = json!({
        "ok": all_ok,
        "controlUrl": control_url,
        "pluginVersion": plugin_version,
        "totalChecks": checks.len(),
        "passedChecks": passed_count,
        "durationMs": total_start.elapsed().as_millis() as u64,
        "checks": checks,
    });
    (all_ok, report)
}

fn main() -> ExitCode {
    let args = match parse_args(env::args().skip(1)) {
        Ok(a) => a,
        Err(err) => {
            eprintln!("idea-psi-regression: {err}");
            return ExitCode::from(2);
        }
    };
    if args.help {
        println!("usage: idea-psi-regression [--control-url URL] [--pretty]");
        return ExitCode::SUCCESS;
    }
    let (ok, report) = run_suite(&args.control_url);
    if args.pretty {
        println!("{}", serde_json::to_string_pretty(&report).unwrap());
    } else {
        println!("{}", serde_json::to_string(&report).unwrap());
    }
    if ok {
        ExitCode::SUCCESS
    } else {
        ExitCode::from(1)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    #[test]
    fn parses_cli_flags() {
        let a = parse_args([
            "--pretty".into(),
            "--url".into(),
            "http://127.0.0.1:1/mcp".into(),
        ])
        .unwrap();
        assert!(a.pretty);
        assert_eq!(a.control_url, "http://127.0.0.1:1/mcp");
        assert!(parse_args(["--bogus".into()]).is_err());
    }

    #[test]
    fn extracts_class_and_method_positions_from_outline() {
        let items = vec![
            json!({"name": "Debuggee", "kind": "PsiClassImpl", "line": 4, "column": 20}),
            json!({"name": "twice(int): int", "kind": "PsiMethodImpl", "line": 12, "column": 16}),
        ];
        let (cls, meth) = extract_symbol_positions(&items);
        let c = cls.unwrap();
        assert_eq!(c.name, "Debuggee");
        assert_eq!((c.line, c.column), (4, 20));
        let m = meth.unwrap();
        assert_eq!((m.line, m.column), (12, 16));
    }

    #[test]
    fn selects_preferred_or_fallback_java_probe() {
        let dir = TempDir::new().unwrap();
        let proj = dir.path().join("proj");
        let preferred = proj.join(PREFERRED_PROBE_REL);
        fs::create_dir_all(preferred.parent().unwrap()).unwrap();
        fs::write(&preferred, "package demo; class Debuggee {}").unwrap();

        let target = select_probe_target(&[proj.to_string_lossy().into_owned()]).unwrap();
        assert_eq!(target.rel_file, PREFERRED_PROBE_REL);

        fs::remove_file(&preferred).unwrap();
        let alt = proj.join("src/Example.java");
        fs::create_dir_all(alt.parent().unwrap()).unwrap();
        fs::write(&alt, "class Example {}").unwrap();
        let target2 = select_probe_target(&[proj.to_string_lossy().into_owned()]).unwrap();
        assert_eq!(target2.rel_file, "src/Example.java");
    }
}
