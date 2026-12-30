//! Universal local builder & test runner for the Agent IDEA IntelliJ plugin.
//!
//! Works against any local IntelliJ IDEA 2026.3+ installation (or a prepared SDK directory)
//! without requiring external build servers.

use std::env;
use std::fs::{self, File};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};

use idea_psi_mcp_cli::{collect_files_recursive, sha256_file};
use quick_xml::Reader;
use quick_xml::events::Event;
use zip::ZipWriter;
use zip::write::SimpleFileOptions;

fn read_plugin_version(xml_path: &Path) -> Result<String, String> {
    let content = fs::read_to_string(xml_path).map_err(|e| e.to_string())?;
    let mut reader = Reader::from_str(&content);
    let mut in_version = false;
    loop {
        match reader.read_event() {
            Ok(Event::Start(e)) if e.name().as_ref() == b"version" => in_version = true,
            Ok(Event::Text(e)) if in_version => {
                let text = String::from_utf8_lossy(e.as_ref()).trim().to_string();
                if text.is_empty() || !text.chars().all(|c| c.is_ascii_digit() || c == '.') {
                    return Err("Invalid plugin version".to_string());
                }
                return Ok(text);
            }
            Ok(Event::End(e)) if e.name().as_ref() == b"version" => in_version = false,
            Ok(Event::Eof) => break,
            Err(e) => return Err(e.to_string()),
            _ => {}
        }
    }
    Err("Invalid plugin version".to_string())
}

fn collect_jars(dir: &Path, skip_rt: bool) -> Vec<String> {
    let Ok(files) = collect_files_recursive(dir) else {
        return Vec::new();
    };
    files
        .into_iter()
        .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("jar"))
        .filter(|p| {
            if !skip_rt {
                return true;
            }
            let Ok(rel) = p.strip_prefix(dir) else {
                return true;
            };
            !rel.components().any(|c| c.as_os_str() == "rt")
        })
        .map(|p| p.to_string_lossy().into_owned())
        .collect()
}

fn run_step(label: &str, cmd: &[String]) -> Result<(), String> {
    let status = Command::new(&cmd[0])
        .args(&cmd[1..])
        .status()
        .map_err(|e| format!("{label}: failed to spawn {}: {e}", cmd[0]))?;
    if !status.success() {
        return Err(format!(
            "{label}: exited with status {}",
            status.code().unwrap_or(-1)
        ));
    }
    println!("[PASS] {label}");
    Ok(())
}

const CLASSPATH_SEP: &str = if cfg!(windows) { ";" } else { ":" };

fn user_home_dir() -> Option<PathBuf> {
    env::var_os("HOME")
        .or_else(|| env::var_os("USERPROFILE"))
        .map(PathBuf::from)
}

fn auto_detect_idea_home() -> Option<PathBuf> {
    if let Ok(p) = env::var("IDEA_HOME") {
        let pb = PathBuf::from(p);
        if pb.join("lib").is_dir() {
            return Some(pb);
        }
    }
    let mut candidates = vec![
        PathBuf::from("/Applications/IntelliJ IDEA.app/Contents"),
        PathBuf::from("/opt/intellij-idea"),
    ];
    if let Some(home) = user_home_dir() {
        candidates.push(home.join(".local/share/JetBrains/Toolbox/apps/intellij-idea"));
        candidates.push(home.join(".local/share/JetBrains/Toolbox/apps/intellij-idea-ultimate"));
        candidates.push(home.join("Applications/IntelliJ IDEA.app/Contents"));
    }
    if let Some(local_app_data) = env::var_os("LOCALAPPDATA").map(PathBuf::from) {
        candidates.push(local_app_data.join("Programs/IntelliJ IDEA"));
        candidates.push(local_app_data.join("Programs/IntelliJ IDEA Ultimate"));
        candidates.push(local_app_data.join("JetBrains/Toolbox/apps/intellij-idea"));
    }
    candidates.into_iter().find(|p| p.join("lib").is_dir())
}

fn auto_detect_mcp_plugin(idea_home: &Path) -> Option<PathBuf> {
    if let Ok(p) = env::var("IDEA_MCP_PLUGIN") {
        let pb = PathBuf::from(p);
        if pb.join("lib").is_dir() {
            return Some(pb);
        }
    }
    let bundled = idea_home.join("plugins/mcpserver-plugin");
    if bundled.join("lib").is_dir() {
        return Some(bundled);
    }
    let mut share_roots = Vec::new();
    if let Some(home) = user_home_dir() {
        share_roots.push(home.join(".local/share/JetBrains"));
        share_roots.push(home.join("Library/Application Support/JetBrains"));
    }
    if let Some(app_data) = env::var_os("APPDATA").map(PathBuf::from) {
        share_roots.push(app_data.join("JetBrains"));
    }
    for root in share_roots {
        let Ok(entries) = fs::read_dir(&root) else {
            continue;
        };
        let mut dirs: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                p.file_name()
                    .and_then(|n| n.to_str())
                    .is_some_and(|n| n.starts_with("IntelliJIdea"))
            })
            .collect();
        dirs.sort();
        dirs.reverse();
        for dir in dirs {
            let p = dir.join("mcpserver-plugin");
            if p.join("lib").is_dir() {
                return Some(p);
            }
        }
    }
    None
}

fn add_file_to_zip<W: Write + std::io::Seek>(
    zip: &mut ZipWriter<W>,
    entry_name: &str,
    src: &Path,
) -> Result<(), String> {
    let options = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    zip.start_file(entry_name, options)
        .map_err(|e| format!("zip start {entry_name}: {e}"))?;
    let bytes = fs::read(src).map_err(|e| format!("read {}: {e}", src.display()))?;
    zip.write_all(&bytes)
        .map_err(|e| format!("zip write {entry_name}: {e}"))
}

fn package_plugin_jar(
    compiled_jar: &Path,
    resources_dir: &Path,
    out_jar: &Path,
) -> Result<(), String> {
    let resource_files = collect_files_recursive(resources_dir).map_err(|e| e.to_string())?;
    let mut resource_entries = Vec::new();
    let mut resource_names = std::collections::BTreeSet::new();
    for file in resource_files {
        if !file.is_file() {
            continue;
        }
        let rel = file
            .strip_prefix(resources_dir)
            .map_err(|e| e.to_string())?
            .to_string_lossy()
            .replace('\\', "/");
        resource_names.insert(rel.clone());
        resource_entries.push((rel, file));
    }

    let in_file = File::open(compiled_jar).map_err(|e| e.to_string())?;
    let mut archive = zip::ZipArchive::new(in_file).map_err(|e| e.to_string())?;
    let out_file = File::create(out_jar).map_err(|e| e.to_string())?;
    let mut writer = ZipWriter::new(out_file);
    let options = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);

    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).map_err(|e| e.to_string())?;
        let name = entry.name().to_string();
        if entry.is_dir() || resource_names.contains(&name) {
            continue;
        }
        writer
            .start_file(&name, options)
            .map_err(|e| e.to_string())?;
        std::io::copy(&mut entry, &mut writer).map_err(|e| e.to_string())?;
    }
    for (entry_name, src) in resource_entries {
        add_file_to_zip(&mut writer, &entry_name, &src)?;
    }
    writer.finish().map_err(|e| e.to_string())?;
    Ok(())
}

fn run_build(
    plugin_dir: &Path,
    sdk_dir: Option<&Path>,
    idea_home: Option<&Path>,
    mcp_plugin: Option<&Path>,
    skip_tests: bool,
) -> Result<(), String> {
    let (lib_dir, kotlinc_dir, mcp_dir, vcs_dir) = if let Some(sdk) = sdk_dir {
        (
            sdk.join("lib"),
            sdk.join("kotlinc"),
            sdk.join("mcp"),
            sdk.join("vcs"),
        )
    } else {
        let idea = idea_home
            .map(PathBuf::from)
            .or_else(auto_detect_idea_home)
            .ok_or_else(|| {
                "Could not locate IntelliJ IDEA installation; pass --idea-home DIR or --sdk DIR"
                    .to_string()
            })?;
        let mcp = mcp_plugin
            .map(PathBuf::from)
            .or_else(|| auto_detect_mcp_plugin(&idea))
            .ok_or_else(|| {
                "Could not locate JetBrains mcpserver-plugin; pass --mcp-plugin DIR or --sdk DIR"
                    .to_string()
            })?;
        (
            idea.join("lib"),
            idea.join("plugins/Kotlin/kotlinc/lib"),
            mcp.join("lib"),
            idea.join("plugins/platform-vcs-plugin/lib"),
        )
    };

    for (label, d) in [
        ("lib", &lib_dir),
        ("kotlinc", &kotlinc_dir),
        ("mcp", &mcp_dir),
        ("vcs", &vcs_dir),
    ] {
        if !d.is_dir() {
            return Err(format!("Missing {label} directory: {}", d.display()));
        }
    }

    let out = plugin_dir.join("build/local");
    fs::create_dir_all(&out).map_err(|e| e.to_string())?;
    let plugin_xml = plugin_dir.join("src/main/resources/META-INF/plugin.xml");
    let version = read_plugin_version(&plugin_xml)?;

    let mut cp_parts = Vec::new();
    cp_parts.extend(collect_jars(&lib_dir, true));
    cp_parts.extend(collect_jars(&mcp_dir, false));
    cp_parts.extend(collect_jars(&vcs_dir, false));
    for name in [
        "kotlin-stdlib.jar",
        "kotlin-reflect.jar",
        "annotations-13.0.jar",
    ] {
        cp_parts.push(kotlinc_dir.join(name).to_string_lossy().into_owned());
    }
    let cp = cp_parts.join(CLASSPATH_SEP);

    let mut compiler_jars: Vec<String> = fs::read_dir(&kotlinc_dir)
        .map_err(|e| e.to_string())?
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.is_file() && p.extension().and_then(|s| s.to_str()) == Some("jar"))
        .map(|p| p.to_string_lossy().into_owned())
        .collect();
    compiler_jars.sort();
    let compiler_cp = compiler_jars.join(CLASSPATH_SEP);

    let compiler_base = vec![
        "java".to_string(),
        "-Xmx2g".to_string(),
        "-cp".to_string(),
        compiler_cp,
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler".to_string(),
        "-no-stdlib".to_string(),
        "-no-reflect".to_string(),
        "-jvm-target".to_string(),
        "25".to_string(),
        "-classpath".to_string(),
        cp.clone(),
    ];

    let kt_files = |dir: &Path| -> Vec<String> {
        collect_files_recursive(dir)
            .unwrap_or_default()
            .into_iter()
            .filter(|p| p.extension().and_then(|s| s.to_str()) == Some("kt"))
            .map(|p| p.to_string_lossy().into_owned())
            .collect()
    };

    let core_dir = plugin_dir.join("src/main/kotlin/dev/lumlase/idea");

    if !skip_tests {
        let mut guard_cmd = compiler_base.clone();
        guard_cmd.push(
            core_dir
                .join("SessionCloseGuard.kt")
                .to_string_lossy()
                .into_owned(),
        );
        guard_cmd.extend(kt_files(&plugin_dir.join("src/guardTest/kotlin")));
        let guard_jar = out.join("guard-tests.jar");
        guard_cmd.extend(["-d".into(), guard_jar.to_string_lossy().into_owned()]);
        run_step("guard-compile", &guard_cmd)?;
        run_step(
            "guard-assertions",
            &[
                "java".into(),
                "-cp".into(),
                format!("{}{CLASSPATH_SEP}{cp}", guard_jar.display()),
                "dev.lumlase.idea.SessionCloseGuardTestKt".into(),
            ],
        )?;

        let mut safety_cmd = compiler_base.clone();
        safety_cmd.push(
            core_dir
                .join("CallBarrier.kt")
                .to_string_lossy()
                .into_owned(),
        );
        safety_cmd.push(
            core_dir
                .join("ProjectSafety.kt")
                .to_string_lossy()
                .into_owned(),
        );
        safety_cmd.extend(kt_files(&plugin_dir.join("src/safetyTest/kotlin")));
        let safety_jar = out.join("safety-tests.jar");
        safety_cmd.extend(["-d".into(), safety_jar.to_string_lossy().into_owned()]);
        run_step("safety-compile", &safety_cmd)?;
        run_step(
            "safety-assertions",
            &[
                "java".into(),
                "-cp".into(),
                format!("{}{CLASSPATH_SEP}{cp}", safety_jar.display()),
                "dev.lumlase.idea.ProjectSafetyTestKt".into(),
            ],
        )?;

        let mut core_cmd = compiler_base.clone();
        for name in [
            "AgentIdeaConfig.kt",
            "LeaseEngine.kt",
            "CallBarrier.kt",
            "WorktreePaths.kt",
            "ProcessOutput.kt",
            "CapacitySampler.kt",
            "LeaseFiles.kt",
            "DiagnosticCoordinator.kt",
            "AnalysisScope.kt",
            "SemanticBudget.kt",
            "CapabilitySelection.kt",
        ] {
            core_cmd.push(core_dir.join(name).to_string_lossy().into_owned());
        }
        core_cmd.extend(kt_files(&plugin_dir.join("src/test/kotlin")));
        let core_jar = out.join("core-tests.jar");
        core_cmd.extend(["-d".into(), core_jar.to_string_lossy().into_owned()]);
        run_step("core-compile", &core_cmd)?;
        run_step(
            "core-assertions",
            &[
                "java".into(),
                "-cp".into(),
                format!("{}{CLASSPATH_SEP}{cp}", core_jar.display()),
                "dev.lumlase.idea.LeaseEngineTestKt".into(),
            ],
        )?;
    }

    let raw_jar = out.join("idea-psi-mcp-classes.jar");
    let mut main_cmd = compiler_base;
    main_cmd.extend(kt_files(&plugin_dir.join("src/main/kotlin")));
    main_cmd.extend(["-d".into(), raw_jar.to_string_lossy().into_owned()]);
    run_step("plugin-compile", &main_cmd)?;

    let final_jar = out.join("idea-psi-mcp.jar");
    let resources_dir = plugin_dir.join("src/main/resources");
    package_plugin_jar(&raw_jar, &resources_dir, &final_jar)?;

    let dist_dir = plugin_dir.join("build/distributions");
    fs::create_dir_all(&dist_dir).map_err(|e| e.to_string())?;
    let zip_path = dist_dir.join(format!("idea-psi-mcp-{version}.zip"));
    let zip_file = File::create(&zip_path).map_err(|e| e.to_string())?;
    let mut zip = ZipWriter::new(zip_file);
    add_file_to_zip(&mut zip, "idea-psi-mcp/lib/idea-psi-mcp.jar", &final_jar)?;
    zip.finish().map_err(|e| e.to_string())?;

    let sha = sha256_file(&zip_path).map_err(|e| e.to_string())?;
    println!("Built plugin: {} (sha256: {})", zip_path.display(), sha);
    Ok(())
}

fn main() -> ExitCode {
    let mut plugin_dir = PathBuf::from("plugin");
    let mut sdk_dir: Option<PathBuf> = None;
    let mut idea_home: Option<PathBuf> = None;
    let mut mcp_plugin: Option<PathBuf> = None;
    let mut skip_tests = false;

    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--plugin-dir" => plugin_dir = PathBuf::from(args.next().unwrap_or_default()),
            "--sdk" => sdk_dir = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--idea-home" => idea_home = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--mcp-plugin" => mcp_plugin = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--skip-tests" => skip_tests = true,
            "-h" | "--help" => {
                println!(
                    "usage: idea-psi-build-plugin [--plugin-dir DIR] [--idea-home DIR] [--mcp-plugin DIR] [--sdk DIR] [--skip-tests]"
                );
                return ExitCode::SUCCESS;
            }
            other => {
                eprintln!("unknown argument: {other}");
                return ExitCode::from(2);
            }
        }
    }

    match run_build(
        &plugin_dir,
        sdk_dir.as_deref(),
        idea_home.as_deref(),
        mcp_plugin.as_deref(),
        skip_tests,
    ) {
        Ok(()) => ExitCode::SUCCESS,
        Err(err) => {
            eprintln!("error: {err}");
            ExitCode::from(1)
        }
    }
}
