# Gradle Exact Binding & Sync Precheck

Applies to Gradle-based repositories. The Git worktree root is the project identity; the directory containing `settings.gradle(.kts)` is the Gradle import root (they may differ). Never import an entire multi-repo parent directory or unrelated sibling services by default.

## Precheck Before First Open

Run the local precheck CLI without invoking Gradle:

```bash
idea-psi-binding-plan \
  --project-root /workspace/worktrees/feature-a \
  --gradle-root service \
  --probe service/src/main/java/example/Example.java \
  --output /tmp/binding-plan.json
```

- `--gradle-root` and `--probe` are repeatable; select only the roots your task actually touches.
- For a brand-new, unopened worktree with no `.idea/` directory, add `--prepare` to generate a minimal `.idea/gradle.xml` with `autoReloadType=NONE`. Never overwrite an existing `.idea` configuration on an active project.
- Always pass the exact Git worktree root as `projectRoot` on `project_acquire`, not a nested Gradle submodule.
- When `idea-psi-mcp` creates a temporary Java source-root scaffold, it records ownership in `.idea/agent-scaffold.json`. Once Gradle imports and takes over the exact same source root, duplicate scaffold roots are removed automatically while preserving human-configured roots.

## Detecting When Gradle Sync Is Actually Needed

Compare against a previous snapshot with `--baseline /path/to/previous.json`:
- Plain source edits or branch name changes do **not** require a Gradle sync.
- Changes to selected roots, `build.gradle(.kts)`, `settings.gradle(.kts)`, wrapper properties, version catalogs, lockfiles, or shared build logic require syncing only the affected root (never "Reload All Gradle Projects" on an aggregate root).
- If `includeBuild`, external `apply from`, or environment-dependent build inputs are detected, `idea-psi-binding-plan` returns `COMPOSITE_REVIEW_REQUIRED` (exit code 2) and refuses automatic `--prepare` so cross-repo composite builds are reviewed explicitly.
