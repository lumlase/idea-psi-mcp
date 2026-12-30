//! Fast CLI client for IDEA control-plane read-only PSI queries (`file_outline_readonly`,
//! `file_outline_many`, `symbol_context_readonly`, `symbol_search_readonly`,
//! `call_hierarchy_readonly`, `type_hierarchy_readonly`, `health`).

use std::env;
use std::fs;
use std::path::PathBuf;
use std::process::ExitCode;
use std::time::Duration;

use idea_psi_mcp_cli::control_client::{
    ControlCallResponse, discover_project_path, post_control, post_control_batch,
    probe_v4_or_worktree_roots, resolve_control_url, resolve_relative_file,
};
use serde_json::{Value, json};

#[cfg(test)]
use idea_psi_mcp_cli::control_client::select_longest_ancestor_project;
#[cfg(test)]
use std::path::Path;

const MAX_OUTLINE_BYTES: usize = 256 * 1024;
const MAX_OUTLINE_FILES: usize = 8;
const MAX_OUTLINE_BATCH_BYTES: usize = 512 * 1024;
const TIMEOUT_MS: u64 = 12_000;

#[derive(Debug, PartialEq, Eq, Clone)]
struct BodyTargetSpec {
    file: String,
    line: Option<u64>,
    col: Option<u64>,
    symbol: Option<String>,
}

#[derive(Debug, PartialEq, Eq)]
enum SubCommand {
    Outline {
        files: Vec<String>,
        shadow: bool,
        include_fields: bool,
        max_depth: u64,
        max_items: u64,
    },
    Symbol {
        file: String,
        line: Option<u64>,
        col: Option<u64>,
        symbol: Option<String>,
        path_prefix: Option<String>,
        exclude_tests: bool,
        impact: bool,
        max_results: u64,
        timeout_ms: u64,
    },
    Search {
        query: String,
        kind: String,
        path_prefix: Option<String>,
        include_libraries: bool,
        limit: u64,
        timeout_ms: Option<u64>,
    },
    Calls {
        file: String,
        line: Option<u64>,
        col: Option<u64>,
        symbol: Option<String>,
        path_prefix: Option<String>,
        exclude_tests: bool,
        depth: u64,
        max_nodes: u64,
        timeout_ms: u64,
        direction: String,
    },
    Types {
        file: String,
        line: Option<u64>,
        col: Option<u64>,
        symbol: Option<String>,
        path_prefix: Option<String>,
        exclude_tests: bool,
        direction: String,
        depth: u64,
        max_nodes: u64,
        timeout_ms: u64,
    },
    Body {
        targets: Vec<BodyTargetSpec>,
        shadow: bool,
        include_doc: bool,
        max_lines: u64,
    },
    Health,
}

#[derive(Debug, PartialEq, Eq)]
struct CliArgs {
    control_url: String,
    project: Option<PathBuf>,
    pretty: bool,
    help: bool,
    sub: Option<SubCommand>,
}

fn parse_u64_in_range(raw: &str, flag: &str, min: u64, max: u64) -> Result<u64, String> {
    let val: u64 = raw.parse().map_err(|_| format!("invalid {flag}: {raw}"))?;
    if !(min..=max).contains(&val) {
        return Err(format!("{flag} must be between {min} and {max}"));
    }
    Ok(val)
}

fn validate_symbol_locator(
    cmd: &str,
    line: Option<u64>,
    col: Option<u64>,
    symbol: &Option<String>,
) -> Result<(), String> {
    let has_pos = line.is_some() || col.is_some();
    if has_pos {
        if line.is_none() || col.is_none() {
            return Err(format!(
                "{cmd} requires both --line and --col when using position"
            ));
        }
        if symbol.is_some() {
            return Err(format!(
                "{cmd} accepts either (--line & --col) or --symbol, not both"
            ));
        }
    } else if symbol.is_none() {
        return Err(format!(
            "{cmd} requires either (--line & --col) or --symbol <NAME>"
        ));
    }
    Ok(())
}

fn insert_locator(
    obj: &mut serde_json::Map<String, Value>,
    line: Option<u64>,
    col: Option<u64>,
    symbol: &Option<String>,
) {
    if let (Some(l), Some(c)) = (line, col) {
        obj.insert("line".to_string(), json!(l));
        obj.insert("column".to_string(), json!(c));
    }
    if let Some(sym) = symbol {
        obj.insert("symbolName".to_string(), json!(sym));
    }
}

fn parse_body_target_spec(raw: &str) -> Result<BodyTargetSpec, String> {
    let parts: Vec<&str> = raw.rsplitn(3, ':').collect();
    if parts.len() == 3
        && !parts[0].is_empty()
        && !parts[1].is_empty()
        && parts[0].bytes().all(|b| b.is_ascii_digit())
        && parts[1].bytes().all(|b| b.is_ascii_digit())
    {
        let col = parse_u64_in_range(parts[0], "--target col", 1, 100_000)?;
        let line = parse_u64_in_range(parts[1], "--target line", 1, 10_000_000)?;
        let file = parts[2].trim();
        if file.is_empty() {
            return Err(format!("invalid --target (missing file): {raw}"));
        }
        return Ok(BodyTargetSpec {
            file: file.to_string(),
            line: Some(line),
            col: Some(col),
            symbol: None,
        });
    }
    let Some((file_raw, sym_raw)) = raw.rsplit_once(':') else {
        return Err(format!(
            "--target must be <file>:<symbolName> or <file>:<line>:<col>, got: {raw}"
        ));
    };
    let file = file_raw.trim();
    let sym = sym_raw.trim();
    if file.is_empty() || sym.is_empty() {
        return Err(format!(
            "--target must be <file>:<symbolName> or <file>:<line>:<col>, got: {raw}"
        ));
    }
    Ok(BodyTargetSpec {
        file: file.to_string(),
        line: None,
        col: None,
        symbol: Some(sym.to_string()),
    })
}

fn parse_args<I>(iter: I) -> Result<CliArgs, String>
where
    I: IntoIterator<Item = String>,
{
    let mut control_url = resolve_control_url();
    let mut project: Option<PathBuf> = None;
    let mut pretty = false;

    let mut it = iter.into_iter().peekable();
    let mut sub_name: Option<String> = None;
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "-h" | "--help" => {
                return Ok(CliArgs {
                    control_url,
                    project,
                    pretty,
                    help: true,
                    sub: None,
                });
            }
            "--control-url" => {
                control_url = it.next().ok_or("--control-url requires a value")?;
            }
            "--project" => {
                project = Some(PathBuf::from(
                    it.next().ok_or("--project requires a value")?,
                ));
            }
            "--pretty" => pretty = true,
            other if !other.starts_with('-') => {
                sub_name = Some(other.to_string());
                break;
            }
            other => return Err(format!("unknown global flag: {other}")),
        }
    }

    let Some(cmd) = sub_name else {
        return Err(
            "missing subcommand: expected one of 'outline', 'symbol', 'search', 'calls', 'types', 'body', 'health'"
                .to_string(),
        );
    };

    let sub = match cmd.as_str() {
        "outline" => {
            let mut files: Vec<String> = Vec::new();
            let mut shadow = false;
            let mut include_fields = false;
            let mut max_depth = 2u64;
            let mut max_items = 120u64;
            while let Some(arg) = it.next() {
                match arg.as_str() {
                    "--shadow" => shadow = true,
                    "--include-fields" => include_fields = true,
                    "--max-depth" => {
                        let v = it.next().ok_or("--max-depth requires a value")?;
                        max_depth = parse_u64_in_range(&v, "--max-depth", 1, 4)?;
                    }
                    "--max-items" => {
                        let v = it.next().ok_or("--max-items requires a value")?;
                        max_items = parse_u64_in_range(&v, "--max-items", 1, 200)?;
                    }
                    "--pretty" => pretty = true,
                    "--control-url" => {
                        control_url = it.next().ok_or("--control-url requires a value")?;
                    }
                    "--project" => {
                        project = Some(PathBuf::from(
                            it.next().ok_or("--project requires a value")?,
                        ));
                    }
                    "-h" | "--help" => {
                        return Ok(CliArgs {
                            control_url,
                            project,
                            pretty,
                            help: true,
                            sub: None,
                        });
                    }
                    other if other.starts_with('-') => {
                        return Err(format!("unknown option for outline: {other}"));
                    }
                    other => {
                        if files.len() >= MAX_OUTLINE_FILES {
                            return Err(format!(
                                "outline accepts at most {MAX_OUTLINE_FILES} files per call"
                            ));
                        }
                        files.push(other.to_string());
                    }
                }
            }
            if files.is_empty() {
                return Err("outline requires at least one <file>".to_string());
            }
            SubCommand::Outline {
                files,
                shadow,
                include_fields,
                max_depth,
                max_items,
            }
        }
        "symbol" => {
            let mut file: Option<String> = None;
            let mut line: Option<u64> = None;
            let mut col: Option<u64> = None;
            let mut symbol: Option<String> = None;
            let mut path_prefix: Option<String> = None;
            let mut exclude_tests = false;
            let mut impact = false;
            let mut max_results = 50u64;
            let mut timeout_ms = 5000u64;
            while let Some(arg) = it.next() {
                match arg.as_str() {
                    "--line" => {
                        let v = it.next().ok_or("--line requires a value")?;
                        line = Some(parse_u64_in_range(&v, "--line", 1, 10_000_000)?);
                    }
                    "--col" | "--column" => {
                        let v = it.next().ok_or("--col requires a value")?;
                        col = Some(parse_u64_in_range(&v, "--col", 1, 100_000)?);
                    }
                    "--symbol" => {
                        let v = it.next().ok_or("--symbol requires a value")?;
                        if v.trim().is_empty() {
                            return Err("--symbol must not be blank".to_string());
                        }
                        symbol = Some(v);
                    }
                    "--path-prefix" => {
                        let v = it.next().ok_or("--path-prefix requires a value")?;
                        if !v.trim().is_empty() {
                            path_prefix = Some(v);
                        }
                    }
                    "--exclude-tests" => exclude_tests = true,
                    "--impact" => impact = true,
                    "--max-results" => {
                        let v = it.next().ok_or("--max-results requires a value")?;
                        max_results = parse_u64_in_range(&v, "--max-results", 1, 100)?;
                    }
                    "--timeout-ms" => {
                        let v = it.next().ok_or("--timeout-ms requires a value")?;
                        timeout_ms = parse_u64_in_range(&v, "--timeout-ms", 100, 10_000)?;
                    }
                    "--pretty" => pretty = true,
                    "--control-url" => {
                        control_url = it.next().ok_or("--control-url requires a value")?;
                    }
                    "--project" => {
                        project = Some(PathBuf::from(
                            it.next().ok_or("--project requires a value")?,
                        ));
                    }
                    "-h" | "--help" => {
                        return Ok(CliArgs {
                            control_url,
                            project,
                            pretty,
                            help: true,
                            sub: None,
                        });
                    }
                    other if other.starts_with('-') => {
                        return Err(format!("unknown option for symbol: {other}"));
                    }
                    other if file.is_none() => file = Some(other.to_string()),
                    other => return Err(format!("unexpected extra argument for symbol: {other}")),
                }
            }
            let file = file.ok_or("symbol requires <file>")?;
            validate_symbol_locator("symbol", line, col, &symbol)?;
            SubCommand::Symbol {
                file,
                line,
                col,
                symbol,
                path_prefix,
                exclude_tests,
                impact,
                max_results,
                timeout_ms,
            }
        }
        "search" => {
            let mut query: Option<String> = None;
            let mut kind = "all".to_string();
            let mut path_prefix: Option<String> = None;
            let mut include_libraries = false;
            let mut limit = 20u64;
            let mut timeout_ms: Option<u64> = None;
            while let Some(arg) = it.next() {
                match arg.as_str() {
                    "--kind" => {
                        let v = it.next().ok_or("--kind requires a value")?;
                        if !matches!(v.as_str(), "all" | "class" | "method" | "field") {
                            return Err(format!("--kind must be all|class|method|field, got: {v}"));
                        }
                        kind = v;
                    }
                    "--path-prefix" => {
                        path_prefix = Some(it.next().ok_or("--path-prefix requires a value")?);
                    }
                    "--include-libraries" => include_libraries = true,
                    "--limit" => {
                        let v = it.next().ok_or("--limit requires a value")?;
                        limit = parse_u64_in_range(&v, "--limit", 1, 50)?;
                    }
                    "--timeout-ms" => {
                        let v = it.next().ok_or("--timeout-ms requires a value")?;
                        timeout_ms = Some(parse_u64_in_range(&v, "--timeout-ms", 100, 10_000)?);
                    }
                    "--pretty" => pretty = true,
                    "--control-url" => {
                        control_url = it.next().ok_or("--control-url requires a value")?;
                    }
                    "--project" => {
                        project = Some(PathBuf::from(
                            it.next().ok_or("--project requires a value")?,
                        ));
                    }
                    "-h" | "--help" => {
                        return Ok(CliArgs {
                            control_url,
                            project,
                            pretty,
                            help: true,
                            sub: None,
                        });
                    }
                    other if other.starts_with('-') => {
                        return Err(format!("unknown option for search: {other}"));
                    }
                    other if query.is_none() => query = Some(other.to_string()),
                    other => return Err(format!("unexpected extra argument for search: {other}")),
                }
            }
            let query = query.ok_or("search requires <query>")?;
            if query.trim().is_empty() {
                return Err("search query must not be blank".to_string());
            }
            SubCommand::Search {
                query,
                kind,
                path_prefix,
                include_libraries,
                limit,
                timeout_ms,
            }
        }
        "calls" => {
            let mut file: Option<String> = None;
            let mut line: Option<u64> = None;
            let mut col: Option<u64> = None;
            let mut symbol: Option<String> = None;
            let mut path_prefix: Option<String> = None;
            let mut exclude_tests = false;
            let mut depth = 2u64;
            let mut max_nodes = 40u64;
            let mut timeout_ms = 5000u64;
            let mut direction = "incoming".to_string();
            while let Some(arg) = it.next() {
                match arg.as_str() {
                    "--line" => {
                        let v = it.next().ok_or("--line requires a value")?;
                        line = Some(parse_u64_in_range(&v, "--line", 1, 10_000_000)?);
                    }
                    "--col" | "--column" => {
                        let v = it.next().ok_or("--col requires a value")?;
                        col = Some(parse_u64_in_range(&v, "--col", 1, 100_000)?);
                    }
                    "--symbol" => {
                        let v = it.next().ok_or("--symbol requires a value")?;
                        if v.trim().is_empty() {
                            return Err("--symbol must not be blank".to_string());
                        }
                        symbol = Some(v);
                    }
                    "--path-prefix" => {
                        let v = it.next().ok_or("--path-prefix requires a value")?;
                        if !v.trim().is_empty() {
                            path_prefix = Some(v);
                        }
                    }
                    "--exclude-tests" => exclude_tests = true,
                    "--depth" => {
                        let v = it.next().ok_or("--depth requires a value")?;
                        depth = parse_u64_in_range(&v, "--depth", 1, 3)?;
                    }
                    "--max-nodes" => {
                        let v = it.next().ok_or("--max-nodes requires a value")?;
                        max_nodes = parse_u64_in_range(&v, "--max-nodes", 1, 100)?;
                    }
                    "--timeout-ms" => {
                        let v = it.next().ok_or("--timeout-ms requires a value")?;
                        timeout_ms = parse_u64_in_range(&v, "--timeout-ms", 100, 10_000)?;
                    }
                    "--direction" => {
                        let v = it.next().ok_or("--direction requires a value")?;
                        if !matches!(v.as_str(), "incoming" | "outgoing" | "both") {
                            return Err(format!(
                                "--direction must be incoming|outgoing|both, got: {v}"
                            ));
                        }
                        direction = v;
                    }
                    "--pretty" => pretty = true,
                    "--control-url" => {
                        control_url = it.next().ok_or("--control-url requires a value")?;
                    }
                    "--project" => {
                        project = Some(PathBuf::from(
                            it.next().ok_or("--project requires a value")?,
                        ));
                    }
                    "-h" | "--help" => {
                        return Ok(CliArgs {
                            control_url,
                            project,
                            pretty,
                            help: true,
                            sub: None,
                        });
                    }
                    other if other.starts_with('-') => {
                        return Err(format!("unknown option for calls: {other}"));
                    }
                    other if file.is_none() => file = Some(other.to_string()),
                    other => return Err(format!("unexpected extra argument for calls: {other}")),
                }
            }
            let file = file.ok_or("calls requires <file>")?;
            validate_symbol_locator("calls", line, col, &symbol)?;
            SubCommand::Calls {
                file,
                line,
                col,
                symbol,
                path_prefix,
                exclude_tests,
                depth,
                max_nodes,
                timeout_ms,
                direction,
            }
        }
        "types" => {
            let mut file: Option<String> = None;
            let mut line: Option<u64> = None;
            let mut col: Option<u64> = None;
            let mut symbol: Option<String> = None;
            let mut path_prefix: Option<String> = None;
            let mut exclude_tests = false;
            let mut direction = "both".to_string();
            let mut depth = 2u64;
            let mut max_nodes = 40u64;
            let mut timeout_ms = 5000u64;
            while let Some(arg) = it.next() {
                match arg.as_str() {
                    "--line" => {
                        let v = it.next().ok_or("--line requires a value")?;
                        line = Some(parse_u64_in_range(&v, "--line", 1, 10_000_000)?);
                    }
                    "--col" | "--column" => {
                        let v = it.next().ok_or("--col requires a value")?;
                        col = Some(parse_u64_in_range(&v, "--col", 1, 100_000)?);
                    }
                    "--symbol" => {
                        let v = it.next().ok_or("--symbol requires a value")?;
                        if v.trim().is_empty() {
                            return Err("--symbol must not be blank".to_string());
                        }
                        symbol = Some(v);
                    }
                    "--path-prefix" => {
                        let v = it.next().ok_or("--path-prefix requires a value")?;
                        if !v.trim().is_empty() {
                            path_prefix = Some(v);
                        }
                    }
                    "--exclude-tests" => exclude_tests = true,
                    "--direction" => {
                        let v = it.next().ok_or("--direction requires a value")?;
                        if !matches!(v.as_str(), "both" | "subtypes" | "supertypes") {
                            return Err(format!(
                                "--direction must be both|subtypes|supertypes, got: {v}"
                            ));
                        }
                        direction = v;
                    }
                    "--depth" => {
                        let v = it.next().ok_or("--depth requires a value")?;
                        depth = parse_u64_in_range(&v, "--depth", 1, 3)?;
                    }
                    "--max-nodes" => {
                        let v = it.next().ok_or("--max-nodes requires a value")?;
                        max_nodes = parse_u64_in_range(&v, "--max-nodes", 1, 100)?;
                    }
                    "--timeout-ms" => {
                        let v = it.next().ok_or("--timeout-ms requires a value")?;
                        timeout_ms = parse_u64_in_range(&v, "--timeout-ms", 100, 10_000)?;
                    }
                    "--pretty" => pretty = true,
                    "--control-url" => {
                        control_url = it.next().ok_or("--control-url requires a value")?;
                    }
                    "--project" => {
                        project = Some(PathBuf::from(
                            it.next().ok_or("--project requires a value")?,
                        ));
                    }
                    "-h" | "--help" => {
                        return Ok(CliArgs {
                            control_url,
                            project,
                            pretty,
                            help: true,
                            sub: None,
                        });
                    }
                    other if other.starts_with('-') => {
                        return Err(format!("unknown option for types: {other}"));
                    }
                    other if file.is_none() => file = Some(other.to_string()),
                    other => return Err(format!("unexpected extra argument for types: {other}")),
                }
            }
            let file = file.ok_or("types requires <file>")?;
            validate_symbol_locator("types", line, col, &symbol)?;
            SubCommand::Types {
                file,
                line,
                col,
                symbol,
                path_prefix,
                exclude_tests,
                direction,
                depth,
                max_nodes,
                timeout_ms,
            }
        }
        "body" => {
            let mut file: Option<String> = None;
            let mut line: Option<u64> = None;
            let mut col: Option<u64> = None;
            let mut symbol: Option<String> = None;
            let mut targets: Vec<BodyTargetSpec> = Vec::new();
            let mut shadow = false;
            let mut include_doc = true;
            let mut max_lines = 200u64;
            while let Some(arg) = it.next() {
                match arg.as_str() {
                    "--line" => {
                        let v = it.next().ok_or("--line requires a value")?;
                        line = Some(parse_u64_in_range(&v, "--line", 1, 10_000_000)?);
                    }
                    "--col" | "--column" => {
                        let v = it.next().ok_or("--col requires a value")?;
                        col = Some(parse_u64_in_range(&v, "--col", 1, 100_000)?);
                    }
                    "--symbol" => {
                        let v = it.next().ok_or("--symbol requires a value")?;
                        if v.trim().is_empty() {
                            return Err("--symbol must not be blank".to_string());
                        }
                        symbol = Some(v);
                    }
                    "--target" => {
                        let v = it.next().ok_or("--target requires a value")?;
                        if targets.len() >= MAX_OUTLINE_FILES {
                            return Err(format!(
                                "body accepts at most {MAX_OUTLINE_FILES} --target items per call"
                            ));
                        }
                        targets.push(parse_body_target_spec(&v)?);
                    }
                    "--shadow" => shadow = true,
                    "--no-doc" => include_doc = false,
                    "--max-lines" => {
                        let v = it.next().ok_or("--max-lines requires a value")?;
                        max_lines = parse_u64_in_range(&v, "--max-lines", 1, 500)?;
                    }
                    "--pretty" => pretty = true,
                    "--control-url" => {
                        control_url = it.next().ok_or("--control-url requires a value")?;
                    }
                    "--project" => {
                        project = Some(PathBuf::from(
                            it.next().ok_or("--project requires a value")?,
                        ));
                    }
                    "-h" | "--help" => {
                        return Ok(CliArgs {
                            control_url,
                            project,
                            pretty,
                            help: true,
                            sub: None,
                        });
                    }
                    other if other.starts_with('-') => {
                        return Err(format!("unknown option for body: {other}"));
                    }
                    other if file.is_none() => file = Some(other.to_string()),
                    other => return Err(format!("unexpected extra argument for body: {other}")),
                }
            }
            if !targets.is_empty() {
                if file.is_some() || line.is_some() || col.is_some() || symbol.is_some() {
                    return Err(
                        "body accepts either <file> (--line & --col | --symbol) OR --target specs, not both"
                            .to_string(),
                    );
                }
            } else {
                let file = file.ok_or("body requires <file> or --target")?;
                validate_symbol_locator("body", line, col, &symbol)?;
                targets.push(BodyTargetSpec {
                    file,
                    line,
                    col,
                    symbol,
                });
            }
            SubCommand::Body {
                targets,
                shadow,
                include_doc,
                max_lines,
            }
        }
        "health" => {
            while let Some(arg) = it.next() {
                match arg.as_str() {
                    "--pretty" => pretty = true,
                    "--control-url" => {
                        control_url = it.next().ok_or("--control-url requires a value")?;
                    }
                    "-h" | "--help" => {
                        return Ok(CliArgs {
                            control_url,
                            project,
                            pretty,
                            help: true,
                            sub: None,
                        });
                    }
                    other => return Err(format!("unknown option for health: {other}")),
                }
            }
            SubCommand::Health
        }
        other => {
            return Err(format!(
                "unknown subcommand '{other}'; expected outline|symbol|search|calls|types|body|health"
            ));
        }
    };

    Ok(CliArgs {
        control_url,
        project,
        pretty,
        help: false,
        sub: Some(sub),
    })
}

fn append_single_outline_lines(lines: &mut Vec<String>, val: &Value, header_prefix: &str) {
    let ok = val.get("ok").and_then(Value::as_bool).unwrap_or(false);
    let fp = val.get("filePath").and_then(Value::as_str).unwrap_or("?");
    let mode = val.get("sourceMode").and_then(Value::as_str).unwrap_or("?");
    let hit = val
        .get("outlineCacheHit")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    lines.push(format!(
        "{header_prefix}outline ok={ok} file={fp} sourceMode={mode} cacheHit={hit}"
    ));
    if let Some(items) = val.get("items").and_then(Value::as_array) {
        let item_prefix = if header_prefix.is_empty() { "" } else { "  " };
        for item in items {
            let depth = item.get("depth").and_then(Value::as_u64).unwrap_or(1);
            let indent = "  ".repeat(depth as usize);
            let text = item
                .get("presentableText")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .or_else(|| item.get("name").and_then(Value::as_str))
                .unwrap_or("?");
            let kind = item.get("kind").and_then(Value::as_str).unwrap_or("");
            let l = item.get("line").and_then(Value::as_u64).unwrap_or(0);
            let c = item.get("column").and_then(Value::as_u64).unwrap_or(0);
            lines.push(format!("{item_prefix}{indent}{text} [{kind}] L{l}:{c}"));
        }
    }
}

fn format_pretty(sub: &SubCommand, val: &Value) -> String {
    let mut lines = Vec::new();
    let ok = val.get("ok").and_then(Value::as_bool).unwrap_or(false);
    match sub {
        SubCommand::Outline { .. } => {
            if let Some(results) = val.get("results").and_then(Value::as_array) {
                let mode = val
                    .get("mode")
                    .and_then(Value::as_str)
                    .unwrap_or("BATCH_OUTLINE");
                let file_count = val
                    .get("fileCount")
                    .and_then(Value::as_u64)
                    .unwrap_or(results.len() as u64);
                let cache_hits = val.get("cacheHits").and_then(Value::as_u64).unwrap_or(0);
                let total_items = val.get("totalItems").and_then(Value::as_u64).unwrap_or(0);
                lines.push(format!(
                    "outline ok={ok} mode={mode} files={file_count} cacheHits={cache_hits} totalItems={total_items}"
                ));
                for r in results {
                    append_single_outline_lines(&mut lines, r, "  ");
                }
            } else {
                append_single_outline_lines(&mut lines, val, "");
            }
        }
        SubCommand::Symbol { .. } => {
            let sym = val.get("symbol");
            let name = sym
                .and_then(|s| s.get("name"))
                .and_then(Value::as_str)
                .unwrap_or("?");
            let kind = sym
                .and_then(|s| s.get("kind"))
                .and_then(Value::as_str)
                .unwrap_or("");
            let hit = val
                .get("semanticCacheHit")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let refs = val
                .get("references")
                .and_then(Value::as_array)
                .map_or(0, Vec::len);
            lines.push(format!(
                "symbol ok={ok} name={name} kind={kind} refs={refs} cacheHit={hit}"
            ));
            if let Some(tests) = val.get("relatedTests").and_then(Value::as_array)
                && !tests.is_empty()
            {
                let joined: Vec<&str> = tests.iter().filter_map(Value::as_str).collect();
                lines.push(format!("  relatedTests: {}", joined.join(", ")));
            }
            if let Some(ref_arr) = val.get("references").and_then(Value::as_array) {
                for r in ref_arr.iter().take(20) {
                    let fp = r.get("filePath").and_then(Value::as_str).unwrap_or("?");
                    let l = r.get("line").and_then(Value::as_u64).unwrap_or(0);
                    let c = r.get("column").and_then(Value::as_u64).unwrap_or(0);
                    let txt = r.get("lineText").and_then(Value::as_str).unwrap_or("");
                    lines.push(format!("  {fp}:{l}:{c} {txt}"));
                }
            }
        }
        SubCommand::Search { .. } => {
            let query = val.get("query").and_then(Value::as_str).unwrap_or("?");
            let count = val.get("count").and_then(Value::as_u64).unwrap_or(0);
            let hit = val
                .get("searchCacheHit")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            lines.push(format!(
                "search ok={ok} query={query} count={count} cacheHit={hit}"
            ));
            if let Some(items) = val.get("items").and_then(Value::as_array) {
                for item in items {
                    let name = item.get("name").and_then(Value::as_str).unwrap_or("?");
                    let kind = item.get("kind").and_then(Value::as_str).unwrap_or("");
                    let fp = item.get("filePath").and_then(Value::as_str).unwrap_or("?");
                    let l = item.get("line").and_then(Value::as_u64).unwrap_or(0);
                    let c = item.get("column").and_then(Value::as_u64).unwrap_or(0);
                    lines.push(format!("  {name} [{kind}] -> {fp}:{l}:{c}"));
                }
            }
        }
        SubCommand::Calls { direction, .. } => {
            let dir = val
                .get("direction")
                .and_then(Value::as_str)
                .unwrap_or(direction.as_str());
            let root_name = val
                .get("root")
                .and_then(|r| r.get("name"))
                .and_then(Value::as_str)
                .unwrap_or("?");
            let node_count = val.get("nodeCount").and_then(Value::as_u64).unwrap_or(0);
            let edge_count = val.get("edgeCount").and_then(Value::as_u64).unwrap_or(0);
            let hit = val
                .get("hierarchyCacheHit")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            lines.push(format!(
                "calls ok={ok} direction={dir} root={root_name} nodes={node_count} edges={edge_count} cacheHit={hit}"
            ));
            let arrow = match dir {
                "outgoing" => "->",
                "both" => "<->",
                _ => "<-",
            };
            if let Some(nodes) = val.get("nodes").and_then(Value::as_array) {
                for n in nodes {
                    let d = n.get("depth").and_then(Value::as_u64).unwrap_or(0);
                    if d == 0 {
                        continue;
                    }
                    let indent = "  ".repeat(d as usize);
                    let name = n.get("name").and_then(Value::as_str).unwrap_or("?");
                    let fp = n.get("filePath").and_then(Value::as_str).unwrap_or("?");
                    let l = n.get("line").and_then(Value::as_u64).unwrap_or(0);
                    let mut marker = String::new();
                    if n.get("isEntryPoint").and_then(Value::as_bool) == Some(true) {
                        marker.push_str(" [ENTRY]");
                    }
                    if n.get("isLeafCallee").and_then(Value::as_bool) == Some(true) {
                        marker.push_str(" [LEAF]");
                    }
                    let test_tag = if n.get("testSource").and_then(Value::as_bool) == Some(true) {
                        " [TEST]"
                    } else {
                        ""
                    };
                    lines.push(format!(
                        "{indent}{arrow} {name}{marker}{test_tag} ({fp}:{l})"
                    ));
                }
            }
            if (dir == "incoming" || dir == "both")
                && let Some(entries) = val.get("entryPoints").and_then(Value::as_array)
                && !entries.is_empty()
            {
                let joined: Vec<&str> = entries
                    .iter()
                    .filter_map(|e| e.get("name").and_then(Value::as_str))
                    .collect();
                if !joined.is_empty() {
                    lines.push(format!("  entryPoints: {}", joined.join(", ")));
                }
            }
            if (dir == "outgoing" || dir == "both")
                && let Some(leaves) = val.get("leafCallees").and_then(Value::as_array)
                && !leaves.is_empty()
            {
                let joined: Vec<&str> = leaves
                    .iter()
                    .filter_map(|l| l.get("name").and_then(Value::as_str))
                    .collect();
                if !joined.is_empty() {
                    lines.push(format!("  leafCallees: {}", joined.join(", ")));
                }
            }
            if let Some(tests) = val.get("relatedTests").and_then(Value::as_array)
                && !tests.is_empty()
            {
                let joined: Vec<&str> = tests.iter().filter_map(Value::as_str).collect();
                lines.push(format!("  relatedTests: {}", joined.join(", ")));
            }
        }
        SubCommand::Types { direction, .. } => {
            let dir = val
                .get("direction")
                .and_then(Value::as_str)
                .unwrap_or(direction.as_str());
            let root_name = val
                .get("root")
                .and_then(|r| r.get("name"))
                .and_then(Value::as_str)
                .unwrap_or("?");
            let node_count = val.get("nodeCount").and_then(Value::as_u64).unwrap_or(0);
            let edge_count = val.get("edgeCount").and_then(Value::as_u64).unwrap_or(0);
            let hit = val
                .get("typeHierarchyCacheHit")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            lines.push(format!(
                "types ok={ok} direction={dir} root={root_name} nodes={node_count} edges={edge_count} cacheHit={hit}"
            ));
            for (arr_key, prefix) in [("supertypes", "^"), ("subtypes", "v")] {
                if let Some(arr) = val.get(arr_key).and_then(Value::as_array) {
                    for n in arr {
                        let d = n.get("depth").and_then(Value::as_u64).unwrap_or(1);
                        let indent = "  ".repeat(d as usize);
                        let name = n.get("name").and_then(Value::as_str).unwrap_or("?");
                        let kind = n.get("kind").and_then(Value::as_str).unwrap_or("");
                        let fp = n.get("filePath").and_then(Value::as_str).unwrap_or("?");
                        let l = n.get("line").and_then(Value::as_u64).unwrap_or(0);
                        let ext = if n.get("external").and_then(Value::as_bool) == Some(true) {
                            " [EXTERNAL]"
                        } else {
                            ""
                        };
                        let test_tag = if n.get("testSource").and_then(Value::as_bool) == Some(true)
                        {
                            " [TEST]"
                        } else {
                            ""
                        };
                        lines.push(format!(
                            "{indent}{prefix} {name} [{kind}]{ext}{test_tag} ({fp}:{l})"
                        ));
                    }
                }
            }
            if let Some(tests) = val.get("relatedTests").and_then(Value::as_array)
                && !tests.is_empty()
            {
                let joined: Vec<&str> = tests.iter().filter_map(Value::as_str).collect();
                lines.push(format!("  relatedTests: {}", joined.join(", ")));
            }
        }
        SubCommand::Body { .. } => {
            if let Some(results) = val.get("results").and_then(Value::as_array) {
                let count = val
                    .get("symbolCount")
                    .and_then(Value::as_u64)
                    .unwrap_or(results.len() as u64);
                lines.push(format!("body ok={ok} mode=BATCH_SYMBOL_BODY count={count}"));
                for item in results {
                    append_single_body_lines(&mut lines, item, "  ");
                }
            } else {
                append_single_body_lines(&mut lines, val, "");
            }
        }
        SubCommand::Health => {
            let ver = val
                .get("pluginVersion")
                .and_then(Value::as_str)
                .unwrap_or("?");
            let heap_used = val
                .get("heapUsedBytes")
                .and_then(Value::as_u64)
                .unwrap_or(0)
                / (1024 * 1024);
            let heap_max =
                val.get("heapMaxBytes").and_then(Value::as_u64).unwrap_or(0) / (1024 * 1024);
            let f_leases = val
                .get("activeFileLeases")
                .and_then(Value::as_u64)
                .unwrap_or(0);
            let s_leases = val
                .get("activeSemanticLeases")
                .and_then(Value::as_u64)
                .unwrap_or(0);
            let reqs = val.get("requests").and_then(Value::as_u64).unwrap_or(0);
            let fails = val.get("failures").and_then(Value::as_u64).unwrap_or(0);
            lines.push(format!(
                "health pluginVersion={ver} heapMB={heap_used}/{heap_max} leases={f_leases}/{s_leases} requests={reqs} failures={fails}"
            ));
            for key in [
                "shadowDiagnostics",
                "semanticQueries",
                "fileOutline",
                "symbolSearch",
                "symbolBody",
            ] {
                if let Some(m) = val.get(key) {
                    let size = m.get("cacheSize").and_then(Value::as_u64).unwrap_or(0);
                    let hits = m.get("cacheHits").and_then(Value::as_u64).unwrap_or(0);
                    let execs = m.get("executions").and_then(Value::as_u64).unwrap_or(0);
                    let coalesced = m.get("coalescedHits").and_then(Value::as_u64).unwrap_or(0);
                    let mut extra = String::new();
                    if key == "semanticQueries" {
                        if let Some(h) = m.get("hierarchyCacheSize").and_then(Value::as_u64) {
                            extra.push_str(&format!(" callsCache={h}"));
                        }
                        if let Some(t) = m.get("typeHierarchyCacheSize").and_then(Value::as_u64) {
                            extra.push_str(&format!(" typesCache={t}"));
                        }
                    }
                    lines.push(format!(
                        "  {key}: cacheSize={size} hits={hits} coalesced={coalesced} execs={execs}{extra}"
                    ));
                }
            }
            if let Some(tr) = val.get("transport") {
                let gz = tr.get("gzipResponses").and_then(Value::as_u64).unwrap_or(0);
                let saved = tr
                    .get("gzipSavedBytes")
                    .and_then(Value::as_u64)
                    .unwrap_or(0);
                let mut extra = String::new();
                if let Some(compact) = tr.get("compactResponses").and_then(Value::as_u64) {
                    extra.push_str(&format!(" compact={compact}"));
                }
                if let Some(batches) = tr.get("batchRequests").and_then(Value::as_u64) {
                    let batch_items = tr.get("batchItems").and_then(Value::as_u64).unwrap_or(0);
                    extra.push_str(&format!(" batches={batches} batchItems={batch_items}"));
                }
                lines.push(format!(
                    "  transport: gzipResponses={gz} savedBytes={saved}{extra}"
                ));
            }
        }
    }
    lines.join("\n")
}

fn append_single_body_lines(lines: &mut Vec<String>, val: &Value, prefix: &str) {
    let ok = val.get("ok").and_then(Value::as_bool).unwrap_or(false);
    let inner_indent = format!("{prefix}  ");
    if !ok {
        let err = val.get("error").and_then(Value::as_str).unwrap_or("FAILED");
        lines.push(format!("{prefix}body ok=false error={err}"));
        if let Some(cands) = val.get("candidates").and_then(Value::as_array) {
            for c in cands {
                let qn = c
                    .get("qualifiedName")
                    .and_then(Value::as_str)
                    .unwrap_or("?");
                let kind = c.get("kind").and_then(Value::as_str).unwrap_or("");
                let l = c.get("line").and_then(Value::as_u64).unwrap_or(0);
                let col = c.get("column").and_then(Value::as_u64).unwrap_or(0);
                lines.push(format!("{inner_indent}candidate: {qn} [{kind}] L{l}:{col}"));
            }
        }
        return;
    }
    let sym = val.get("symbol");
    let qn = sym
        .and_then(|s| s.get("qualifiedName"))
        .and_then(Value::as_str)
        .or_else(|| sym.and_then(|s| s.get("name")).and_then(Value::as_str))
        .unwrap_or("?");
    let kind = sym
        .and_then(|s| s.get("kind"))
        .and_then(Value::as_str)
        .unwrap_or("");
    let s_line = val.get("startLine").and_then(Value::as_u64).unwrap_or(1);
    let e_line = val.get("endLine").and_then(Value::as_u64).unwrap_or(s_line);
    let mode = val.get("sourceMode").and_then(Value::as_str).unwrap_or("?");
    let hit = val
        .get("bodyCacheHit")
        .and_then(Value::as_bool)
        .unwrap_or(false);
    lines.push(format!(
        "{prefix}body ok=true symbol={qn} [{kind}] lines={s_line}-{e_line} sourceMode={mode} cacheHit={hit}"
    ));
    if let Some(txt) = val.get("text").and_then(Value::as_str) {
        for (idx, line_txt) in txt.lines().enumerate() {
            lines.push(format!(
                "{inner_indent}L{}: {line_txt}",
                s_line + idx as u64
            ));
        }
    }
}

fn read_outline_shadow_content(
    rel: &str,
    abs: &std::path::Path,
) -> Result<(String, usize), String> {
    let bytes = fs::read(abs).map_err(|e| format!("failed to read {}: {e}", abs.display()))?;
    if bytes.len() > MAX_OUTLINE_BYTES {
        return Err(format!(
            "file '{}' exceeds 256 KiB limit ({} bytes)",
            rel,
            bytes.len()
        ));
    }
    if bytes.contains(&0u8) {
        return Err(format!("binary NUL byte detected in '{rel}'"));
    }
    let len = bytes.len();
    let txt = String::from_utf8(bytes).map_err(|_| format!("invalid UTF-8 in '{rel}'"))?;
    Ok((txt, len))
}

fn is_unknown_tool_rpc(rpc_err: &Option<(i64, String)>) -> bool {
    match rpc_err {
        Some((code, msg)) => {
            *code == -32602 || *code == -32601 || msg.to_ascii_lowercase().contains("unknown tool")
        }
        None => false,
    }
}

fn run() -> Result<bool, String> {
    let args = parse_args(env::args().skip(1))?;
    if args.help {
        println!(
            "usage:\n  idea-psi-query [--control-url URL] [--project PATH] [--pretty] outline <file>... [--shadow] [--include-fields] [--max-depth 1..4] [--max-items 1..200]\n  idea-psi-query [--control-url URL] [--project PATH] [--pretty] symbol <file> (--line N --col N | --symbol NAME) [--path-prefix PREFIX] [--exclude-tests] [--impact] [--max-results 1..100] [--timeout-ms 100..10000]\n  idea-psi-query [--control-url URL] [--project PATH] [--pretty] search <query> [--kind all|class|method|field] [--path-prefix PREFIX] [--include-libraries] [--limit 1..50] [--timeout-ms 100..10000]\n  idea-psi-query [--control-url URL] [--project PATH] [--pretty] calls <file> (--line N --col N | --symbol NAME) [--path-prefix PREFIX] [--exclude-tests] [--direction incoming|outgoing|both] [--depth 1..3] [--max-nodes 1..100] [--timeout-ms 100..10000]\n  idea-psi-query [--control-url URL] [--project PATH] [--pretty] types <file> (--line N --col N | --symbol NAME) [--path-prefix PREFIX] [--exclude-tests] [--direction both|subtypes|supertypes] [--depth 1..3] [--max-nodes 1..100] [--timeout-ms 100..10000]\n  idea-psi-query [--control-url URL] [--project PATH] [--pretty] body (<file> (--line N --col N | --symbol NAME) | --target <file>:<symbol|line:col>...) [--shadow] [--no-doc] [--max-lines 1..500]\n  idea-psi-query [--control-url URL] [--pretty] health"
        );
        return Ok(true);
    }
    let Some(sub) = args.sub else {
        return Err("missing subcommand".to_string());
    };

    let agent = ureq::AgentBuilder::new()
        .timeout(Duration::from_millis(TIMEOUT_MS))
        .build();

    if matches!(sub, SubCommand::Health) {
        let ControlCallResponse {
            is_error,
            value,
            rpc_error,
        } = post_control(&agent, &args.control_url, "health", json!({}), 1)?;
        if let Some((_, msg)) = rpc_error {
            return Err(format!("health RPC error: {msg}"));
        }
        if args.pretty {
            println!("{}", format_pretty(&sub, &value));
        } else {
            println!("{}", serde_json::to_string(&value).unwrap());
        }
        let ok = !is_error && value.get("pluginVersion").is_some();
        return Ok(ok);
    }

    let cwd = fs::canonicalize(env::current_dir().map_err(|e| format!("cwd error: {e}"))?)
        .map_err(|e| format!("cwd canonicalize error: {e}"))?;
    let (probe_roots, active_ws_root) = probe_v4_or_worktree_roots(&cwd);
    let project_path = discover_project_path(
        &agent,
        &args.control_url,
        args.project.as_deref(),
        &cwd,
        &probe_roots,
    )?;

    let project_buf = PathBuf::from(&project_path);
    if let SubCommand::Outline {
        ref files,
        shadow,
        include_fields,
        max_depth,
        max_items,
    } = sub
        && files.len() > 1
    {
        let mut prepared: Vec<(String, Option<String>)> = Vec::with_capacity(files.len());
        let mut total_shadow_bytes = 0usize;
        for f in files {
            let (rel, abs) =
                resolve_relative_file(f, &cwd, &project_buf, active_ws_root.as_deref())?;
            let content = if shadow {
                let (txt, len) = read_outline_shadow_content(&rel, &abs)?;
                total_shadow_bytes += len;
                if total_shadow_bytes > MAX_OUTLINE_BATCH_BYTES {
                    return Err(format!(
                        "batch outline shadow total exceeds 512 KiB limit ({total_shadow_bytes} bytes)"
                    ));
                }
                Some(txt)
            } else {
                None
            };
            prepared.push((rel, content));
        }

        let files_json: Vec<Value> = prepared
            .iter()
            .map(|(rel, content)| {
                let mut item = json!({ "filePath": rel });
                if let Some(txt) = content {
                    item.as_object_mut()
                        .unwrap()
                        .insert("content".to_string(), Value::String(txt.clone()));
                }
                item
            })
            .collect();

        let batch_resp = post_control(
            &agent,
            &args.control_url,
            "file_outline_many",
            json!({
                "projectPath": project_path,
                "files": files_json,
                "includeFields": include_fields,
                "maxDepth": max_depth,
                "maxItems": max_items,
            }),
            2,
        )?;
        let (is_error, value) = match &batch_resp.rpc_error {
            None => (batch_resp.is_error, batch_resp.value),
            Some(_) if is_unknown_tool_rpc(&batch_resp.rpc_error) => {
                let mut results = Vec::with_capacity(prepared.len());
                let mut cache_hits = 0u64;
                let mut total_items = 0u64;
                let mut any_error = false;
                for (idx, (rel, content)) in prepared.iter().enumerate() {
                    let mut single_args = json!({
                        "projectPath": project_path,
                        "filePath": rel,
                        "includeFields": include_fields,
                        "maxDepth": max_depth,
                        "maxItems": max_items,
                    });
                    if let Some(txt) = content {
                        single_args
                            .as_object_mut()
                            .unwrap()
                            .insert("content".to_string(), Value::String(txt.clone()));
                    }
                    let single_resp = post_control(
                        &agent,
                        &args.control_url,
                        "file_outline_readonly",
                        single_args,
                        (3 + idx) as u64,
                    )?;
                    if let Some((_, msg)) = single_resp.rpc_error {
                        return Err(format!("file_outline_readonly RPC error: {msg}"));
                    }
                    if single_resp.is_error
                        || single_resp.value.get("ok").and_then(Value::as_bool) != Some(true)
                    {
                        any_error = true;
                    }
                    if single_resp
                        .value
                        .get("outlineCacheHit")
                        .and_then(Value::as_bool)
                        == Some(true)
                    {
                        cache_hits += 1;
                    }
                    total_items += single_resp
                        .value
                        .get("itemCount")
                        .and_then(Value::as_u64)
                        .unwrap_or(0);
                    results.push(single_resp.value);
                }
                (
                    any_error,
                    json!({
                        "ok": !any_error,
                        "mode": "BATCH_OUTLINE_FALLBACK",
                        "projectPath": project_path,
                        "fileCount": results.len(),
                        "cacheHits": cache_hits,
                        "totalItems": total_items,
                        "results": results,
                    }),
                )
            }
            Some((_, msg)) => return Err(format!("file_outline_many RPC error: {msg}")),
        };

        if args.pretty {
            println!("{}", format_pretty(&sub, &value));
        } else {
            println!("{}", serde_json::to_string(&value).unwrap());
        }
        let ok = !is_error && value.get("ok").and_then(Value::as_bool).unwrap_or(false);
        return Ok(ok);
    }

    if let SubCommand::Body {
        ref targets,
        shadow,
        include_doc,
        max_lines,
    } = sub
        && targets.len() > 1
    {
        let mut prepared: Vec<Value> = Vec::with_capacity(targets.len());
        let mut total_shadow_bytes = 0usize;
        for t in targets {
            let (rel, abs) =
                resolve_relative_file(&t.file, &cwd, &project_buf, active_ws_root.as_deref())?;
            let mut m = json!({
                "projectPath": project_path,
                "filePath": rel,
                "includeDoc": include_doc,
                "maxLines": max_lines,
            });
            let obj = m.as_object_mut().unwrap();
            insert_locator(obj, t.line, t.col, &t.symbol);
            if shadow {
                let (txt, len) = read_outline_shadow_content(&rel, &abs)?;
                total_shadow_bytes += len;
                if total_shadow_bytes > MAX_OUTLINE_BATCH_BYTES {
                    return Err(format!(
                        "batch body shadow total exceeds 512 KiB limit ({total_shadow_bytes} bytes)"
                    ));
                }
                obj.insert("content".to_string(), Value::String(txt));
            }
            prepared.push(m);
        }
        let batch_calls: Vec<(&str, Value)> = prepared
            .iter()
            .map(|args_val| ("symbol_body_readonly", args_val.clone()))
            .collect();
        let responses = match post_control_batch(&agent, &args.control_url, &batch_calls, 2) {
            Ok(res) => res,
            Err(_) => {
                let mut fallback = Vec::with_capacity(batch_calls.len());
                for (idx, (tool, call_args)) in batch_calls.iter().enumerate() {
                    fallback.push(post_control(
                        &agent,
                        &args.control_url,
                        tool,
                        call_args.clone(),
                        (3 + idx) as u64,
                    )?);
                }
                fallback
            }
        };
        let mut results = Vec::with_capacity(responses.len());
        let mut any_error = false;
        for r in responses {
            if let Some((_, msg)) = r.rpc_error {
                return Err(format!("symbol_body_readonly RPC error: {msg}"));
            }
            if r.is_error || r.value.get("ok").and_then(Value::as_bool) != Some(true) {
                any_error = true;
            }
            results.push(r.value);
        }
        let out_val = json!({
            "ok": !any_error,
            "mode": "BATCH_SYMBOL_BODY",
            "symbolCount": results.len(),
            "results": results,
        });
        if args.pretty {
            println!("{}", format_pretty(&sub, &out_val));
        } else {
            println!("{}", serde_json::to_string(&out_val).unwrap());
        }
        return Ok(!any_error);
    }

    let (tool_name, rpc_args) = match &sub {
        SubCommand::Outline {
            files,
            shadow,
            include_fields,
            max_depth,
            max_items,
        } => {
            let file = files
                .first()
                .ok_or_else(|| "outline requires at least one <file>".to_string())?;
            let (rel, abs) =
                resolve_relative_file(file, &cwd, &project_buf, active_ws_root.as_deref())?;
            let content = if *shadow {
                Some(read_outline_shadow_content(&rel, &abs)?.0)
            } else {
                None
            };
            let mut m = json!({
                "projectPath": project_path,
                "filePath": rel,
                "includeFields": include_fields,
                "maxDepth": max_depth,
                "maxItems": max_items,
            });
            if let Some(txt) = content {
                m.as_object_mut()
                    .unwrap()
                    .insert("content".to_string(), Value::String(txt));
            }
            ("file_outline_readonly", m)
        }
        SubCommand::Symbol {
            file,
            line,
            col,
            symbol,
            path_prefix,
            exclude_tests,
            impact,
            max_results,
            timeout_ms,
        } => {
            let (rel, _) =
                resolve_relative_file(file, &cwd, &project_buf, active_ws_root.as_deref())?;
            let mut m = json!({
                "projectPath": project_path,
                "filePath": rel,
                "impact": impact,
                "maxResults": max_results,
                "timeoutMs": timeout_ms,
            });
            let obj = m.as_object_mut().unwrap();
            insert_locator(obj, *line, *col, symbol);
            if let Some(prefix) = path_prefix {
                obj.insert("pathPrefix".to_string(), Value::String(prefix.clone()));
            }
            if *exclude_tests {
                obj.insert("excludeTests".to_string(), Value::Bool(true));
            }
            ("symbol_context_readonly", m)
        }
        SubCommand::Search {
            query,
            kind,
            path_prefix,
            include_libraries,
            limit,
            timeout_ms,
        } => {
            let mut m = json!({
                "projectPath": project_path,
                "query": query,
                "kind": kind,
                "includeLibraries": include_libraries,
                "limit": limit,
            });
            let obj = m.as_object_mut().unwrap();
            if let Some(prefix) = path_prefix {
                obj.insert("pathPrefix".to_string(), Value::String(prefix.clone()));
            }
            if let Some(t) = timeout_ms {
                obj.insert("timeoutMs".to_string(), json!(t));
            }
            ("symbol_search_readonly", m)
        }
        SubCommand::Calls {
            file,
            line,
            col,
            symbol,
            path_prefix,
            exclude_tests,
            depth,
            max_nodes,
            timeout_ms,
            direction,
        } => {
            let (rel, _) =
                resolve_relative_file(file, &cwd, &project_buf, active_ws_root.as_deref())?;
            let mut m = json!({
                "projectPath": project_path,
                "filePath": rel,
                "depth": depth,
                "maxNodes": max_nodes,
                "timeoutMs": timeout_ms,
            });
            let obj = m.as_object_mut().unwrap();
            insert_locator(obj, *line, *col, symbol);
            if let Some(prefix) = path_prefix {
                obj.insert("pathPrefix".to_string(), Value::String(prefix.clone()));
            }
            if *exclude_tests {
                obj.insert("excludeTests".to_string(), Value::Bool(true));
            }
            if direction != "incoming" {
                obj.insert("direction".to_string(), Value::String(direction.clone()));
            }
            ("call_hierarchy_readonly", m)
        }
        SubCommand::Types {
            file,
            line,
            col,
            symbol,
            path_prefix,
            exclude_tests,
            direction,
            depth,
            max_nodes,
            timeout_ms,
        } => {
            let (rel, _) =
                resolve_relative_file(file, &cwd, &project_buf, active_ws_root.as_deref())?;
            let mut m = json!({
                "projectPath": project_path,
                "filePath": rel,
                "direction": direction,
                "depth": depth,
                "maxNodes": max_nodes,
                "timeoutMs": timeout_ms,
            });
            let obj = m.as_object_mut().unwrap();
            insert_locator(obj, *line, *col, symbol);
            if let Some(prefix) = path_prefix {
                obj.insert("pathPrefix".to_string(), Value::String(prefix.clone()));
            }
            if *exclude_tests {
                obj.insert("excludeTests".to_string(), Value::Bool(true));
            }
            ("type_hierarchy_readonly", m)
        }
        SubCommand::Body {
            targets,
            shadow,
            include_doc,
            max_lines,
        } => {
            let t = targets
                .first()
                .ok_or_else(|| "body requires at least one target".to_string())?;
            let (rel, abs) =
                resolve_relative_file(&t.file, &cwd, &project_buf, active_ws_root.as_deref())?;
            let content = if *shadow {
                Some(read_outline_shadow_content(&rel, &abs)?.0)
            } else {
                None
            };
            let mut m = json!({
                "projectPath": project_path,
                "filePath": rel,
                "includeDoc": include_doc,
                "maxLines": max_lines,
            });
            let obj = m.as_object_mut().unwrap();
            insert_locator(obj, t.line, t.col, &t.symbol);
            if let Some(txt) = content {
                obj.insert("content".to_string(), Value::String(txt));
            }
            ("symbol_body_readonly", m)
        }
        SubCommand::Health => unreachable!(),
    };

    let ControlCallResponse {
        is_error,
        value,
        rpc_error,
    } = post_control(&agent, &args.control_url, tool_name, rpc_args, 2)?;
    if let Some((_, msg)) = rpc_error {
        return Err(format!("{tool_name} RPC error: {msg}"));
    }

    if args.pretty {
        println!("{}", format_pretty(&sub, &value));
    } else {
        println!("{}", serde_json::to_string(&value).unwrap());
    }
    let ok = !is_error && value.get("ok").and_then(Value::as_bool).unwrap_or(false);
    Ok(ok)
}

fn main() -> ExitCode {
    match run() {
        Ok(true) => ExitCode::SUCCESS,
        Ok(false) => ExitCode::from(1),
        Err(err) => {
            eprintln!("idea-psi-query: {err}");
            ExitCode::from(2)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_outline_symbol_and_search_subcommands() {
        let o = parse_args([
            "--pretty".into(),
            "outline".into(),
            "src/Main.java".into(),
            "--shadow".into(),
            "--include-fields".into(),
            "--max-depth".into(),
            "3".into(),
            "--max-items".into(),
            "50".into(),
        ])
        .unwrap();
        assert!(o.pretty);
        assert_eq!(
            o.sub,
            Some(SubCommand::Outline {
                files: vec!["src/Main.java".into()],
                shadow: true,
                include_fields: true,
                max_depth: 3,
                max_items: 50,
            })
        );

        let batch_o = parse_args([
            "outline".into(),
            "src/A.java".into(),
            "src/B.java".into(),
            "--shadow".into(),
        ])
        .unwrap();
        assert_eq!(
            batch_o.sub,
            Some(SubCommand::Outline {
                files: vec!["src/A.java".into(), "src/B.java".into()],
                shadow: true,
                include_fields: false,
                max_depth: 2,
                max_items: 120,
            })
        );

        let sym = parse_args([
            "symbol".into(),
            "src/Main.java".into(),
            "--line".into(),
            "12".into(),
            "--col".into(),
            "8".into(),
            "--impact".into(),
        ])
        .unwrap();
        assert_eq!(
            sym.sub,
            Some(SubCommand::Symbol {
                file: "src/Main.java".into(),
                line: Some(12),
                col: Some(8),
                symbol: None,
                path_prefix: None,
                exclude_tests: false,
                impact: true,
                max_results: 50,
                timeout_ms: 5000,
            })
        );
        let sym_by_name = parse_args([
            "symbol".into(),
            "src/Main.java".into(),
            "--symbol".into(),
            "Main.run".into(),
            "--path-prefix".into(),
            "src/main".into(),
            "--exclude-tests".into(),
        ])
        .unwrap();
        assert_eq!(
            sym_by_name.sub,
            Some(SubCommand::Symbol {
                file: "src/Main.java".into(),
                line: None,
                col: None,
                symbol: Some("Main.run".into()),
                path_prefix: Some("src/main".into()),
                exclude_tests: true,
                impact: false,
                max_results: 50,
                timeout_ms: 5000,
            })
        );

        let sch = parse_args([
            "search".into(),
            "Greeting".into(),
            "--kind".into(),
            "class".into(),
            "--path-prefix".into(),
            "src/main/java".into(),
            "--limit".into(),
            "15".into(),
            "--timeout-ms".into(),
            "2500".into(),
        ])
        .unwrap();
        assert_eq!(
            sch.sub,
            Some(SubCommand::Search {
                query: "Greeting".into(),
                kind: "class".into(),
                path_prefix: Some("src/main/java".into()),
                include_libraries: false,
                limit: 15,
                timeout_ms: Some(2500),
            })
        );
    }

    #[test]
    fn rejects_invalid_flags_and_bounds() {
        assert!(parse_args([]).is_err());
        assert!(parse_args(["unknown".into()]).is_err());
        assert!(
            parse_args([
                "outline".into(),
                "a.java".into(),
                "--max-depth".into(),
                "5".into()
            ])
            .is_err()
        );
        assert!(
            parse_args([
                "symbol".into(),
                "a.java".into(),
                "--line".into(),
                "1".into()
            ])
            .is_err()
        );
        assert!(
            parse_args([
                "search".into(),
                "Foo".into(),
                "--kind".into(),
                "enum".into()
            ])
            .is_err()
        );
        assert!(parse_args(["search".into(), "   ".into()]).is_err());
        let mut nine = vec!["outline".into()];
        for i in 1..=9 {
            nine.push(format!("F{i}.java"));
        }
        assert!(parse_args(nine).is_err());
    }

    #[test]
    fn maps_worktree_path_and_selects_longest_project() {
        let matched = select_longest_ancestor_project(
            &[PathBuf::from("/workspace/monorepo/services/demo/src")],
            &[
                "/workspace/monorepo".into(),
                "/workspace/monorepo/services/demo".into(),
            ],
        );
        assert_eq!(
            matched.as_deref(),
            Some("/workspace/monorepo/services/demo")
        );

        let (rel, _) = resolve_relative_file(
            "src/App.kt",
            Path::new("/tmp/wt-branch"),
            Path::new("/tmp/base-repo"),
            Some(Path::new("/tmp/wt-branch")),
        )
        .unwrap();
        assert_eq!(rel, "src/App.kt");
    }

    #[test]
    fn formats_pretty_output_for_all_subcommands() {
        let outline_txt = format_pretty(
            &SubCommand::Outline {
                files: vec!["a.java".into()],
                shadow: false,
                include_fields: false,
                max_depth: 2,
                max_items: 10,
            },
            &json!({
                "ok": true,
                "filePath": "a.java",
                "sourceMode": "OPEN_PROJECT_PSI",
                "outlineCacheHit": false,
                "items": [{"name": "A", "presentableText": "A", "kind": "PsiClassImpl", "depth": 1, "line": 3, "column": 14}]
            }),
        );
        assert!(outline_txt.contains("outline ok=true file=a.java"));
        assert!(outline_txt.contains("A [PsiClassImpl] L3:14"));

        let batch_outline_txt = format_pretty(
            &SubCommand::Outline {
                files: vec!["a.java".into(), "b.java".into()],
                shadow: false,
                include_fields: false,
                max_depth: 2,
                max_items: 10,
            },
            &json!({
                "ok": true,
                "mode": "BATCH_OUTLINE",
                "fileCount": 2,
                "cacheHits": 1,
                "totalItems": 2,
                "results": [
                    {
                        "ok": true,
                        "filePath": "a.java",
                        "sourceMode": "OPEN_PROJECT_PSI",
                        "outlineCacheHit": false,
                        "items": [{"name": "A", "presentableText": "A", "kind": "PsiClassImpl", "depth": 1, "line": 3, "column": 14}]
                    },
                    {
                        "ok": true,
                        "filePath": "b.java",
                        "sourceMode": "OPEN_PROJECT_PSI",
                        "outlineCacheHit": true,
                        "items": [{"name": "B", "presentableText": "B", "kind": "PsiClassImpl", "depth": 1, "line": 2, "column": 14}]
                    }
                ]
            }),
        );
        assert!(
            batch_outline_txt
                .contains("outline ok=true mode=BATCH_OUTLINE files=2 cacheHits=1 totalItems=2")
        );
        assert!(batch_outline_txt.contains("  outline ok=true file=a.java"));
        assert!(batch_outline_txt.contains("    A [PsiClassImpl] L3:14"));
        assert!(batch_outline_txt.contains("  outline ok=true file=b.java"));

        let search_txt = format_pretty(
            &SubCommand::Search {
                query: "Greet".into(),
                kind: "class".into(),
                path_prefix: None,
                include_libraries: false,
                limit: 10,
                timeout_ms: None,
            },
            &json!({
                "ok": true,
                "query": "Greet",
                "count": 1,
                "searchCacheHit": true,
                "items": [{"name": "GreetingService", "kind": "PsiClassImpl", "filePath": "src/GreetingService.java", "line": 3, "column": 14}]
            }),
        );
        assert!(search_txt.contains("search ok=true query=Greet count=1 cacheHit=true"));
        assert!(
            search_txt.contains("GreetingService [PsiClassImpl] -> src/GreetingService.java:3:14")
        );

        let calls_args = parse_args([
            "calls".into(),
            "src/Service.java".into(),
            "--line".into(),
            "6".into(),
            "--col".into(),
            "19".into(),
            "--depth".into(),
            "2".into(),
            "--max-nodes".into(),
            "25".into(),
        ])
        .unwrap();
        assert_eq!(
            calls_args.sub,
            Some(SubCommand::Calls {
                file: "src/Service.java".into(),
                line: Some(6),
                col: Some(19),
                symbol: None,
                path_prefix: None,
                exclude_tests: false,
                depth: 2,
                max_nodes: 25,
                timeout_ms: 5000,
                direction: "incoming".into(),
            })
        );
        let calls_by_sym = parse_args([
            "calls".into(),
            "src/Service.java".into(),
            "--symbol".into(),
            "Service.greet".into(),
            "--path-prefix".into(),
            "src/main".into(),
            "--exclude-tests".into(),
        ])
        .unwrap();
        assert_eq!(
            calls_by_sym.sub,
            Some(SubCommand::Calls {
                file: "src/Service.java".into(),
                line: None,
                col: None,
                symbol: Some("Service.greet".into()),
                path_prefix: Some("src/main".into()),
                exclude_tests: true,
                depth: 2,
                max_nodes: 40,
                timeout_ms: 5000,
                direction: "incoming".into(),
            })
        );
        assert!(
            parse_args([
                "calls".into(),
                "src/Service.java".into(),
                "--line".into(),
                "1".into(),
                "--col".into(),
                "1".into(),
                "--symbol".into(),
                "greet".into(),
            ])
            .is_err()
        );
        assert!(
            parse_args([
                "calls".into(),
                "src/Service.java".into(),
                "--line".into(),
                "1".into(),
                "--col".into(),
                "1".into(),
                "--depth".into(),
                "4".into(),
            ])
            .is_err()
        );
        assert!(
            parse_args([
                "calls".into(),
                "src/Service.java".into(),
                "--line".into(),
                "1".into(),
                "--col".into(),
                "1".into(),
                "--direction".into(),
                "sideways".into(),
            ])
            .is_err()
        );
        let both_calls_args = parse_args([
            "calls".into(),
            "src/Service.java".into(),
            "--line".into(),
            "6".into(),
            "--col".into(),
            "19".into(),
            "--direction".into(),
            "both".into(),
        ])
        .unwrap();
        assert!(matches!(
            both_calls_args.sub,
            Some(SubCommand::Calls { ref direction, .. }) if direction == "both"
        ));

        let calls_txt = format_pretty(
            &calls_args.sub.unwrap(),
            &json!({
                "ok": true,
                "direction": "incoming",
                "root": {"name": "greet"},
                "nodeCount": 2,
                "edgeCount": 1,
                "hierarchyCacheHit": false,
                "nodes": [
                    {"depth": 0, "name": "greet"},
                    {"depth": 1, "name": "handle", "filePath": "src/Controller.java", "line": 8, "isEntryPoint": true, "testSource": false}
                ],
                "relatedTests": ["src/ServiceTest.java"]
            }),
        );
        assert!(calls_txt.contains(
            "calls ok=true direction=incoming root=greet nodes=2 edges=1 cacheHit=false"
        ));
        assert!(calls_txt.contains("<- handle [ENTRY] (src/Controller.java:8)"));
        assert!(calls_txt.contains("relatedTests: src/ServiceTest.java"));

        let out_calls_args = parse_args([
            "calls".into(),
            "src/Controller.java".into(),
            "--line".into(),
            "8".into(),
            "--col".into(),
            "10".into(),
            "--direction".into(),
            "outgoing".into(),
        ])
        .unwrap();
        let out_calls_txt = format_pretty(
            &out_calls_args.sub.unwrap(),
            &json!({
                "ok": true,
                "direction": "outgoing",
                "root": {"name": "handle"},
                "nodeCount": 2,
                "edgeCount": 1,
                "hierarchyCacheHit": true,
                "nodes": [
                    {"depth": 0, "name": "handle"},
                    {"depth": 1, "name": "format", "filePath": "src/Formatter.java", "line": 4, "isLeafCallee": true, "testSource": false}
                ],
                "leafCallees": [{"name": "format", "filePath": "src/Formatter.java", "line": 4}]
            }),
        );
        assert!(out_calls_txt.contains(
            "calls ok=true direction=outgoing root=handle nodes=2 edges=1 cacheHit=true"
        ));
        assert!(out_calls_txt.contains("-> format [LEAF] (src/Formatter.java:4)"));
        assert!(out_calls_txt.contains("leafCallees: format"));

        let health_args = parse_args(["health".into(), "--pretty".into()]).unwrap();
        assert_eq!(health_args.sub, Some(SubCommand::Health));
        let health_txt = format_pretty(
            &SubCommand::Health,
            &json!({
                "pluginVersion": "0.1.50",
                "heapUsedBytes": 200 * 1024 * 1024,
                "heapMaxBytes": 1024 * 1024 * 1024,
                "activeFileLeases": 0,
                "activeSemanticLeases": 0,
                "requests": 10,
                "failures": 0,
                "semanticQueries": {"cacheSize": 2, "hierarchyCacheSize": 1, "typeHierarchyCacheSize": 3, "cacheHits": 4, "executions": 3},
                "symbolSearch": {"cacheSize": 2, "cacheHits": 4, "executions": 3},
                "transport": {"gzipResponses": 5, "gzipSavedBytes": 12345, "compactResponses": 7, "batchRequests": 2, "batchItems": 6}
            }),
        );
        assert!(health_txt.contains("health pluginVersion=0.1.50 heapMB=200/1024 leases=0/0"));
        assert!(health_txt.contains("callsCache=1 typesCache=3"));
        assert!(health_txt.contains(
            "transport: gzipResponses=5 savedBytes=12345 compact=7 batches=2 batchItems=6"
        ));

        let types_args = parse_args([
            "types".into(),
            "src/Service.java".into(),
            "--line".into(),
            "3".into(),
            "--col".into(),
            "14".into(),
            "--direction".into(),
            "both".into(),
            "--depth".into(),
            "2".into(),
        ])
        .unwrap();
        assert_eq!(
            types_args.sub,
            Some(SubCommand::Types {
                file: "src/Service.java".into(),
                line: Some(3),
                col: Some(14),
                symbol: None,
                path_prefix: None,
                exclude_tests: false,
                direction: "both".into(),
                depth: 2,
                max_nodes: 40,
                timeout_ms: 5000,
            })
        );
        let types_by_sym = parse_args([
            "types".into(),
            "src/Service.java".into(),
            "--symbol".into(),
            "Service".into(),
            "--path-prefix".into(),
            "src/main".into(),
            "--exclude-tests".into(),
        ])
        .unwrap();
        assert_eq!(
            types_by_sym.sub,
            Some(SubCommand::Types {
                file: "src/Service.java".into(),
                line: None,
                col: None,
                symbol: Some("Service".into()),
                path_prefix: Some("src/main".into()),
                exclude_tests: true,
                direction: "both".into(),
                depth: 2,
                max_nodes: 40,
                timeout_ms: 5000,
            })
        );
        assert!(
            parse_args([
                "types".into(),
                "src/Service.java".into(),
                "--line".into(),
                "3".into(),
                "--col".into(),
                "14".into(),
                "--direction".into(),
                "incoming".into(),
            ])
            .is_err()
        );
        let types_txt = format_pretty(
            &types_args.sub.unwrap(),
            &json!({
                "ok": true,
                "direction": "both",
                "root": {"name": "BaseImpl"},
                "nodeCount": 3,
                "edgeCount": 2,
                "typeHierarchyCacheHit": false,
                "supertypes": [{"name": "BaseApi", "kind": "PsiClassImpl", "depth": 1, "filePath": "src/BaseApi.java", "line": 3, "external": false, "testSource": false}],
                "subtypes": [{"name": "ChildImpl", "kind": "PsiClassImpl", "depth": 1, "filePath": "src/ChildImpl.java", "line": 3, "external": false, "testSource": true}],
                "relatedTests": ["src/ChildImpl.java"]
            }),
        );
        assert!(
            types_txt.contains(
                "types ok=true direction=both root=BaseImpl nodes=3 edges=2 cacheHit=false"
            )
        );
        assert!(types_txt.contains("  ^ BaseApi [PsiClassImpl] (src/BaseApi.java:3)"));
        assert!(types_txt.contains("  v ChildImpl [PsiClassImpl] [TEST] (src/ChildImpl.java:3)"));
        assert!(types_txt.contains("relatedTests: src/ChildImpl.java"));

        let body_args = parse_args([
            "body".into(),
            "src/Service.java".into(),
            "--symbol".into(),
            "Service.greet".into(),
            "--shadow".into(),
            "--no-doc".into(),
            "--max-lines".into(),
            "50".into(),
        ])
        .unwrap();
        assert_eq!(
            body_args.sub,
            Some(SubCommand::Body {
                targets: vec![BodyTargetSpec {
                    file: "src/Service.java".into(),
                    line: None,
                    col: None,
                    symbol: Some("Service.greet".into()),
                }],
                shadow: true,
                include_doc: false,
                max_lines: 50,
            })
        );
        let batch_body = parse_args([
            "body".into(),
            "--target".into(),
            "src/A.java:A.foo".into(),
            "--target".into(),
            "src/B.java:10:5".into(),
        ])
        .unwrap();
        assert_eq!(
            batch_body.sub,
            Some(SubCommand::Body {
                targets: vec![
                    BodyTargetSpec {
                        file: "src/A.java".into(),
                        line: None,
                        col: None,
                        symbol: Some("A.foo".into()),
                    },
                    BodyTargetSpec {
                        file: "src/B.java".into(),
                        line: Some(10),
                        col: Some(5),
                        symbol: None,
                    },
                ],
                shadow: false,
                include_doc: true,
                max_lines: 200,
            })
        );
        assert!(
            parse_args([
                "body".into(),
                "src/A.java".into(),
                "--symbol".into(),
                "A".into(),
                "--target".into(),
                "src/B.java:B".into(),
            ])
            .is_err()
        );
        assert!(parse_args(["body".into(), "src/Service.java".into()]).is_err());
        assert!(
            parse_args([
                "body".into(),
                "src/Service.java".into(),
                "--line".into(),
                "1".into(),
                "--symbol".into(),
                "greet".into()
            ])
            .is_err()
        );
        let body_txt = format_pretty(
            &body_args.sub.unwrap(),
            &json!({
                "ok": true,
                "sourceMode": "IN_MEMORY_SHADOW_PSI",
                "bodyCacheHit": false,
                "symbol": {"name": "greet", "qualifiedName": "Service.greet", "kind": "PsiMethodImpl"},
                "startLine": 10,
                "endLine": 11,
                "text": "void greet() {\n}"
            }),
        );
        assert!(body_txt.contains("body ok=true symbol=Service.greet [PsiMethodImpl] lines=10-11"));
        assert!(body_txt.contains("  L10: void greet() {"));
        assert!(body_txt.contains("  L11: }"));

        let batch_body_txt = format_pretty(
            &batch_body.sub.unwrap(),
            &json!({
                "ok": true,
                "mode": "BATCH_SYMBOL_BODY",
                "symbolCount": 1,
                "results": [{
                    "ok": true,
                    "sourceMode": "OPEN_PROJECT_PSI",
                    "bodyCacheHit": false,
                    "symbol": {"name": "foo", "qualifiedName": "A.foo", "kind": "PsiMethodImpl"},
                    "startLine": 3,
                    "endLine": 3,
                    "text": "void foo() {}"
                }]
            }),
        );
        assert!(batch_body_txt.contains("body ok=true mode=BATCH_SYMBOL_BODY count=1"));
        assert!(batch_body_txt.contains("  body ok=true symbol=A.foo [PsiMethodImpl] lines=3-3"));
    }
}
