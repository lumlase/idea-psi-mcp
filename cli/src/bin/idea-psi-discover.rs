//! Read-only project discovery; at most one native project-route correction (`discover.py`).

use std::env;
use std::process::ExitCode;

use idea_psi_mcp_cli::{McpClient, mcp_result_text};
use serde_json::{Value, json};

fn failed(code: &str) -> Value {
    json!({"ok": false, "error": {"code": code}, "projects": []})
}

fn try_success(result: &Value) -> Option<Value> {
    if result.get("isError").and_then(Value::as_bool) == Some(true) {
        return None;
    }
    let mut val: Value = serde_json::from_str(&mcp_result_text(result)).ok()?;
    let obj = val.as_object_mut()?;
    if obj.get("ok").and_then(Value::as_bool) != Some(true) {
        return None;
    }
    let projects = obj.get("projects").and_then(Value::as_array)?;
    if !projects.iter().all(Value::is_object) {
        return None;
    }
    let managed: Vec<&Value> = projects
        .iter()
        .filter(|p| p.get("managed").and_then(Value::as_bool) == Some(true))
        .collect();
    let without_lease = managed
        .iter()
        .filter(|p| p.get("activeLeaseCount").and_then(Value::as_u64) == Some(0))
        .count();
    let unknown = projects
        .iter()
        .filter(|p| {
            p.get("closeBlockedReason").and_then(Value::as_str)
                == Some("AGENT_SESSION_STATE_UNKNOWN")
        })
        .count();
    let next_action = if unknown > 0 {
        "REVIEW_PROJECT_OWNERSHIP_BEFORE_MANUAL_CLOSE"
    } else {
        "CHECK_LEASE_AND_NATIVE_CLOSE_GUARDS"
    };
    obj.insert(
        "capacitySummary".to_string(),
        json!({
            "managedOpen": managed.len(),
            "managedWithoutActiveLease": without_lease,
            "sessionStateUnknown": unknown,
            "automaticCloseSafe": false,
            "nextAction": next_action,
        }),
    );
    Some(val)
}

fn discover_projects(client: &mut McpClient, target: Option<&str>) -> Value {
    let Ok(first) = client.call("agent_idea_projects", json!({})) else {
        return failed("PROJECT_DISCOVERY_FAILED");
    };
    if let Some(val) = try_success(&first) {
        return val;
    }
    let text = mcp_result_text(&first);
    let marker = "Currently open projects: ";
    if first.get("isError").and_then(Value::as_bool) != Some(true) || !text.contains(marker) {
        return failed("PROJECT_DISCOVERY_FAILED");
    }
    let after = text
        .split_once(marker)
        .map(|x| x.1.trim_start())
        .unwrap_or("");
    let mut de = serde_json::Deserializer::from_str(after);
    let Ok(listing) = Value::deserialize(&mut de) else {
        return failed("PROJECT_DISCOVERY_FAILED");
    };
    let Some(projects) = listing.get("projects").and_then(Value::as_array) else {
        return failed("PROJECT_DISCOVERY_FAILED");
    };
    if projects.is_empty() {
        return failed("PROJECT_BOOTSTRAP_REQUIRED");
    }
    let mut paths = Vec::with_capacity(projects.len());
    for p in projects {
        let Some(s) = p.get("path").and_then(Value::as_str) else {
            return failed("PROJECT_DISCOVERY_FAILED");
        };
        if !s.starts_with('/') {
            return failed("PROJECT_DISCOVERY_FAILED");
        }
        paths.push(s.to_string());
    }
    let control = match target {
        Some(t) if paths.iter().any(|p| p == t) => t,
        _ => &paths[0],
    };
    let Ok(second) = client.call("agent_idea_projects", json!({"projectPath": control})) else {
        return failed("PROJECT_DISCOVERY_FAILED");
    };
    try_success(&second).unwrap_or_else(|| failed("PROJECT_DISCOVERY_FAILED"))
}

use serde::Deserialize;

fn main() -> ExitCode {
    let mut url = "http://127.0.0.1:64342/stream".to_string();
    let mut target: Option<String> = None;
    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--url" => url = args.next().unwrap_or_default(),
            "--target" => target = Some(args.next().unwrap_or_default()),
            "-h" | "--help" => {
                println!("usage: idea-psi-discover [--url URL] [--target PATH]");
                return ExitCode::SUCCESS;
            }
            other => {
                eprintln!("unknown argument: {other}");
                return ExitCode::from(2);
            }
        }
    }
    let mut client = match McpClient::connect(url) {
        Ok(c) => c,
        Err(err) => {
            eprintln!("idea-psi-discover: {err}");
            return ExitCode::from(2);
        }
    };
    let result = discover_projects(&mut client, target.as_deref());
    println!("{}", serde_json::to_string_pretty(&result).unwrap());
    if result.get("ok").and_then(Value::as_bool) == Some(true) {
        ExitCode::SUCCESS
    } else {
        ExitCode::from(2)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;
    use std::thread;

    #[test]
    fn discover_projects_selects_target_and_builds_capacity_summary() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let h = thread::spawn(move || {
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
                let id = req.get("id").cloned();
                if method == "notifications/initialized" {
                    let mut w = stream;
                    let _ = w.write_all(
                        b"HTTP/1.1 202 Accepted\r\nConnection: close\r\nContent-Length: 0\r\n\r\n",
                    );
                    continue;
                }
                let resp_body = if method == "initialize" {
                    json!({"jsonrpc":"2.0","id":id,"result":{"protocolVersion":"2025-03-26"}})
                        .to_string()
                } else if req["params"]["arguments"].get("projectPath").is_none() {
                    json!({"jsonrpc":"2.0","id":id,"result":{"isError":true,"content":[{"type":"text","text":format!("Unable to determine target. Currently open projects: {}", json!({"projects":[{"path":"/a"},{"path":"/b"}]}))}]}}).to_string()
                } else {
                    json!({"jsonrpc":"2.0","id":id,"result":{"content":[{"type":"text","text":json!({
                        "ok":true,
                        "projects":[
                            {"projectPath":"/a","managed":true,"activeLeaseCount":0,"closeBlockedReason":"AGENT_SESSION_STATE_UNKNOWN"},
                            {"projectPath":"/b","managed":true,"activeLeaseCount":1,"closeBlockedReason":null}
                        ]
                    }).to_string()}]}}).to_string()
                };
                let mut w = stream;
                let _ = w.write_all(
                    format!(
                        "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{resp_body}",
                        resp_body.len()
                    )
                    .as_bytes(),
                );
                if req["params"]["arguments"].get("projectPath").is_some() {
                    break;
                }
            }
        });

        let mut client = McpClient::connect(format!("http://{addr}/stream")).unwrap();
        let res = discover_projects(&mut client, Some("/b"));
        let _ = h.join();
        assert_eq!(res["ok"], true);
        assert_eq!(res["capacitySummary"]["managedOpen"], 2);
        assert_eq!(res["capacitySummary"]["managedWithoutActiveLease"], 1);
        assert_eq!(res["capacitySummary"]["sessionStateUnknown"], 1);
        assert_eq!(res["capacitySummary"]["automaticCloseSafe"], false);
        assert!(
            res["capacitySummary"]["nextAction"]
                .as_str()
                .unwrap()
                .contains("REVIEW_PROJECT_OWNERSHIP")
        );
    }

    fn run_discover_scripted(
        scripted_responses: Vec<Value>,
        target: Option<&str>,
    ) -> (Value, usize) {
        use std::sync::{
            Arc,
            atomic::{AtomicUsize, Ordering},
        };

        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let call_count = Arc::new(AtomicUsize::new(0));
        let count_srv = Arc::clone(&call_count);
        let total_expected = scripted_responses.len();

        let h = thread::spawn(move || {
            let mut idx = 0usize;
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
                let id = req.get("id").cloned();

                if method == "notifications/initialized" {
                    let mut w = stream;
                    let _ = w.write_all(
                        b"HTTP/1.1 202 Accepted\r\nConnection: close\r\nContent-Length: 0\r\n\r\n",
                    );
                    continue;
                }
                let mut done = false;
                let resp_body = if method == "initialize" {
                    json!({"jsonrpc":"2.0","id":id,"result":{"protocolVersion":"2025-03-26"}})
                        .to_string()
                } else {
                    count_srv.fetch_add(1, Ordering::SeqCst);
                    let result = scripted_responses[idx].clone();
                    idx += 1;
                    if idx >= total_expected {
                        done = true;
                    }
                    json!({"jsonrpc":"2.0","id":id,"result":result}).to_string()
                };
                let mut w = stream;
                let _ = w.write_all(
                    format!(
                        "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: {}\r\n\r\n{resp_body}",
                        resp_body.len()
                    )
                    .as_bytes(),
                );
                if done {
                    break;
                }
            }
        });

        let mut client = McpClient::connect(format!("http://{addr}/stream")).unwrap();
        let res = discover_projects(&mut client, target);
        let _ = h.join();
        (res, call_count.load(Ordering::SeqCst))
    }

    #[test]
    fn empty_projects_does_not_open_anything() {
        let (res, calls) = run_discover_scripted(
            vec![
                json!({"isError": true, "content": [{"type": "text", "text": "Currently open projects: {\"projects\":[]}"}]}),
            ],
            None,
        );
        assert_eq!(res["error"]["code"], "PROJECT_BOOTSTRAP_REQUIRED");
        assert_eq!(calls, 1);
    }

    #[test]
    fn second_failure_stops() {
        let (res, calls) = run_discover_scripted(
            vec![
                json!({"isError": true, "content": [{"type": "text", "text": "Currently open projects: {\"projects\":[{\"path\":\"/a\"}]}"}]}),
                json!({"isError": true, "content": [{"type": "text", "text": "Currently open projects: {\"projects\":[{\"path\":\"/b\"}]}"}]}),
            ],
            None,
        );
        assert_eq!(res["error"]["code"], "PROJECT_DISCOVERY_FAILED");
        assert_eq!(calls, 2);
    }

    #[test]
    fn unrelated_or_malformed_error_is_not_guessed() {
        for text in [
            "Permission denied",
            "Currently open projects: broken",
            "Currently open projects: {\"projects\":[{\"path\":\"relative\"}]}",
        ] {
            let (res, calls) = run_discover_scripted(
                vec![json!({"isError": true, "content": [{"type": "text", "text": text}]})],
                None,
            );
            assert_eq!(
                res["error"]["code"], "PROJECT_DISCOVERY_FAILED",
                "text={text}"
            );
            assert_eq!(calls, 1, "text={text}");
        }
    }

    #[test]
    fn no_error_needs_no_retry() {
        let (res, calls) = run_discover_scripted(
            vec![
                json!({"isError": false, "content": [{"type": "text", "text": json!({"ok":true,"projects":[{"projectPath":"/a"}]}).to_string()}]}),
            ],
            None,
        );
        assert_eq!(res["projects"][0]["projectPath"], "/a");
        assert_eq!(calls, 1);
    }
}
