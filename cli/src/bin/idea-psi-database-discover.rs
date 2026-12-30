//! Discover a database across current open projects without exposing auth URLs (`database_discovery.py`).

use std::collections::{BTreeMap, BTreeSet};
use std::env;
use std::process::ExitCode;

use idea_psi_mcp_cli::{McpClient, decode_mcp_tool_json, mcp_result_text};
use regex::Regex;
use serde_json::{Value, json};
use url::Url;

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%'
            && i + 2 < bytes.len()
            && let Ok(val) =
                u8::from_str_radix(std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or(""), 16)
        {
            out.push(val);
            i += 3;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn discover(client: &mut McpClient, database: &str, schema: &str) -> Value {
    let Ok(first) = client.call("agent_idea_projects", json!({})) else {
        return json!({"state":"DATABASE_DISCOVERY_INCOMPLETE","connections":[],"scannedProjects":0});
    };

    let projects = match decode_mcp_tool_json(&first)
        .ok()
        .and_then(|v| v.get("projects").and_then(Value::as_array).cloned())
    {
        Some(list) => list,
        None => {
            let text = mcp_result_text(&first);
            let re = Regex::new(r"Currently open projects:\s*(\{[^\n]+\})").unwrap();
            let Some(caps) = re.captures(&text) else {
                return json!({"state":"DATABASE_DISCOVERY_INCOMPLETE","connections":[],"scannedProjects":0});
            };
            let routes = serde_json::from_str::<Value>(&caps[1])
                .ok()
                .and_then(|v| v.get("projects").and_then(Value::as_array).cloned())
                .unwrap_or_default();
            if routes.is_empty() {
                return json!({"state":"DATABASE_CONNECTION_UNAVAILABLE","connections":[],"scannedProjects":0});
            }
            let Some(route_path) = routes[0].get("path").and_then(Value::as_str) else {
                return json!({"state":"DATABASE_DISCOVERY_INCOMPLETE","connections":[],"scannedProjects":0});
            };
            let Ok(second) = client.call("agent_idea_projects", json!({"projectPath": route_path}))
            else {
                return json!({"state":"DATABASE_DISCOVERY_INCOMPLETE","connections":[],"scannedProjects":0});
            };
            let Some(list) = decode_mcp_tool_json(&second)
                .ok()
                .and_then(|v| v.get("projects").and_then(Value::as_array).cloned())
            else {
                return json!({"state":"DATABASE_DISCOVERY_INCOMPLETE","connections":[],"scannedProjects":0});
            };
            list
        }
    };

    let mut found = Vec::new();
    let mut failed = Vec::new();
    let mut scanned = 0usize;

    for project in projects {
        let Some(path) = project.get("projectPath").and_then(Value::as_str) else {
            continue;
        };
        let decoded = client
            .call(
                "execute_tool",
                json!({"projectPath": path, "command": "list_database_connections"}),
            )
            .and_then(|v| decode_mcp_tool_json(&v));
        let Ok(payload) = decoded else {
            failed.push(Value::String(path.to_string()));
            continue;
        };
        let Some(sources) = payload.get("connections").and_then(Value::as_array) else {
            failed.push(Value::String(path.to_string()));
            continue;
        };
        scanned += 1;
        for source in sources {
            let jdbc_url = source.get("jdbcUrl").and_then(Value::as_str).unwrap_or("");
            if !jdbc_url.starts_with("jdbc:postgresql://") {
                continue;
            }
            let Ok(parsed) = Url::parse(&jdbc_url[5..]) else {
                continue;
            };
            let db = percent_decode(parsed.path().trim_start_matches('/'));
            let mut schemas = BTreeSet::new();
            for (k, v) in parsed.query_pairs() {
                if k == "currentSchema" {
                    for s in v.split(',') {
                        schemas.insert(s.to_string());
                    }
                }
            }
            if db == database
                && schemas.contains(schema)
                && let Some(conn_id) = source.get("id")
            {
                let mut entry = BTreeMap::new();
                entry.insert("connectionId", conn_id.clone());
                entry.insert("database", json!(database));
                entry.insert("projectPath", json!(path));
                entry.insert("schema", json!(schema));
                found.push(serde_json::to_value(entry).unwrap());
            }
        }
    }

    let state = if !found.is_empty() {
        "DATABASE_CONNECTION_DISCOVERED"
    } else if !failed.is_empty() {
        "DATABASE_DISCOVERY_INCOMPLETE"
    } else {
        "DATABASE_CONNECTION_UNAVAILABLE"
    };
    json!({
        "state": state,
        "connections": found,
        "scannedProjects": scanned,
        "failedProjects": failed,
        "connectionTested": false,
    })
}

fn main() -> ExitCode {
    let mut url = "http://127.0.0.1:64342/stream".to_string();
    let mut database: Option<String> = None;
    let mut schema: Option<String> = None;
    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--url" => url = args.next().unwrap_or_default(),
            "--database" => database = Some(args.next().unwrap_or_default()),
            "--schema" => schema = Some(args.next().unwrap_or_default()),
            "-h" | "--help" => {
                println!(
                    "usage: idea-psi-database-discover [--url URL] --database DB --schema SCHEMA"
                );
                return ExitCode::SUCCESS;
            }
            other => {
                eprintln!("unknown argument: {other}");
                return ExitCode::from(2);
            }
        }
    }
    let (Some(db), Some(sc)) = (database, schema) else {
        eprintln!("--database and --schema are required");
        return ExitCode::from(2);
    };
    let mut client = match McpClient::connect(url) {
        Ok(c) => c,
        Err(err) => {
            eprintln!("idea-psi-database-discover: {err}");
            return ExitCode::from(1);
        }
    };
    println!(
        "{}",
        serde_json::to_string(&discover(&mut client, &db, &sc)).unwrap()
    );
    ExitCode::SUCCESS
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;
    use std::sync::{Arc, Mutex};
    use std::thread;

    fn run_mock_discover(
        sources: Vec<(&'static str, Option<Vec<Value>>)>,
        db: &str,
        schema: &str,
    ) -> (Value, Vec<String>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let visited = Arc::new(Mutex::new(Vec::new()));
        let visited_srv = Arc::clone(&visited);
        let entries: Vec<(String, Option<Vec<Value>>)> = sources
            .into_iter()
            .map(|(k, v)| (k.to_string(), v))
            .collect();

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
                let tool = req["params"]["name"].as_str().unwrap_or("");
                let args = &req["params"]["arguments"];
                let mut done = false;
                let resp_body = if method == "initialize" {
                    json!({"jsonrpc":"2.0","id":id,"result":{"protocolVersion":"2025-03-26"}})
                        .to_string()
                } else if tool == "agent_idea_projects" {
                    if args.get("projectPath").is_none() {
                        let first = entries.first().map(|(p, _)| p.as_str()).unwrap_or("/one");
                        json!({"jsonrpc":"2.0","id":id,"result":{"isError":true,"content":[{"type":"text","text":format!("Currently open projects: {}", json!({"projects":[{"path": first}]}))}]}}).to_string()
                    } else {
                        let projects: Vec<Value> = entries
                            .iter()
                            .map(|(p, _)| json!({"projectPath": p}))
                            .collect();
                        json!({"jsonrpc":"2.0","id":id,"result":{"content":[{"type":"text","text":json!({"projects": projects}).to_string()}]}}).to_string()
                    }
                } else {
                    let path = args["projectPath"].as_str().unwrap_or("");
                    visited_srv.lock().unwrap().push(path.to_string());
                    if entries.last().is_some_and(|(last_p, _)| last_p == path) {
                        done = true;
                    }
                    let found_src = entries
                        .iter()
                        .find(|(p, _)| p == path)
                        .and_then(|(_, v)| v.as_ref());
                    match found_src {
                        Some(conns) => json!({"jsonrpc":"2.0","id":id,"result":{"content":[{"type":"text","text":json!({"connections": conns}).to_string()}]}}).to_string(),
                        None => json!({"jsonrpc":"2.0","id":id,"result":{"isError":true,"content":[{"type":"text","text":"connection lost"}]}}).to_string(),
                    }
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
        let res = discover(&mut client, db, schema);
        let _ = h.join();
        let vis = visited.lock().unwrap().clone();
        (res, vis)
    }

    #[test]
    fn finds_third_project_after_two_empty_and_never_exposes_auth() {
        let (res, visited) = run_mock_discover(
            vec![
                ("/one", Some(vec![])),
                ("/two", Some(vec![])),
                (
                    "/database",
                    Some(vec![
                        json!({"id":"dev","jdbcUrl":"jdbc:postgresql://host/app_db?currentSchema=app_schema&password=secret"}),
                        json!({"id":"iam","jdbcUrl":"jdbc:postgresql://host/auth_db?currentSchema=iam_dev"}),
                    ]),
                ),
            ],
            "app_db",
            "app_schema",
        );
        assert_eq!(
            res["connections"],
            json!([{"projectPath":"/database","connectionId":"dev","database":"app_db","schema":"app_schema"}])
        );
        assert_eq!(visited, vec!["/one", "/two", "/database"]);
        assert!(!serde_json::to_string(&res).unwrap().contains("secret"));
        assert_eq!(res["connectionTested"], false);
    }

    #[test]
    fn only_complete_empty_scan_reports_unavailable() {
        let (res, _) = run_mock_discover(
            vec![("/one", Some(vec![])), ("/two", Some(vec![]))],
            "app_db",
            "app_schema",
        );
        assert_eq!(res["state"], "DATABASE_CONNECTION_UNAVAILABLE");
    }

    #[test]
    fn partial_scan_does_not_misreport_missing_connection() {
        let (res, _) = run_mock_discover(
            vec![("/one", Some(vec![])), ("/two", None)],
            "app_db",
            "app_schema",
        );
        assert_eq!(res["state"], "DATABASE_DISCOVERY_INCOMPLETE");
    }

    #[test]
    fn same_database_in_wrong_schema_is_not_a_match() {
        let (res, _) = run_mock_discover(
            vec![(
                "/one",
                Some(vec![
                    json!({"id":"wrong","jdbcUrl":"jdbc:postgresql://host/app_db?currentSchema=other_schema"}),
                ]),
            )],
            "app_db",
            "app_schema",
        );
        assert_eq!(res["connections"], json!([]));
    }
}
