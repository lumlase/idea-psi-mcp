//! Minimal structured Streamable HTTP validation client (`probe.py`).

use std::env;
use std::fs;
use std::path::PathBuf;
use std::process::ExitCode;

use idea_psi_mcp_cli::McpClient;
use serde_json::{Value, json};

fn main() -> ExitCode {
    let mut url = "http://127.0.0.1:64352/stream".to_string();
    let mut output: Option<PathBuf> = None;
    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--url" => url = args.next().unwrap_or_default(),
            "--output" => output = Some(PathBuf::from(args.next().unwrap_or_default())),
            "-h" | "--help" => {
                println!("usage: idea-psi-probe [--url URL] --output PATH");
                return ExitCode::SUCCESS;
            }
            other => {
                eprintln!("unknown argument: {other}");
                return ExitCode::from(2);
            }
        }
    }
    let Some(out_path) = output else {
        eprintln!("--output is required");
        return ExitCode::from(2);
    };

    let mut client = match McpClient::connect(url) {
        Ok(c) => c,
        Err(err) => {
            eprintln!("idea-psi-probe: {err}");
            return ExitCode::from(1);
        }
    };
    let result = match client.request("tools/list", json!({}), false, false) {
        Ok(Some(v)) => v,
        Ok(None) => Value::Null,
        Err(err) => {
            eprintln!("idea-psi-probe: {err}");
            return ExitCode::from(1);
        }
    };
    if let Err(err) = fs::write(&out_path, serde_json::to_string_pretty(&result).unwrap()) {
        eprintln!("failed to write {}: {err}", out_path.display());
        return ExitCode::from(1);
    }
    let tools = result
        .get("tools")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    println!("tools {}", tools.len());
    for t in tools {
        if let Some(name) = t.get("name").and_then(Value::as_str) {
            println!("{name}");
        }
    }
    ExitCode::SUCCESS
}
