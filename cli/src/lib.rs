use std::collections::{BTreeMap, BTreeSet};
use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::process::Command;
use std::time::{Duration, Instant};

use regex::Regex;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

pub fn sha256_bytes(data: &[u8]) -> String {
    hex::encode(Sha256::digest(data))
}

pub fn sha256_file(path: &Path) -> io::Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

pub fn collect_files_recursive(root: &Path) -> io::Result<Vec<PathBuf>> {
    let mut out = Vec::new();
    if !root.exists() {
        return Ok(out);
    }
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        for entry in fs::read_dir(&dir)? {
            let entry = entry?;
            let p = entry.path();
            let meta = fs::symlink_metadata(&p)?;
            if meta.is_dir() && !meta.file_type().is_symlink() {
                stack.push(p);
            } else if meta.is_file() || meta.file_type().is_symlink() {
                out.push(p);
            }
        }
    }
    out.sort();
    Ok(out)
}

/// Resolve a prepared SDK or the pinned public Build mirror (`sdk_resolver.py`).
pub fn resolve_sdk(
    local: &Path,
    cache: &Path,
    cache_pin: &str,
) -> Result<(PathBuf, BTreeMap<String, String>), String> {
    let sdk = if local.exists() { local } else { cache };
    let raw = fs::read(sdk.join("sha256.json")).map_err(|e| format!("SDK_MANIFEST_FORMAT: {e}"))?;
    if sdk == cache && sha256_bytes(&raw) != cache_pin {
        return Err("SDK_MANIFEST_PIN".to_string());
    }
    let val: Value = serde_json::from_slice(&raw).map_err(|_| "SDK_MANIFEST_FORMAT".to_string())?;
    let obj = val
        .as_object()
        .filter(|m| !m.is_empty())
        .ok_or_else(|| "SDK_MANIFEST_FORMAT".to_string())?;

    let root = fs::canonicalize(sdk).map_err(|_| "SDK_PATH".to_string())?;
    let hex64 = Regex::new(r"^[0-9a-f]{64}$").unwrap();
    let mut manifest = BTreeMap::new();

    for (name, digest_val) in obj {
        let rel = Path::new(name);
        if rel.is_absolute()
            || rel.as_os_str().is_empty()
            || rel.components().any(|c| matches!(c, Component::ParentDir))
        {
            return Err("SDK_PATH".to_string());
        }
        let file = sdk.join(rel);
        if fs::symlink_metadata(&file).is_ok_and(|m| m.file_type().is_symlink()) {
            return Err("SDK_PATH".to_string());
        }
        let Ok(canon) = fs::canonicalize(&file) else {
            return Err("SDK_PATH".to_string());
        };
        if !canon.starts_with(&root) {
            return Err("SDK_PATH".to_string());
        }
        let Some(digest) = digest_val.as_str() else {
            return Err(format!("SDK_FILE_HASH: {name}"));
        };
        if !hex64.is_match(digest)
            || sha256_file(&file).map_err(|_| format!("SDK_FILE_HASH: {name}"))? != digest
        {
            return Err(format!("SDK_FILE_HASH: {name}"));
        }
        manifest.insert(name.clone(), digest.to_string());
    }

    let mut actual = BTreeSet::new();
    for p in collect_files_recursive(sdk).map_err(|e| e.to_string())? {
        if p.extension().and_then(|s| s.to_str()) == Some("jar") {
            let rel = p
                .strip_prefix(sdk)
                .map_err(|e| e.to_string())?
                .to_string_lossy()
                .into_owned();
            actual.insert(rel);
        }
    }
    let expected: BTreeSet<String> = manifest.keys().cloned().collect();
    if actual != expected {
        return Err("SDK_FILE_SET".to_string());
    }
    Ok((sdk.to_path_buf(), manifest))
}

#[derive(Clone, Debug)]
struct ReceiptCase {
    name: String,
    time_secs: f64,
    failure_message: Option<String>,
    error_message: Option<String>,
}

/// Record real compiler and JVM assertion processes as separate JUnit XML steps (`build_receipts.py`).
pub struct BuildReceipts {
    path: PathBuf,
    sdk_sha256: String,
    names: BTreeSet<String>,
    cases: Vec<ReceiptCase>,
}

impl BuildReceipts {
    pub fn new(path: PathBuf, sdk_sha256: String) -> Self {
        Self {
            path,
            sdk_sha256,
            names: BTreeSet::new(),
            cases: Vec::new(),
        }
    }

    pub fn run(&mut self, name: &str, command: &[String]) -> Result<(), String> {
        if !self.names.insert(name.to_string()) {
            return Err("DUPLICATE_BUILD_STEP".to_string());
        }
        let started = Instant::now();
        let outcome = Command::new(&command[0]).args(&command[1..]).status();
        let elapsed = started.elapsed().as_secs_f64();

        let mut case = ReceiptCase {
            name: name.to_string(),
            time_secs: elapsed,
            failure_message: None,
            error_message: None,
        };
        let res = match outcome {
            Ok(status) if status.success() => Ok(()),
            Ok(status) => {
                let code = status.code().unwrap_or(1);
                case.failure_message = Some(format!("Process exit {code}"));
                Err(format!("Process exit {code}"))
            }
            Err(err) => {
                case.error_message = Some(err.to_string());
                Err(err.to_string())
            }
        };
        self.cases.push(case);
        self.flush()?;
        res
    }

    fn flush(&self) -> Result<(), String> {
        if let Some(parent) = self.path.parent() {
            fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        }
        let failures = self
            .cases
            .iter()
            .filter(|c| c.failure_message.is_some())
            .count();
        let errors = self
            .cases
            .iter()
            .filter(|c| c.error_message.is_some())
            .count();

        let mut xml = String::new();
        xml.push_str("<?xml version='1.0' encoding='utf-8'?>\n");
        xml.push_str(&format!(
            "<testsuite name=\"agent_idea.ControlledBuild\" tests=\"{}\" failures=\"{}\" errors=\"{}\" skipped=\"0\">",
            self.cases.len(),
            failures,
            errors
        ));
        xml.push_str(&format!(
            "<properties><property name=\"idea.sdk.manifest.sha256\" value=\"{}\" /></properties>",
            xml_escape(&self.sdk_sha256)
        ));
        for c in &self.cases {
            xml.push_str(&format!(
                "<testcase classname=\"agent_idea.ControlledBuild\" name=\"{}\" time=\"{}\">",
                xml_escape(&c.name),
                c.time_secs
            ));
            if let Some(ref msg) = c.failure_message {
                xml.push_str(&format!("<failure message=\"{}\" />", xml_escape(msg)));
            }
            if let Some(ref msg) = c.error_message {
                xml.push_str(&format!("<error message=\"{}\" />", xml_escape(msg)));
            }
            xml.push_str("</testcase>");
        }
        xml.push_str("</testsuite>\n");

        let tmp = self.path.with_extension("next");
        {
            let mut f = File::create(&tmp).map_err(|e| e.to_string())?;
            f.write_all(xml.as_bytes()).map_err(|e| e.to_string())?;
        }
        fs::rename(&tmp, &self.path).map_err(|e| e.to_string())?;
        Ok(())
    }
}

pub fn xml_escape(s: &str) -> String {
    s.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

const READONLY_MCP_TOOLS: &[&str] = &[
    "agent_idea_projects",
    "agent_idea_project_status",
    "agent_idea_symbol_context",
    "agent_idea_change_impact",
    "read_file",
    "search_text",
    "search_file",
    "search_regex",
    "search_symbol",
    "get_symbol_info",
    "analyze_calls",
    "get_file_problems",
    "lint_files",
    "get_project_modules",
    "get_project_dependencies",
    "list_database_connections",
    "list_database_schemas",
    "list_schema_object_kinds",
    "list_schema_objects",
    "get_database_object_description",
    "fetch_query_result",
];

const READONLY_DB_COMMANDS: &[&str] = &[
    "list_database_connections",
    "list_database_schemas",
    "test_database_connection",
    "fetch_query_result",
];

/// Minimal structured Streamable HTTP validation client (`probe.py`).
pub struct McpClient {
    url: String,
    agent: ureq::Agent,
    session: Option<String>,
    seq: u64,
    pub trace: Vec<Value>,
}

impl McpClient {
    pub fn connect(url: impl Into<String>) -> Result<Self, String> {
        let agent = ureq::AgentBuilder::new()
            .timeout(Duration::from_secs(20))
            .build();
        let mut client = Self {
            url: url.into(),
            agent,
            session: None,
            seq: 0,
            trace: Vec::new(),
        };
        client.initialize()?;
        Ok(client)
    }

    fn initialize(&mut self) -> Result<(), String> {
        self.request(
            "initialize",
            json!({
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": "agent-idea-verifier", "version": "0.1.0"}
            }),
            false,
            false,
        )?;
        self.request("notifications/initialized", json!({}), true, false)?;
        Ok(())
    }

    fn is_readonly_retryable(
        method: &str,
        params: &Value,
        is_http_404: bool,
        is_http_other: bool,
    ) -> bool {
        if is_http_other {
            return false;
        }
        let mut readonly = method == "tools/list";
        if method == "tools/call" {
            let name = params.get("name").and_then(Value::as_str).unwrap_or("");
            if READONLY_MCP_TOOLS.contains(&name) {
                readonly = true;
            } else if name == "agent_idea_config_cleanup" {
                let preview = params
                    .get("arguments")
                    .and_then(|a| a.get("preview"))
                    .and_then(Value::as_bool)
                    .unwrap_or(true);
                if preview {
                    readonly = true;
                }
            } else if name == "execute_tool" {
                let cmd = params
                    .get("arguments")
                    .and_then(|a| a.get("command"))
                    .and_then(Value::as_str)
                    .unwrap_or("");
                let first_word = cmd.split_whitespace().next().unwrap_or("");
                if is_http_404 && READONLY_DB_COMMANDS.contains(&first_word) {
                    readonly = true;
                }
            }
        }
        readonly
    }

    pub fn request(
        &mut self,
        method: &str,
        params: Value,
        notification: bool,
        retried: bool,
    ) -> Result<Option<Value>, String> {
        self.seq += 1;
        let current_seq = self.seq;
        let mut payload = json!({
            "jsonrpc": "2.0",
            "method": method,
            "params": params,
        });
        if !notification {
            payload["id"] = json!(current_seq);
        }
        let body = serde_json::to_string(&payload).map_err(|e| e.to_string())?;
        let start = Instant::now();
        let mut req = self
            .agent
            .post(&self.url)
            .set("Content-Type", "application/json")
            .set("Accept", "application/json, text/event-stream")
            .set("MCP-Protocol-Version", "2025-03-26");
        if let Some(ref sid) = self.session {
            req = req.set("Mcp-Session-Id", sid);
        }

        let response = match req.send_string(&body) {
            Ok(resp) => resp,
            Err(ureq::Error::Status(code, _)) => {
                let is_404 = code == 404;
                if retried || !Self::is_readonly_retryable(method, &params, is_404, !is_404) {
                    return Err(format!("HTTP {code} calling {method}"));
                }
                self.trace.push(json!({
                    "method": method,
                    "recovery": "SESSION_LOST_RECONNECT_ONCE"
                }));
                self.session = None;
                self.initialize()?;
                return self.request(method, params, notification, true);
            }
            Err(ureq::Error::Transport(err)) => {
                if retried || !Self::is_readonly_retryable(method, &params, false, false) {
                    return Err(format!("transport error calling {method}: {err}"));
                }
                self.trace.push(json!({
                    "method": method,
                    "recovery": "SESSION_LOST_RECONNECT_ONCE"
                }));
                self.session = None;
                self.initialize()?;
                return self.request(method, params, notification, true);
            }
        };

        if let Some(sid) = response.header("Mcp-Session-Id") {
            self.session = Some(sid.to_string());
        }
        let raw = response.into_string().map_err(|e| e.to_string())?;
        if notification || raw.trim().is_empty() {
            return Ok(None);
        }

        let result: Value = if raw.trim_start().starts_with('{') {
            serde_json::from_str(&raw).map_err(|e| format!("invalid MCP JSON: {e}"))?
        } else {
            let mut found = None;
            for line in raw.lines() {
                if let Some(data) = line.strip_prefix("data:") {
                    let msg: Value = serde_json::from_str(data.trim())
                        .map_err(|e| format!("invalid SSE JSON: {e}"))?;
                    if msg.get("id").and_then(Value::as_u64) == Some(current_seq) {
                        found = Some(msg);
                        break;
                    }
                }
            }
            found.ok_or_else(|| format!("missing SSE message for id={current_seq}"))?
        };

        let elapsed_ms = start.elapsed().as_millis() as u64;
        self.trace.push(json!({
            "method": method,
            "params": params,
            "result": result,
            "elapsedMs": elapsed_ms,
        }));
        if let Some(err) = result.get("error") {
            return Err(err.to_string());
        }
        Ok(Some(result.get("result").cloned().unwrap_or(Value::Null)))
    }

    pub fn call(&mut self, name: &str, arguments: Value) -> Result<Value, String> {
        self.request(
            "tools/call",
            json!({"name": name, "arguments": arguments}),
            false,
            false,
        )?
        .ok_or_else(|| format!("empty tools/call response for {name}"))
    }
}

pub fn mcp_result_text(result: &Value) -> String {
    result
        .get("content")
        .and_then(Value::as_array)
        .map(|items| {
            items
                .iter()
                .filter(|item| item.get("type").and_then(Value::as_str) == Some("text"))
                .filter_map(|item| item.get("text").and_then(Value::as_str))
                .collect::<Vec<_>>()
                .join("\n")
        })
        .unwrap_or_default()
}

pub fn decode_mcp_tool_json(result: &Value) -> Result<Value, String> {
    let raw = mcp_result_text(result);
    if result.get("isError").and_then(Value::as_bool) == Some(true) {
        return Err(raw);
    }
    serde_json::from_str(&raw).map_err(|e| e.to_string())
}

/// Shared control-plane HTTP JSON-RPC client, worktree project discovery, and path mapping helpers.
pub mod control_client {
    use std::env;
    use std::io::Read;
    use std::path::{Component, Path, PathBuf};
    use std::process::Command;

    use flate2::read::GzDecoder;
    use serde_json::{Value, json};

    pub const DEFAULT_CONTROL_URL: &str = "http://127.0.0.1:64344/mcp";

    pub fn resolve_control_url() -> String {
        env::var("AGENT_IDEA_CONTROL_URL")
            .ok()
            .or_else(|| env::var("LUMA_IDEA_CONTROL_URL").ok())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| DEFAULT_CONTROL_URL.to_string())
    }

    pub struct ControlCallResponse {
        pub is_error: bool,
        pub value: Value,
        pub rpc_error: Option<(i64, String)>,
    }

    fn send_control_json(
        agent: &ureq::Agent,
        url: &str,
        payload: &Value,
        label: &str,
    ) -> Result<Value, String> {
        let raw_payload = serde_json::to_string(payload)
            .map_err(|e| format!("serialize control request '{label}' failed: {e}"))?;
        let resp = agent
            .post(url)
            .set("Content-Type", "application/json")
            .set("Accept", "application/json")
            .set("Accept-Encoding", "gzip")
            .set("X-Agent-Idea-Compact", "1")
            .send_string(&raw_payload)
            .map_err(|e| format!("control request '{label}' failed: {e}"))?;
        let is_gzip = resp
            .header("Content-Encoding")
            .is_some_and(|v| v.to_ascii_lowercase().contains("gzip"));
        let mut raw_body = String::new();
        if is_gzip {
            GzDecoder::new(resp.into_reader())
                .read_to_string(&mut raw_body)
                .map_err(|e| format!("decompress gzip response from control '{label}': {e}"))?;
        } else {
            raw_body = resp
                .into_string()
                .map_err(|e| format!("read response from control '{label}': {e}"))?;
        }
        serde_json::from_str(&raw_body)
            .map_err(|e| format!("invalid JSON from control '{label}': {e}"))
    }

    fn parse_rpc_call_item(body: &Value) -> ControlCallResponse {
        if let Some(err) = body.get("error") {
            let code = err.get("code").and_then(Value::as_i64).unwrap_or(-32000);
            let msg = err
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("RPC error")
                .to_string();
            return ControlCallResponse {
                is_error: true,
                value: err.clone(),
                rpc_error: Some((code, msg)),
            };
        }

        let result = body.get("result").cloned().unwrap_or(Value::Null);
        let is_error = result
            .get("isError")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        if let Some(sc) = result.get("structuredContent")
            && !sc.is_null()
        {
            return ControlCallResponse {
                is_error,
                value: sc.clone(),
                rpc_error: None,
            };
        }
        let text = result
            .get("content")
            .and_then(Value::as_array)
            .and_then(|arr| arr.first())
            .and_then(|item| item.get("text"))
            .and_then(Value::as_str)
            .unwrap_or("{}");
        let parsed: Value =
            serde_json::from_str(text).unwrap_or_else(|_| json!({ "rawText": text }));
        ControlCallResponse {
            is_error,
            value: parsed,
            rpc_error: None,
        }
    }

    pub fn post_control_raw(
        agent: &ureq::Agent,
        url: &str,
        method: &str,
        params: Value,
        req_id: u64,
    ) -> Result<Value, String> {
        let payload = json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params,
        });
        send_control_json(agent, url, &payload, method)
    }

    pub fn list_control_tools(
        agent: &ureq::Agent,
        url: &str,
        req_id: u64,
    ) -> Result<Vec<String>, String> {
        let body = post_control_raw(agent, url, "tools/list", json!({}), req_id)?;
        if let Some(err) = body.get("error") {
            let msg = err
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("RPC error");
            return Err(format!("tools/list RPC error: {msg}"));
        }
        let tools = body
            .get("result")
            .and_then(|r| r.get("tools"))
            .and_then(Value::as_array)
            .ok_or_else(|| "tools/list missing result.tools array".to_string())?;
        Ok(tools
            .iter()
            .filter_map(|t| t.get("name").and_then(Value::as_str).map(str::to_string))
            .collect())
    }

    pub fn post_control(
        agent: &ureq::Agent,
        url: &str,
        tool_name: &str,
        arguments: Value,
        req_id: u64,
    ) -> Result<ControlCallResponse, String> {
        let body = post_control_raw(
            agent,
            url,
            "tools/call",
            json!({
                "name": tool_name,
                "arguments": arguments,
            }),
            req_id,
        )?;
        Ok(parse_rpc_call_item(&body))
    }

    pub fn post_control_batch(
        agent: &ureq::Agent,
        url: &str,
        calls: &[(&str, Value)],
        start_id: u64,
    ) -> Result<Vec<ControlCallResponse>, String> {
        if calls.is_empty() {
            return Ok(Vec::new());
        }
        let batch_payload = Value::Array(
            calls
                .iter()
                .enumerate()
                .map(|(idx, (tool_name, arguments))| {
                    json!({
                        "jsonrpc": "2.0",
                        "id": start_id + idx as u64,
                        "method": "tools/call",
                        "params": {
                            "name": *tool_name,
                            "arguments": arguments,
                        },
                    })
                })
                .collect(),
        );
        let body = send_control_json(agent, url, &batch_payload, "tools/call[batch]")?;
        let arr = body
            .as_array()
            .ok_or_else(|| format!("batch response is not a JSON array: {body}"))?;
        if arr.len() != calls.len() {
            return Err(format!(
                "batch response length mismatch: expected {}, got {}",
                calls.len(),
                arr.len()
            ));
        }
        let mut by_id: std::collections::HashMap<u64, ControlCallResponse> =
            std::collections::HashMap::with_capacity(arr.len());
        for item in arr {
            let id = item
                .get("id")
                .and_then(Value::as_u64)
                .ok_or_else(|| format!("batch response item missing numeric id: {item}"))?;
            by_id.insert(id, parse_rpc_call_item(item));
        }
        let mut ordered = Vec::with_capacity(calls.len());
        for idx in 0..calls.len() {
            let expected_id = start_id + idx as u64;
            let resp = by_id.remove(&expected_id).ok_or_else(|| {
                format!("batch response missing item for request id={expected_id}")
            })?;
            ordered.push(resp);
        }
        Ok(ordered)
    }

    pub fn normalize_lexical(path: &Path) -> PathBuf {
        let mut out = PathBuf::new();
        for comp in path.components() {
            match comp {
                Component::CurDir => {}
                Component::ParentDir => {
                    out.pop();
                }
                c => out.push(c.as_os_str()),
            }
        }
        out
    }

    pub fn probe_v4_or_worktree_roots(cwd: &Path) -> (Vec<PathBuf>, Option<PathBuf>) {
        let mut roots = vec![cwd.to_path_buf()];
        let mut active_root: Option<PathBuf> = None;

        if let Ok(resolver) = std::env::var("AGENT_IDEA_WORKTREE_RESOLVER") {
            let resolver = resolver.trim();
            if !resolver.is_empty()
                && let Ok(out) = Command::new(resolver)
                    .args(["task-info", "--path", &cwd.to_string_lossy()])
                    .output()
                && out.status.success()
                && let Ok(val) = serde_json::from_slice::<Value>(&out.stdout)
                && let Some(repo_root) = val.get("repoRoot").and_then(Value::as_str)
            {
                let p = PathBuf::from(repo_root);
                if p.is_dir() {
                    roots.push(p);
                }
            }
        }

        if let Ok(out) = Command::new("git")
            .args(["-C", &cwd.to_string_lossy(), "rev-parse", "--show-toplevel"])
            .output()
            && out.status.success()
        {
            let top = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if !top.is_empty() {
                let p = PathBuf::from(top);
                active_root = Some(p.clone());
                roots.push(p);
            }
        }

        if let Ok(out) = Command::new("git")
            .args([
                "-C",
                &cwd.to_string_lossy(),
                "worktree",
                "list",
                "--porcelain",
            ])
            .output()
            && out.status.success()
        {
            let text = String::from_utf8_lossy(&out.stdout);
            for line in text.lines() {
                if let Some(wt) = line.strip_prefix("worktree ") {
                    roots.push(PathBuf::from(wt.trim()));
                    break;
                }
            }
        }

        (roots, active_root)
    }

    pub fn select_longest_ancestor_project(
        candidates: &[PathBuf],
        open_projects: &[String],
    ) -> Option<String> {
        let mut best: Option<(usize, String)> = None;
        for open in open_projects {
            let open_path = Path::new(open);
            for cand in candidates {
                if cand == open_path || cand.starts_with(open_path) {
                    let len = open.len();
                    if best.as_ref().is_none_or(|(b_len, _)| len > *b_len) {
                        best = Some((len, open.clone()));
                    }
                }
            }
        }
        best.map(|(_, p)| p)
    }

    pub fn discover_project_path(
        agent: &ureq::Agent,
        control_url: &str,
        explicit_project: Option<&Path>,
        cwd: &Path,
        probe_roots: &[PathBuf],
    ) -> Result<String, String> {
        if let Some(p) = explicit_project {
            return Ok(std::fs::canonicalize(p)
                .unwrap_or_else(|_| normalize_lexical(p))
                .to_string_lossy()
                .into_owned());
        }
        let ControlCallResponse {
            is_error,
            value,
            rpc_error,
        } = post_control(agent, control_url, "projects", json!({}), 1)?;
        if let Some((_, msg)) = rpc_error {
            return Err(format!("control projects RPC error: {msg}"));
        }
        if is_error {
            return Err(format!("control projects failed: {value}"));
        }
        let open_projects: Vec<String> = value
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
        select_longest_ancestor_project(probe_roots, &open_projects).ok_or_else(|| {
            format!(
                "could not match cwd '{}' to any open IDEA project ({:?}); pass --project explicitly",
                cwd.display(),
                open_projects
            )
        })
    }

    pub fn resolve_relative_file(
        raw_file: &str,
        cwd: &Path,
        project_path: &Path,
        active_workspace_root: Option<&Path>,
    ) -> Result<(String, PathBuf), String> {
        let input = Path::new(raw_file);
        let abs = if input.is_absolute() {
            normalize_lexical(input)
        } else {
            normalize_lexical(&cwd.join(input))
        };

        let rel = if let Ok(r) = abs.strip_prefix(project_path) {
            r.to_path_buf()
        } else if let Some(ws_root) = active_workspace_root
            && let Ok(r) = abs.strip_prefix(ws_root)
        {
            r.to_path_buf()
        } else if let Ok(r) = abs.strip_prefix(cwd) {
            r.to_path_buf()
        } else {
            return Err(format!(
                "file '{}' is outside project '{}'",
                abs.display(),
                project_path.display()
            ));
        };

        let rel_str = rel.to_string_lossy().replace('\\', "/");
        if rel_str.is_empty() || rel_str.starts_with("..") {
            return Err(format!("invalid relative file path: {rel_str}"));
        }
        Ok((rel_str, abs))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader};
    use std::net::TcpListener;
    use std::sync::Arc;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::thread;
    use tempfile::TempDir;

    #[test]
    fn sdk_resolver_enforces_pin_hash_set_and_symlink_safety() {
        let dir = TempDir::new().unwrap();
        let local = dir.path().join("local");
        let cache = dir.path().join("cache");
        fs::create_dir_all(&cache).unwrap();
        fs::write(cache.join("public.jar"), b"fixed public SDK").unwrap();
        let manifest_bytes = json!({"public.jar": sha256_bytes(b"fixed public SDK")}).to_string();
        fs::write(cache.join("sha256.json"), &manifest_bytes).unwrap();
        let pin = sha256_bytes(manifest_bytes.as_bytes());

        let (resolved, man) = resolve_sdk(&local, &cache, &pin).unwrap();
        assert_eq!(resolved, cache);
        assert_eq!(man.len(), 1);

        // Tampered manifest fails pin
        fs::write(cache.join("sha256.json"), format!("{manifest_bytes} ")).unwrap();
        assert_eq!(
            resolve_sdk(&local, &cache, &pin).unwrap_err(),
            "SDK_MANIFEST_PIN"
        );
        fs::write(cache.join("sha256.json"), &manifest_bytes).unwrap();

        // Extra unlisted jar fails set
        fs::write(cache.join("unlisted.jar"), b"extra").unwrap();
        assert_eq!(
            resolve_sdk(&local, &cache, &pin).unwrap_err(),
            "SDK_FILE_SET"
        );
        fs::remove_file(cache.join("unlisted.jar")).unwrap();

        // Tampered jar fails hash
        fs::write(cache.join("public.jar"), b"changed").unwrap();
        assert!(
            resolve_sdk(&local, &cache, &pin)
                .unwrap_err()
                .starts_with("SDK_FILE_HASH")
        );
        fs::write(cache.join("public.jar"), b"fixed public SDK").unwrap();

        // Symlinked jar in cache fails SDK_PATH
        #[cfg(unix)]
        {
            let outside = dir.path().join("other.jar");
            fs::write(&outside, b"fixed public SDK").unwrap();
            fs::remove_file(cache.join("public.jar")).unwrap();
            std::os::unix::fs::symlink(&outside, cache.join("public.jar")).unwrap();
            assert_eq!(resolve_sdk(&local, &cache, &pin).unwrap_err(), "SDK_PATH");
        }
    }

    #[test]
    fn sdk_resolver_local_precedence_and_no_fallback_on_invalid_local() {
        let dir = TempDir::new().unwrap();
        let local = dir.path().join("local");
        let cache = dir.path().join("cache");
        fs::create_dir_all(&cache).unwrap();
        fs::write(cache.join("public.jar"), b"fixed public SDK").unwrap();
        let manifest_bytes = json!({"public.jar": sha256_bytes(b"fixed public SDK")}).to_string();
        fs::write(cache.join("sha256.json"), &manifest_bytes).unwrap();
        let pin = sha256_bytes(manifest_bytes.as_bytes());

        // Invalid local SDK never falls back to valid cache
        fs::create_dir_all(&local).unwrap();
        fs::write(local.join("sha256.json"), "invalid").unwrap();
        assert!(resolve_sdk(&local, &cache, &pin).is_err());

        // Manifest path escape is rejected with SDK_PATH
        fs::write(
            local.join("sha256.json"),
            json!({"../outside.jar": "0".repeat(64)}).to_string(),
        )
        .unwrap();
        assert_eq!(resolve_sdk(&local, &cache, &pin).unwrap_err(), "SDK_PATH");

        // Valid legacy local SDK takes precedence over cache
        fs::write(local.join("local.jar"), b"legacy").unwrap();
        fs::write(
            local.join("sha256.json"),
            json!({"local.jar": sha256_bytes(b"legacy")}).to_string(),
        )
        .unwrap();
        let (resolved, man) = resolve_sdk(&local, &cache, &pin).unwrap();
        assert_eq!(resolved, local);
        assert!(man.contains_key("local.jar"));
    }

    #[test]
    fn build_receipts_records_pass_failure_error_and_rejects_duplicate() {
        let dir = TempDir::new().unwrap();
        let xml_path = dir.path().join("TEST-compile.xml");
        let pin = "a".repeat(64);
        let mut r = BuildReceipts::new(xml_path.clone(), pin.clone());
        #[cfg(windows)]
        let ok_cmd: Vec<String> = vec!["cmd".into(), "/C".into(), "exit 0".into()];
        #[cfg(not(windows))]
        let ok_cmd: Vec<String> = vec!["true".into()];
        #[cfg(windows)]
        let fail_cmd: Vec<String> = vec!["cmd".into(), "/C".into(), "exit 1".into()];
        #[cfg(not(windows))]
        let fail_cmd: Vec<String> = vec!["false".into()];

        r.run("compile_guard", &ok_cmd).unwrap();
        let content = fs::read_to_string(&xml_path).unwrap();
        assert!(content.contains("tests=\"1\""));
        assert!(content.contains("failures=\"0\""));
        assert!(content.contains("errors=\"0\""));
        assert!(content.contains("name=\"compile_guard\""));
        assert!(content.contains(&format!("value=\"{pin}\"")));
        assert_eq!(
            r.run("compile_guard", &ok_cmd).unwrap_err(),
            "DUPLICATE_BUILD_STEP"
        );
        assert!(r.run("failing_step", &fail_cmd).is_err());
        let content2 = fs::read_to_string(&xml_path).unwrap();
        assert!(content2.contains("failures=\"1\""));
        assert!(content2.contains("<failure "));

        assert!(
            r.run(
                "launch_error_step",
                &["/no/such/owned-test-compiler".into()],
            )
            .is_err()
        );
        let content3 = fs::read_to_string(&xml_path).unwrap();
        assert!(content3.contains("errors=\"1\""));
        assert!(content3.contains("<error "));
    }

    #[test]
    fn maintenance_reconnect_only_replays_readonly_calls() {
        let cases: &[(&str, Value, bool)] = &[
            ("agent_idea_projects", json!({}), true),
            ("agent_idea_config_cleanup", json!({"preview": true}), true),
            (
                "agent_idea_config_cleanup",
                json!({"preview": false}),
                false,
            ),
            (
                "execute_tool",
                json!({"command": "list_database_connections"}),
                true,
            ),
            (
                "execute_tool",
                json!({"command": "list_database_schemas --connectionId fixture"}),
                true,
            ),
            (
                "execute_tool",
                json!({"command": "test_database_connection --id fixture"}),
                true,
            ),
            (
                "execute_tool",
                json!({"command": "fetch_query_result --resultSetId qr_fixture --offset 0"}),
                true,
            ),
            (
                "execute_tool",
                json!({"command": "execute_sql_query --queryText \"SELECT 1\""}),
                false,
            ),
            (
                "execute_tool",
                json!({"command": "agent_idea_database_refresh --connectionId fixture"}),
                false,
            ),
            (
                "execute_tool",
                json!({"command": "fetch_query_result_extra --resultSetId qr_fixture"}),
                false,
            ),
        ];

        for &(name, ref args, should_retry) in cases {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let addr = listener.local_addr().unwrap();
            let calls = Arc::new(AtomicUsize::new(0));
            let calls_srv = Arc::clone(&calls);
            let target_name = name.to_string();

            let handle = thread::spawn(move || {
                for stream in listener.incoming().flatten() {
                    let mut reader = BufReader::new(&stream);
                    let mut len = 0usize;
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                            break;
                        }
                        if let Some((k, v)) = line.split_once(':')
                            && k.eq_ignore_ascii_case("Content-Length")
                        {
                            len = v.trim().parse().unwrap_or(0);
                        }
                    }
                    let mut body = vec![0u8; len];
                    reader.read_exact(&mut body).unwrap();
                    let req: Value = serde_json::from_slice(&body).unwrap();
                    let method = req["method"].as_str().unwrap_or("");
                    let req_name = req["params"]["name"].as_str().unwrap_or("");
                    let id = req.get("id").cloned();

                    if method == "notifications/initialized" {
                        let mut w = stream;
                        let _ = w.write_all(
                            b"HTTP/1.1 202 Accepted\r\nConnection: close\r\nContent-Length: 0\r\n\r\n",
                        );
                        continue;
                    }
                    if req_name == target_name {
                        let n = calls_srv.fetch_add(1, Ordering::SeqCst);
                        if n == 0 {
                            let mut w = stream;
                            let _ = w.write_all(
                                b"HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 33\r\n\r\nStreamable HTTP session not found",
                            );
                            if !should_retry {
                                break;
                            }
                            continue;
                        }
                    }
                    let resp_body = if req_name == target_name {
                        json!({"jsonrpc":"2.0","id":id,"result":{"content":[]}}).to_string()
                    } else {
                        json!({"jsonrpc":"2.0","id":id,"result":{"protocolVersion":"2025-03-26"}})
                            .to_string()
                    };
                    let mut w = stream;
                    let _ = w.write_all(
                        format!(
                            "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{resp_body}",
                            resp_body.len()
                        )
                        .as_bytes(),
                    );
                    if req_name == target_name {
                        break;
                    }
                }
            });

            let mut client = McpClient::connect(format!("http://{addr}/stream")).unwrap();
            let res = client.call(name, args.clone());
            if should_retry {
                assert!(res.is_ok(), "expected retry success for {name} {args}");
                assert_eq!(calls.load(Ordering::SeqCst), 2, "case {name}");
            } else {
                assert!(res.is_err(), "expected no retry failure for {name} {args}");
                assert_eq!(calls.load(Ordering::SeqCst), 1, "case {name}");
            }
            let _ = handle.join();
        }
    }

    #[test]
    fn mcp_client_only_retries_readonly_calls_on_404_or_drop() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let writes = Arc::new(AtomicUsize::new(0));
        let writes_srv = Arc::clone(&writes);
        let reads = Arc::new(AtomicUsize::new(0));
        let reads_srv = Arc::clone(&reads);

        let handle = thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let mut reader = BufReader::new(&stream);
                let mut len = 0usize;
                loop {
                    let mut line = String::new();
                    if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                        break;
                    }
                    if let Some((k, v)) = line.split_once(':')
                        && k.eq_ignore_ascii_case("Content-Length")
                    {
                        len = v.trim().parse().unwrap_or(0);
                    }
                }
                let mut body = vec![0u8; len];
                reader.read_exact(&mut body).unwrap();
                let req: Value = serde_json::from_slice(&body).unwrap();
                let method = req["method"].as_str().unwrap_or("");
                let name = req["params"]["name"].as_str().unwrap_or("");
                let id = req.get("id").cloned();

                if method == "notifications/initialized" {
                    let mut w = stream;
                    let _ = w.write_all(
                        b"HTTP/1.1 202 Accepted\r\nConnection: close\r\nContent-Length: 0\r\n\r\n",
                    );
                    continue;
                }
                if name == "apply_patch" {
                    writes_srv.fetch_add(1, Ordering::SeqCst);
                    // Drop connection without response -> must NOT be retried
                    drop(stream);
                    continue;
                }
                if name == "read_file" && reads_srv.fetch_add(1, Ordering::SeqCst) == 0 {
                    let mut w = stream;
                    let _ = w.write_all(
                        b"HTTP/1.1 404 Not Found\r\nConnection: close\r\nContent-Length: 0\r\n\r\n",
                    );
                    continue;
                }
                let resp_body = if name == "read_file" {
                    json!({"jsonrpc":"2.0","id":id,"result":{"content":[{"type":"text","text":"ok-after-retry"}]}}).to_string()
                } else {
                    json!({"jsonrpc":"2.0","id":id,"result":{"protocolVersion":"2025-03-26"}})
                        .to_string()
                };
                let mut w = stream;
                let resp = format!(
                    "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{resp_body}",
                    resp_body.len()
                );
                let _ = w.write_all(resp.as_bytes());
                if name == "read_file" {
                    break;
                }
            }
        });

        let mut client = McpClient::connect(format!("http://{addr}/stream")).unwrap();
        assert!(client.call("apply_patch", json!({"input": "x"})).is_err());
        assert_eq!(writes.load(Ordering::SeqCst), 1);
        let res = client.call("read_file", json!({"file_path": "f"})).unwrap();
        assert_eq!(mcp_result_text(&res), "ok-after-retry");
        assert_eq!(reads.load(Ordering::SeqCst), 2);
        let _ = handle.join();
    }

    #[test]
    fn control_client_decompresses_gzip_response() {
        use flate2::Compression;
        use flate2::write::GzEncoder;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();

        let handle = thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(&stream);
            let mut len = 0usize;
            let mut saw_gzip_accept = false;
            loop {
                let mut line = String::new();
                if reader.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                    break;
                }
                if let Some((k, v)) = line.split_once(':') {
                    if k.eq_ignore_ascii_case("Content-Length") {
                        len = v.trim().parse().unwrap_or(0);
                    } else if k.eq_ignore_ascii_case("Accept-Encoding")
                        && v.to_ascii_lowercase().contains("gzip")
                    {
                        saw_gzip_accept = true;
                    }
                }
            }
            let mut body = vec![0u8; len];
            reader.read_exact(&mut body).unwrap();
            let req: Value = serde_json::from_slice(&body).unwrap();
            let id = req.get("id").cloned().unwrap_or(json!(1));
            let rpc_json = json!({
                "jsonrpc": "2.0",
                "id": id,
                "result": {
                    "structuredContent": {
                        "ok": true,
                        "pluginVersion": "0.1.48",
                        "sawGzipAccept": saw_gzip_accept
                    },
                    "isError": false
                }
            })
            .to_string();

            let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
            encoder.write_all(rpc_json.as_bytes()).unwrap();
            let gz_bytes = encoder.finish().unwrap();

            let mut w = stream;
            let headers = format!(
                "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nVary: Accept-Encoding\r\nContent-Length: {}\r\n\r\n",
                gz_bytes.len()
            );
            w.write_all(headers.as_bytes()).unwrap();
            w.write_all(&gz_bytes).unwrap();
        });

        let agent = ureq::AgentBuilder::new().build();
        let res = control_client::post_control(
            &agent,
            &format!("http://{addr}/mcp"),
            "health",
            json!({}),
            7,
        )
        .unwrap();
        assert!(!res.is_error);
        assert!(res.rpc_error.is_none());
        assert_eq!(res.value["pluginVersion"], "0.1.48");
        assert_eq!(res.value["sawGzipAccept"], true);
        let _ = handle.join();
    }

    #[test]
    fn control_client_executes_jsonrpc_batch_with_gzip() {
        use flate2::Compression;
        use flate2::write::GzEncoder;
        use std::io::{BufRead, BufReader, Read, Write};
        use std::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = std::thread::spawn(move || {
            let (stream, _) = listener.accept().unwrap();
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut len = 0usize;
            let mut saw_compact = false;
            loop {
                let mut line = String::new();
                reader.read_line(&mut line).unwrap();
                if line == "\r\n" || line.is_empty() {
                    break;
                }
                if let Some((k, v)) = line.split_once(':') {
                    if k.eq_ignore_ascii_case("Content-Length") {
                        len = v.trim().parse().unwrap_or(0);
                    } else if k.eq_ignore_ascii_case("X-Agent-Idea-Compact") && v.trim() == "1" {
                        saw_compact = true;
                    }
                }
            }
            assert!(saw_compact);
            let mut body = vec![0u8; len];
            reader.read_exact(&mut body).unwrap();
            let req_arr: Vec<Value> = serde_json::from_slice(&body).unwrap();
            assert_eq!(req_arr.len(), 2);
            // Return out of order to verify response re-alignment by request id.
            let rpc_json = json!([
                {
                    "jsonrpc": "2.0",
                    "id": req_arr[1]["id"],
                    "result": {
                        "content": [],
                        "structuredContent": { "ok": true, "tool": req_arr[1]["params"]["name"] },
                        "isError": false
                    }
                },
                {
                    "jsonrpc": "2.0",
                    "id": req_arr[0]["id"],
                    "result": {
                        "content": [],
                        "structuredContent": { "ok": true, "tool": req_arr[0]["params"]["name"] },
                        "isError": false
                    }
                }
            ])
            .to_string();

            let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
            encoder.write_all(rpc_json.as_bytes()).unwrap();
            let gz_bytes = encoder.finish().unwrap();

            let mut w = stream;
            let headers = format!(
                "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/json\r\nContent-Encoding: gzip\r\nContent-Length: {}\r\n\r\n",
                gz_bytes.len()
            );
            w.write_all(headers.as_bytes()).unwrap();
            w.write_all(&gz_bytes).unwrap();
        });

        let agent = ureq::AgentBuilder::new().build();
        let url = format!("http://{addr}/mcp");
        assert!(
            control_client::post_control_batch(&agent, &url, &[], 1)
                .unwrap()
                .is_empty()
        );

        let res = control_client::post_control_batch(
            &agent,
            &url,
            &[("health", json!({})), ("projects", json!({}))],
            10,
        )
        .unwrap();
        assert_eq!(res.len(), 2);
        assert_eq!(res[0].value["tool"], "health");
        assert_eq!(res[1].value["tool"], "projects");
        let _ = handle.join();
    }
}
