//! Prepare a new task IDEA project without evaluating Gradle or changing dependencies (`binding_plan.py`).

use std::collections::{BTreeMap, BTreeSet};
use std::env;
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode};

use idea_psi_mcp_cli::{sha256_bytes, xml_escape};
use serde_json::{Value, json};

fn git(root: &Path, args: &[&str]) -> Result<String, String> {
    let out = Command::new("git")
        .arg("-C")
        .arg(root)
        .args(args)
        .output()
        .map_err(|e| format!("git failed: {e}"))?;
    if !out.status.success() {
        return Err(format!("git {} failed", args.join(" ")));
    }
    Ok(String::from_utf8_lossy(&out.stdout).trim().to_string())
}

fn git_bytes(root: &Path, args: &[&str]) -> Result<Vec<u8>, String> {
    let out = Command::new("git")
        .arg("-C")
        .arg(root)
        .args(args)
        .output()
        .map_err(|e| format!("git failed: {e}"))?;
    if !out.status.success() {
        return Err(format!("git {} failed", args.join(" ")));
    }
    Ok(out.stdout)
}

fn worktree(value: &Path) -> Result<PathBuf, String> {
    let root = fs::canonicalize(value).map_err(|e| e.to_string())?;
    let top = fs::canonicalize(git(&root, &["rev-parse", "--show-toplevel"])?)
        .map_err(|e| e.to_string())?;
    if top != root {
        return Err("EXACT_GIT_ROOT_REQUIRED".to_string());
    }
    if !root.join(".git").is_file() {
        return Err("ISOLATED_WORKTREE_REQUIRED".to_string());
    }
    let list_raw = git_bytes(&root, &["worktree", "list", "--porcelain", "-z"])?;
    let mut registered = Vec::new();
    for entry in list_raw.split(|&b| b == 0) {
        let s = String::from_utf8_lossy(entry);
        if let Some(rest) = s.strip_prefix("worktree ")
            && let Ok(canon) = fs::canonicalize(rest)
        {
            registered.push(canon);
        }
    }
    if !registered.contains(&root) {
        return Err("UNREGISTERED_WORKTREE".to_string());
    }
    Ok(root)
}

fn inside(root: &Path, value: &Path) -> Result<PathBuf, String> {
    let path = fs::canonicalize(root.join(value)).map_err(|_| "OUTSIDE_WORKTREE".to_string())?;
    if !path.starts_with(root) {
        return Err("OUTSIDE_WORKTREE".to_string());
    }
    Ok(path)
}

fn is_build_input(path: &Path) -> bool {
    let parts: Vec<&str> = path.iter().filter_map(|p| p.to_str()).collect();
    if parts
        .iter()
        .any(|p| matches!(*p, ".idea" | ".gradle" | "build" | "node_modules" | ".git"))
    {
        return false;
    }
    let name = path.file_name().and_then(|s| s.to_str()).unwrap_or("");
    let ext = path.extension().and_then(|s| s.to_str()).unwrap_or("");
    name.ends_with(".gradle")
        || name.ends_with(".gradle.kts")
        || name == "gradle.properties"
        || name == "gradlew"
        || name == "gradlew.bat"
        || ext == "lockfile"
        || (parts.contains(&"gradle") && matches!(ext, "toml" | "properties" | "jar"))
        || parts.contains(&"buildSrc")
        || parts.contains(&"build-logic")
}

fn plan(project_root: &Path, gradle_roots: &[String], probes: &[String]) -> Result<Value, String> {
    let root = worktree(project_root)?;
    if gradle_roots.is_empty() || probes.is_empty() {
        return Err("EXPLICIT_GRADLE_ROOTS_AND_PROBES_REQUIRED".to_string());
    }
    let mut build_set = BTreeSet::new();
    for val in gradle_roots {
        build_set.insert(inside(&root, Path::new(val))?);
    }
    let builds: Vec<PathBuf> = build_set.into_iter().collect();
    for path in &builds {
        if !path.join("settings.gradle").is_file() && !path.join("settings.gradle.kts").is_file() {
            return Err(format!("GRADLE_SETTINGS_REQUIRED: {}", path.display()));
        }
    }

    let mut probe_files = Vec::new();
    for val in probes {
        let p = inside(&root, Path::new(val))?;
        if !p.is_file() || !builds.iter().any(|b| p.starts_with(b)) {
            return Err("PROBE_OUTSIDE_GRADLE_ROOTS".to_string());
        }
        probe_files.push(p);
    }

    let mut ancestors = BTreeSet::new();
    ancestors.insert(root.clone());
    for b in &builds {
        let mut cur = b.as_path();
        while let Some(parent) = cur.parent() {
            if parent.starts_with(&root) {
                ancestors.insert(parent.to_path_buf());
                cur = parent;
            } else {
                break;
            }
        }
    }

    let relevant = |path: &Path| -> bool {
        if builds.iter().any(|b| path.starts_with(b)) {
            return true;
        }
        ancestors.iter().any(|anc| {
            path.parent() == Some(anc.as_path())
                || ["gradle", "buildSrc", "build-logic"]
                    .iter()
                    .any(|shared| path.starts_with(anc.join(shared)))
        })
    };

    let markers = [
        "includeBuild",
        "apply(",
        "apply from:",
        "apply from ",
        "user.home",
        "System.getenv",
        "environmentVariable",
    ];
    let mut inputs = BTreeMap::new();
    let mut review = Vec::new();
    let ls = git_bytes(
        &root,
        &[
            "ls-files",
            "--cached",
            "--others",
            "--exclude-standard",
            "-z",
        ],
    )?;
    for raw_name in ls.split(|&b| b == 0) {
        if raw_name.is_empty() {
            continue;
        }
        let name = String::from_utf8_lossy(raw_name).into_owned();
        let rel_path = Path::new(&name);
        if !is_build_input(rel_path) {
            continue;
        }
        let full = root.join(rel_path);
        if !relevant(&full) || !full.exists() {
            continue;
        }
        let canon = inside(&root, rel_path)?;
        if !canon.is_file() {
            continue;
        }
        let bytes = fs::read(&canon).map_err(|e| e.to_string())?;
        inputs.insert(name.clone(), sha256_bytes(&bytes));
        if name.ends_with(".gradle") || name.ends_with(".gradle.kts") {
            let text = String::from_utf8_lossy(&bytes);
            let found_markers: Vec<&str> = markers
                .iter()
                .copied()
                .filter(|m| text.contains(m))
                .collect();
            if !found_markers.is_empty() {
                review.push(json!({"file": name, "reasons": found_markers}));
            }
        }
    }

    let existing = root.join(".idea");
    let state = if review.is_empty() {
        "PREPARED_INPUTS"
    } else {
        "COMPOSITE_REVIEW_REQUIRED"
    };
    let head = git(&root, &["rev-parse", "HEAD"])?;
    let branch = git(&root, &["branch", "--show-current"])?;
    let existing_cfg = fs::symlink_metadata(&existing).is_ok();

    Ok(json!({
        "schemaVersion": 1,
        "projectRoot": root.to_string_lossy(),
        "gradleRoots": builds.iter().map(|p| p.to_string_lossy().into_owned()).collect::<Vec<_>>(),
        "probeFiles": probe_files.iter().map(|p| p.strip_prefix(&root).unwrap().to_string_lossy().into_owned()).collect::<Vec<_>>(),
        "gitIdentity": {"head": head, "branch": branch},
        "buildInputs": inputs,
        "dependencyReview": review,
        "state": state,
        "existingIdeaConfiguration": existing_cfg,
        "semanticReady": false,
        "limitations": [
            "Static preflight does not resolve the Gradle dependency graph.",
            "Plugin-provided builds, init scripts, environment and external dependencies require runtime review.",
            "First import and changed build inputs require selected-root sync before semantic acceptance."
        ]
    }))
}

fn compare(before: &Value, after: &Value) -> Result<Value, String> {
    if before.get("projectRoot") != after.get("projectRoot") {
        return Err("DIFFERENT_WORKTREES".to_string());
    }
    let b_inputs = before
        .get("buildInputs")
        .and_then(Value::as_object)
        .ok_or("invalid buildInputs")?;
    let a_inputs = after
        .get("buildInputs")
        .and_then(Value::as_object)
        .ok_or("invalid buildInputs")?;
    let mut keys: BTreeSet<&str> = b_inputs.keys().map(String::as_str).collect();
    keys.extend(a_inputs.keys().map(String::as_str));
    let changed: Vec<String> = keys
        .into_iter()
        .filter(|k| b_inputs.get(*k) != a_inputs.get(*k))
        .map(String::from)
        .collect();
    let roots_changed = before.get("gradleRoots") != after.get("gradleRoots");
    let sync_required = !changed.is_empty() || roots_changed;
    let reason = if !changed.is_empty() {
        "BUILD_INPUTS_CHANGED"
    } else if roots_changed {
        "GRADLE_ROOTS_CHANGED"
    } else {
        "NO_TRACKED_BUILD_INPUT_CHANGE"
    };
    Ok(json!({
        "gradleSyncRequired": sync_required,
        "changedBuildInputs": changed,
        "gitIdentityChanged": before.get("gitIdentity") != after.get("gitIdentity"),
        "semanticReady": false,
        "reason": reason,
        "externalInputsVerified": false,
    }))
}

fn prepare(manifest: &Value) -> Result<Value, String> {
    let root = worktree(Path::new(
        manifest["projectRoot"]
            .as_str()
            .ok_or("missing projectRoot")?,
    ))?;
    let gradle_roots: Vec<String> = manifest["gradleRoots"]
        .as_array()
        .ok_or("missing gradleRoots")?
        .iter()
        .filter_map(Value::as_str)
        .map(String::from)
        .collect();
    let probes: Vec<String> = manifest["probeFiles"]
        .as_array()
        .ok_or("missing probeFiles")?
        .iter()
        .filter_map(Value::as_str)
        .map(String::from)
        .collect();

    let fresh = plan(&root, &gradle_roots, &probes)?;
    if fresh != *manifest {
        return Err("INPUTS_CHANGED_REPLAN_REQUIRED".to_string());
    }
    let state = manifest["state"].as_str().unwrap_or("");
    if state != "PREPARED_INPUTS" {
        return Err(state.to_string());
    }
    let target = root.join(".idea");
    if fs::symlink_metadata(&target).is_ok() {
        return Err("EXISTING_IDEA_CONFIGURATION".to_string());
    }

    let mut gradle_xml = String::from(
        "<?xml version='1.0' encoding='utf-8'?>\n<project version=\"4\"><component name=\"GradleSettings\"><option name=\"linkedExternalProjectsSettings\">",
    );
    for val in &gradle_roots {
        let rel = Path::new(val)
            .strip_prefix(&root)
            .map_err(|e| e.to_string())?;
        let rel_str = rel.to_string_lossy().replace('\\', "/");
        let proj_dir = if rel_str == "." || rel_str.is_empty() {
            "$PROJECT_DIR$".to_string()
        } else {
            format!("$PROJECT_DIR$/{rel_str}")
        };
        gradle_xml.push_str(&format!(
            "<GradleProjectSettings><option name=\"externalProjectPath\" value=\"{}\" /></GradleProjectSettings>",
            xml_escape(&proj_dir)
        ));
    }
    gradle_xml.push_str("</option></component></project>");

    let workspace_xml = "<?xml version='1.0' encoding='utf-8'?>\n<project version=\"4\"><component name=\"AutoImportSettings\"><option name=\"autoReloadType\" value=\"NONE\" /></component></project>";

    fs::create_dir(&target).map_err(|e| e.to_string())?;
    fs::write(target.join("gradle.xml"), gradle_xml).map_err(|e| e.to_string())?;
    fs::write(target.join("workspace.xml"), workspace_xml).map_err(|e| e.to_string())?;
    fs::write(
        target.join("agent-binding.json"),
        format!("{}\n", serde_json::to_string_pretty(manifest).unwrap()),
    )
    .map_err(|e| e.to_string())?;

    Ok(json!({
        "projectRoot": root.to_string_lossy(),
        "prepared": true,
        "gradleRoots": manifest["gradleRoots"],
        "semanticReady": false,
    }))
}

fn execute_cli(
    root: &Path,
    gradle_roots: &[String],
    probes: &[String],
    baseline: Option<&Path>,
    output: Option<&Path>,
    do_prepare: bool,
) -> Result<(Value, String), String> {
    let mut result = plan(root, gradle_roots, probes)?;
    if let Some(out_path) = output
        && fs::symlink_metadata(out_path).is_ok()
    {
        return Err("OUTPUT_ALREADY_EXISTS".to_string());
    }
    if let Some(base_path) = baseline {
        let b_raw = fs::read_to_string(base_path).map_err(|e| e.to_string())?;
        let b_val: Value = serde_json::from_str(&b_raw).map_err(|e| e.to_string())?;
        result["comparison"] = compare(&b_val, &result)?;
    }
    if do_prepare {
        result["preparation"] = prepare(&result)?;
    }
    let payload = format!("{}\n", serde_json::to_string_pretty(&result).unwrap());
    if let Some(out_path) = output {
        let mut f = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(out_path)
            .map_err(|e| e.to_string())?;
        f.write_all(payload.as_bytes()).map_err(|e| e.to_string())?;
    }
    Ok((result, payload))
}

fn main() -> ExitCode {
    let mut project_root: Option<PathBuf> = None;
    let mut gradle_roots = Vec::new();
    let mut probes = Vec::new();
    let mut baseline: Option<PathBuf> = None;
    let mut output: Option<PathBuf> = None;
    let mut do_prepare = false;

    let mut args = env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--project-root" => project_root = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--gradle-root" => gradle_roots.push(args.next().unwrap_or_default()),
            "--probe" => probes.push(args.next().unwrap_or_default()),
            "--baseline" => baseline = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--output" => output = Some(PathBuf::from(args.next().unwrap_or_default())),
            "--prepare" => do_prepare = true,
            "-h" | "--help" => {
                println!(
                    "usage: idea-psi-binding-plan --project-root DIR --gradle-root DIR --probe FILE [--baseline FILE] [--output FILE] [--prepare]"
                );
                return ExitCode::SUCCESS;
            }
            other => {
                eprintln!("unknown argument: {other}");
                return ExitCode::from(2);
            }
        }
    }

    let Some(root) = project_root else {
        eprintln!("--project-root is required");
        return ExitCode::from(2);
    };

    match execute_cli(
        &root,
        &gradle_roots,
        &probes,
        baseline.as_deref(),
        output.as_deref(),
        do_prepare,
    ) {
        Ok((res, payload)) => {
            print!("{payload}");
            if res.get("state").and_then(Value::as_str) == Some("COMPOSITE_REVIEW_REQUIRED") {
                ExitCode::from(2)
            } else {
                ExitCode::SUCCESS
            }
        }
        Err(err) => {
            println!("{}", json!({"state": "BLOCKED", "reason": err}));
            ExitCode::from(2)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    fn git_run(dir: &Path, args: &[&str]) {
        assert!(
            Command::new("git")
                .arg("-C")
                .arg(dir)
                .args(args)
                .status()
                .unwrap()
                .success()
        );
    }

    fn setup_fixture() -> (TempDir, PathBuf, PathBuf) {
        let tmp = TempDir::new().unwrap();
        let repo = tmp.path().join("main");
        fs::create_dir_all(repo.join("service")).unwrap();
        git_run(&repo, &["init", "-q"]);
        git_run(&repo, &["config", "user.email", "fixture@example.invalid"]);
        git_run(&repo, &["config", "user.name", "fixture"]);
        fs::write(
            repo.join("service/settings.gradle.kts"),
            "rootProject.name = \"service\"\n",
        )
        .unwrap();
        fs::write(repo.join("service/build.gradle.kts"), "plugins { java }\n").unwrap();
        fs::write(repo.join("service/Main.java"), "class Main {}\n").unwrap();
        git_run(&repo, &["add", "."]);
        git_run(&repo, &["commit", "-qm", "fixture"]);

        let wt = tmp.path().join("task");
        git_run(
            &repo,
            &["worktree", "add", "--detach", &wt.to_string_lossy(), "HEAD"],
        );
        (tmp, repo, wt)
    }

    #[test]
    fn binding_plan_and_prepare_match_python_contract() {
        let (_tmp, _repo, wt) = setup_fixture();
        let wt_canon = fs::canonicalize(&wt).unwrap();

        let p = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(p["projectRoot"], wt_canon.to_string_lossy().as_ref());
        assert_eq!(
            p["gradleRoots"],
            json!([wt_canon.join("service").to_string_lossy()])
        );
        assert_eq!(p["state"], "PREPARED_INPUTS");

        // Code edit does not trigger gradleSyncRequired
        fs::write(wt.join("service/Main.java"), "class Main { int x; }").unwrap();
        let p2 = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(compare(&p, &p2).unwrap()["gradleSyncRequired"], false);

        // Branch rename without build input change does not trigger sync
        git_run(&wt, &["switch", "-c", "task-renamed"]);
        let p_branch = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        let branch_cmp = compare(&p2, &p_branch).unwrap();
        assert_eq!(branch_cmp["gitIdentityChanged"], true);
        assert_eq!(branch_cmp["gradleSyncRequired"], false);

        // Unselected service changes do not sync
        let other = wt.join("other-service");
        fs::create_dir_all(&other).unwrap();
        fs::write(
            other.join("settings.gradle.kts"),
            "rootProject.name = \"other\"",
        )
        .unwrap();
        let before_unselected =
            plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        fs::write(other.join("build.gradle.kts"), "plugins { java }").unwrap();
        let after_unselected =
            plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(
            compare(&before_unselected, &after_unselected).unwrap()["gradleSyncRequired"],
            false
        );

        // Root selection change explains sync
        let mut altered = p2.clone();
        altered["gradleRoots"] = json!([wt.to_string_lossy()]);
        let root_cmp = compare(&p2, &altered).unwrap();
        assert_eq!(root_cmp["gradleSyncRequired"], true);
        assert_eq!(root_cmp["reason"], "GRADLE_ROOTS_CHANGED");

        // Shared buildSrc change requires sync
        fs::create_dir_all(wt.join("buildSrc")).unwrap();
        let before_bs = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        fs::write(wt.join("buildSrc/conventions.kt"), "val changed = 1").unwrap();
        let after_bs = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(
            compare(&before_bs, &after_bs).unwrap()["gradleSyncRequired"],
            true
        );

        // Build input change & deletion require sync
        fs::write(
            wt.join("service/build.gradle.kts"),
            "plugins { java }; version = \"2\"",
        )
        .unwrap();
        let p_edited = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(
            compare(&after_bs, &p_edited).unwrap()["gradleSyncRequired"],
            true
        );
        fs::remove_file(wt.join("service/build.gradle.kts")).unwrap();
        let p_deleted = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(
            compare(&p_edited, &p_deleted).unwrap()["gradleSyncRequired"],
            true
        );

        // Prepare writes .idea with exact roots and autoReloadType=NONE
        prepare(&p_deleted).unwrap();
        let gradle_xml = fs::read_to_string(wt.join(".idea/gradle.xml")).unwrap();
        assert!(gradle_xml.contains("value=\"$PROJECT_DIR$/service\""));
        assert!(
            gradle_xml.contains(
                "<option name=\"linkedExternalProjectsSettings\"><GradleProjectSettings>"
            )
        );
        let workspace_xml = fs::read_to_string(wt.join(".idea/workspace.xml")).unwrap();
        assert!(workspace_xml.contains("name=\"autoReloadType\" value=\"NONE\""));
        assert!(wt.join(".idea/agent-binding.json").is_file());

        // Second prepare rejects EXISTING_IDEA_CONFIGURATION
        let p3 = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(prepare(&p3).unwrap_err(), "EXISTING_IDEA_CONFIGURATION");
    }

    #[test]
    fn binding_plan_guards_reject_main_escape_probe_composite_and_existing_idea() {
        let (_tmp, repo, wt) = setup_fixture();

        // Main checkout rejected
        assert_eq!(
            plan(&repo, &["service".into()], &["service/Main.java".into()]).unwrap_err(),
            "ISOLATED_WORKTREE_REQUIRED"
        );

        // Symlink outside worktree rejected
        #[cfg(unix)]
        {
            std::os::unix::fs::symlink(repo.join("service"), wt.join("escape")).unwrap();
            assert_eq!(
                plan(&wt, &["escape".into()], &["service/Main.java".into()]).unwrap_err(),
                "OUTSIDE_WORKTREE"
            );
            fs::remove_file(wt.join("escape")).unwrap();
        }

        // Probe outside selected gradle roots rejected
        fs::write(wt.join("other.java"), "class Other {}").unwrap();
        assert_eq!(
            plan(&wt, &["service".into()], &["other.java".into()]).unwrap_err(),
            "PROBE_OUTSIDE_GRADLE_ROOTS"
        );

        // Composite cannot be declared safe by text scanning
        fs::write(
            wt.join("service/settings.gradle.kts"),
            "val sibling = file(\"../../main/service\")\nincludeBuild(sibling)",
        )
        .unwrap();
        let comp = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(comp["state"], "COMPOSITE_REVIEW_REQUIRED");
        assert!(!comp["dependencyReview"].as_array().unwrap().is_empty());
        assert_eq!(prepare(&comp).unwrap_err(), "COMPOSITE_REVIEW_REQUIRED");
        assert!(!wt.join(".idea").exists());

        // Existing .idea configuration preserved
        fs::write(
            wt.join("service/settings.gradle.kts"),
            "rootProject.name = \"service\"\n",
        )
        .unwrap();
        fs::create_dir_all(wt.join(".idea")).unwrap();
        fs::write(wt.join(".idea/workspace.xml"), "owned by another session").unwrap();
        let clean = plan(&wt, &["service".into()], &["service/Main.java".into()]).unwrap();
        assert_eq!(prepare(&clean).unwrap_err(), "EXISTING_IDEA_CONFIGURATION");
        assert_eq!(
            fs::read_to_string(wt.join(".idea/workspace.xml")).unwrap(),
            "owned by another session"
        );
    }

    #[test]
    fn existing_output_cli_flag_does_not_prepare_project() {
        let (_tmp, _repo, wt) = setup_fixture();
        let output = wt.join("evidence.json");
        fs::write(&output, "preserve").unwrap();

        let err = execute_cli(
            &wt,
            &["service".into()],
            &["service/Main.java".into()],
            None,
            Some(&output),
            true,
        )
        .unwrap_err();
        assert_eq!(err, "OUTPUT_ALREADY_EXISTS");
        assert!(!wt.join(".idea").exists());
        assert_eq!(fs::read_to_string(&output).unwrap(), "preserve");
    }
}
