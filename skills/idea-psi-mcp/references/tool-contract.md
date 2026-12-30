# Structured Tool Contract & Parameter Reference

By default `AgentIdeaExposure` exposes 32 high-frequency tools directly on `idea` (`64342/stream`), while `idea_control` (`64344/mcp`) exposes 23 lightweight control, file-lease, read-only PSI, and shadow diagnostic tools. Always verify live schemas from `tools/list` on new sessions.

## Native `idea` Parameter Quick Reference

Always pass exact `projectPath` alongside these parameters:

| Tool | Required & Key Parameters |
| --- | --- |
| `agent_idea_project_acquire` | `projectRoot`, `ownerId`, `probeFiles` (array), plus open control `projectPath` |
| `agent_idea_project_status` / `release` | `leaseId` (value returned by `acquire`, never substitute `ownerId`) |
| `search_text` / `search_symbol` | `q`; optional `paths` (array) |
| `read_file` | `file_path` |
| `create_new_file` | `pathInProject` (relative to `projectPath`), `text`, `overwrite=false` — **only when exact target root is open** |
| `apply_patch` | `input` (complete `*** Begin Patch` ... `*** End Patch` text) |
| `get_file_problems` | `filePath`, `errorsOnly=false` |
| `lint_files` | `files` (array), `min_severity="warning"` |
| `optimize_imports` | `files` (array of project-relative paths) |

### Critical Pitfalls

1. **`search_text` is literal, not regex**: Passing `foo|bar|baz` searches for the literal string `"foo|bar|baz"` and returns empty — which looks identical to "no callers found". Use `search_regex` for alternation and `search_symbol` for semantic lookups.
2. **Unopened target worktree paths**: When using another open project as the control `projectPath` while holding a file lease for an unopened worktree, native `read_file` and `apply_patch` do **not** rebase relative paths onto `projectRoot`. Use absolute paths inside your bound worktree (or use `idea_control` `file_read`/`file_replace` with `leaseId`).
3. **`create_new_file` project boundary**: `pathInProject` is always resolved relative to `projectPath`, never `projectRoot`. Only call `create_new_file` when `projectPath` equals your exact target worktree root; otherwise use your client's native file write with an absolute path and read it back.
4. **Structured patch format (`apply_patch`)**:

```json
{
  "projectPath": "/workspace/repos/demo-service",
  "input": "*** Begin Patch\n*** Update File: src/Example.java\n@@\n-    return \"old\";\n+    return \"new\";\n*** End Patch\n"
}
```

5. **Router array syntax (`execute_tool`)**: Keep multi-element JSON arrays inside a single quoted token so the command parser does not split on spaces:

```json
{
  "projectPath": "/workspace/repos/demo-service",
  "command": "optimize_imports --files '[\"src/A.java\",\"src/B.java\"]'"
}
```

6. **Diagnostic completeness**: `lint_files` may omit clean files. Always check per-probe `diagnostics` in `agent_idea_project_status` (`complete=true`, `notAnalyzedReason=null`, zero `ERROR`) before claiming diagnostics passed. `semanticReady=true` proves analysis completed, not that there are zero errors.

## Control Plane (`idea_control`, 23 Tools)

1. **Lifecycle & file-lease tools (14)**: `health`, `capabilities`, `projects`, `project_acquire`, `project_status`, `project_require_semantic`, `project_update_scope`, `project_release`, `project_analysis_configure`, `file_read`, `file_read_many`, `file_search`, `file_search_many`, `file_replace`.
2. **Lease-free read-only PSI & shadow tools (9)**: `shadow_diagnostics`, `shadow_diagnostics_many`, `symbol_context_readonly`, `file_outline_readonly`, `file_outline_many`, `symbol_search_readonly`, `call_hierarchy_readonly`, `type_hierarchy_readonly`, `symbol_body_readonly`.

## Rust CLI Quick Reference

- `idea-psi-query <outline|symbol|search|calls|types|body|health>`: Direct control-plane queries with `--symbol`, `--path-prefix`, `--exclude-tests`, `--shadow`, and multi-target `body --target <file>:<sym|line:col>...` (uses JSON-RPC Batch on `0.1.52+`).
- `idea-psi-shadow`: Zero-disk concurrent PSI checks for single files, `--git-diff`, or open physical files (`--physical`).
- `idea-psi-regression [--pretty]`: 18-check read-only end-to-end health & protocol gate.
- `idea-psi-discover` / `idea-psi-database-discover` / `idea-psi-binding-plan`: Project capacity discovery, credential-safe DB discovery, and Gradle binding precheck.
- `idea-psi-setup`: One-command MCP + Skill installer across AI coding CLIs.
