//! Snapshot only installed SDK jars. No builds, user settings, credentials or sessions (`prepare-sdk.py`).

use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use idea_psi_mcp_cli::{collect_files_recursive, sha256_file};

fn main() -> ExitCode {
    let mut idea_home: Option<PathBuf> = None;
    let mut mcp_plugin: Option<PathBuf> = None;
    let mut output: Option<PathBuf> = None;

    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--idea-home" => idea_home = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--mcp-plugin" => mcp_plugin = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--output" => output = Some(PathBuf::from(args.next().unwrap_or_default())),
            "-h" | "--help" => {
                println!(
                    "usage: idea-psi-prepare-sdk --idea-home DIR --mcp-plugin DIR --output DIR"
                );
                return ExitCode::SUCCESS;
            }
            other => {
                eprintln!("unknown argument: {other}");
                return ExitCode::from(2);
            }
        }
    }
    let (Some(idea), Some(mcp), Some(out)) = (idea_home, mcp_plugin, output) else {
        eprintln!("--idea-home, --mcp-plugin, and --output are required");
        return ExitCode::from(2);
    };

    if out.exists() {
        eprintln!("Output exists; choose a fresh SDK directory");
        return ExitCode::from(1);
    }

    let sources: [(&str, PathBuf); 4] = [
        ("lib", idea.join("lib")),
        ("kotlinc", idea.join("plugins/Kotlin/kotlinc/lib")),
        ("mcp", mcp.join("lib")),
        ("vcs", idea.join("plugins/platform-vcs-plugin/lib")),
    ];
    for (_, path) in &sources {
        if !path.is_dir() {
            eprintln!("Missing SDK input: {}", path.display());
            return ExitCode::from(1);
        }
    }

    let mut manifest = BTreeMap::new();
    for (label, src_dir) in &sources {
        let Ok(files) = collect_files_recursive(src_dir) else {
            eprintln!("Failed scanning {}", src_dir.display());
            return ExitCode::from(1);
        };
        for jar in files {
            if jar.extension().and_then(|s| s.to_str()) != Some("jar") {
                continue;
            }
            let rel = jar.strip_prefix(src_dir).unwrap();
            let target = out.join(label).join(rel);
            if let Some(parent) = target.parent()
                && let Err(e) = fs::create_dir_all(parent)
            {
                eprintln!("Failed creating {}: {e}", parent.display());
                return ExitCode::from(1);
            }
            if let Err(e) = fs::copy(&jar, &target) {
                eprintln!("Failed copying {}: {e}", jar.display());
                return ExitCode::from(1);
            }
            let key = Path::new(label).join(rel).to_string_lossy().into_owned();
            let Ok(h) = sha256_file(&target) else {
                eprintln!("Failed hashing {}", target.display());
                return ExitCode::from(1);
            };
            manifest.insert(key, h);
        }
    }

    let json_text = format!("{}\n", serde_json::to_string_pretty(&manifest).unwrap());
    if let Err(e) = fs::write(out.join("sha256.json"), json_text) {
        eprintln!("Failed writing sha256.json: {e}");
        return ExitCode::from(1);
    }
    println!("SDK jars: {}", manifest.len());
    ExitCode::SUCCESS
}
