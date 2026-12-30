---
name: idea-psi-mcp
description: Use when coding tasks need IntelliJ IDEA MCP for structured search, read, patch, symbol refactoring, read-only PSI queries, shadow diagnostics, exact worktree leases, or PostgreSQL database operations
metadata:
  author: Lumlase Contributors
  tags: [intellij, idea, mcp, tooling, engineering]
---

# IDEA-PSI-MCP — IDEA-First Code & Database Operations

## Purpose

Use IntelliJ IDEA's structured MCP endpoints (`idea` + `idea_control`) for exact Git worktree lease binding, code search/read/patch, symbol refactoring, read-only PSI exploration, zero-disk shadow diagnostics, and PostgreSQL operations.

## Prerequisites

- Confirm the exact Git repository or registered worktree path, and read the nearest `AGENTS.md` and [Tool Contract](references/tool-contract.md).
- Discover live tool schemas from `idea` (`http://127.0.0.1:64342/stream`) and `idea_control` (`http://127.0.0.1:64344/mcp`) via your client's ToolSearch / MCP discovery mechanism before constructing payloads.

Prefer IDEA native structured tools for reading, searching, editing, and semantic checks on project source code. Native file reads at startup are only for workspace rules, this Skill, and parameter contracts; start code exploration with IDEA tools rather than reading files natively first and repeating the call through IDEA.

## PostgreSQL Operations

Prefer IDEA database tools for PostgreSQL inspection and authorized modifications; read [PostgreSQL Contract](references/postgresql.md) first. Bind database calls to an already-open project that owns the target datasource without changing your code worktree binding, waiting on code indexing, or opening an aggregate workspace root.

## Client Tool Discovery

Tools not shown on the first screen are not necessarily missing. Use your client's MCP discovery/search mechanism first (e.g., ToolSearch in Claude Code, `mcp` search/describe in Pi, `read xd://` in OMP, or MCP discover/invoke in MiniMax Code) to fetch exact schemas before calling or falling back.

## Parameter Verification Before Every Call

IDEA MCP tool parameter names are not uniform across tools. Always inspect the live schema instead of guessing parameter names from other MCP servers.

| Tool | Required / Key Parameter | Common Pitfalls |
| --- | --- | --- |
| `search_text` | `q`, file scope via `paths: ["relative/path"]` | Do not use `query`, `file_path`, `file` |
| `read_file` | `file_path` | Do not use `file`, `path`, `filePath` |
| `apply_patch` | `input` (Begin/End Patch format) | Do not use `patch` unless live schema declares an alias |
| `get_file_problems` | `filePath` | Do not use `file_path` |

Client tool prefixes (e.g. `idea.`, `mcp__idea__`) do not change argument contracts. Always pass exact `projectPath`, and keep JSON arrays as arrays (never stringified JSON).
On `Missing key` / `Invalid arguments`, fix arguments against the live schema once; do not treat argument validation failures as indexing or connection errors. If a write times out or disconnects, read back the file and check `git diff` before taking any further action — never blindly replay writes.

## Lightweight Control Plane (`idea_control`) & Read-Only Semantic Tools

When `idea_control` (`http://127.0.0.1:64344/mcp`, protocol revision 2) is available, inspect `health` first to confirm runtime plugin version and capabilities:

- **Lease-free read-only PSI queries (`0.1.44–0.1.54+`)**: Call `file_outline_readonly`, `file_outline_many`, `symbol_search_readonly`, `symbol_context_readonly`, `call_hierarchy_readonly` (`incoming`/`outgoing`/`both`), `type_hierarchy_readonly`, and `symbol_body_readonly` directly on already-open projects without acquiring a lease or blocking slots. Supports `symbolName` (including `Enclosing.member`), directory scoping (`pathPrefix` + `excludeTests`), Gzip + `X-Agent-Idea-Compact: 1`, JSON-RPC 2.0 Batch (1–16 concurrent read-only calls), and `SingleFlight` deduplication. See [Semantic Queries & Debugging](references/semantic-and-debugging.md).
- **Zero-disk Shadow PSI & Physical PSI diagnostics (`0.1.42–0.1.54+`)**: For unopened linked worktrees or overlay mounts, use `shadow_diagnostics` / `shadow_diagnostics_many` to run in-memory PSI diagnostics against an already-open base project classpath (`physicalFileModified=false`, never writes to disk). On an already-open exact project with `0.1.54+`, omit `content` (`--physical`) to run zero-transfer `OPEN_PROJECT_PSI`. See [Background Diagnostics & Shadow PSI](references/background-diagnostics.md).
- **On-demand file leases (`0.1.34+`)**: Start with `project_acquire(accessMode="files")` for text read/search/CAS replace without opening or indexing the project; upgrade to semantic mode (`project_require_semantic`) only when symbol analysis, refactoring, or full diagnostics are needed. See [On-Demand Projects](references/on-demand-projects.md).
- **Rust CLI (`idea-psi-*`)**: From any terminal or agent shell, use `idea-psi-query` (`outline`/`symbol`/`search`/`calls`/`types`/`body`/`health`), `idea-psi-shadow` (`--git-diff`, `--physical`), `idea-psi-discover`, `idea-psi-database-discover`, `idea-psi-binding-plan`, and `idea-psi-regression`.

## Execution Workflow

1. Read [Tool Contract](references/tool-contract.md) before your first call. For Gradle worktrees, run [Gradle Binding Precheck](references/gradle-binding.md) before initial open or build-file changes.
2. **Pass both `projectRoot` (exact target Git worktree) and `projectPath` (currently open control project from live project list)** on native `agent_idea_project_acquire`. Never hardcode a parent monorepo root as `projectRoot`.
3. Save and reuse the returned `leaseId`. Poll readiness with `agent_idea_project_status` — never repeat `acquire` to poll. When the target project is not open in IDEA, keep `files` mode and respect window protection (`EXISTING_PROJECTS_ONLY`) rather than forcing new IDE windows open.
4. `fileReadReady=true` authorizes reading and editing; only `semanticReady=true` with `complete=true` per probe proves full semantic diagnostics. Never claim empty diagnostic lists mean "clean" if `notAnalyzedReason`, `timedOut`, missing probes, or truncation are present.
5. Follow [Edit Routing](references/edit-routing.md): use IDEA `apply_patch` for small exact edits, `rename_refactoring` for symbol renames, and `create_new_file` only when the exact target root is open as its own project.
6. Release your own `leaseId` when done. Never close someone else's project, raise IDEA memory limits, or delete source files/worktrees.

## IDEA 2026.3 Native Tools

See [IDEA 263 Native Tools](references/idea263-native-tools.md) for verified contracts on `get_changelists` / `move_changes_to_changelist` (grouping only, not isolation), `optimize_imports` (write operation taking `files` array), MCP diagnostics UI, and configurable ports (`McpServerSettings.mcpServerPort`).

## Tool & Verification Boundaries

- **Files & text**: `read_file`, `apply_patch`, `create_new_file`, `search_file`, `search_text`, `search_regex` (native) or `file_read`, `file_read_many`, `file_search`, `file_search_many`, `file_replace` (`idea_control`).
- **Semantic**: `search_symbol`, `get_symbol_info`, `analyze_calls`, `rename_refactoring`, `agent_idea_symbol_context`, `agent_idea_change_impact`, plus the lease-free `*_readonly` control family.
- **Diagnostics & structure**: `get_file_problems`, `lint_files`, `reformat_file`, `optimize_imports`, `get_project_modules`, `get_project_dependencies`, `shadow_diagnostics`.
- **Out of scope**: Git operations, SSH, long-running shell tasks, and full CI/build verification remain on your native terminal / build pipeline.

### Example

```json
{
  "tool": "agent_idea_project_acquire",
  "arguments": {
    "projectRoot": "/workspace/worktrees/feature-auth",
    "projectPath": "/workspace/repos/auth-service",
    "ownerId": "task-feature-auth",
    "probeFiles": ["build.gradle.kts"]
  }
}
```

## Troubleshooting

- **`Missing key` / `Invalid arguments`**: Re-read the live tool schema and fix mismatched field names (`file_path` vs `filePath`, `q` vs `query`, array vs string) at most once; fall back on a second consecutive schema error rather than bypassing via `execute_tool`.
- **`QUEUED` or `BACKGROUND_PROJECT_NOT_OPEN` / `SEMANTIC_UNAVAILABLE`**: Keep the same lease (do not release/re-acquire in a loop). Use `shadow_diagnostics` for unopened worktrees, or fall back to text checks and explicitly record that full semantic diagnostics were not run.
- **Timeout or disconnect on write/rename/format**: Read back the file and inspect `git diff` before retrying; never blindly replay mutating calls.

## Detailed References

- [On-Demand Projects & Control Plane Protocol](references/on-demand-projects.md)
- [Background Diagnostics, Window Protection & Shadow PSI](references/background-diagnostics.md)
- [Semantic Queries, Call/Type Hierarchies & Debugging](references/semantic-and-debugging.md)
- [Structured Tool Contract & Parameter Reference](references/tool-contract.md)
- [Edit Routing (IDEA vs Fast Apply / Native Edit)](references/edit-routing.md)
- [Gradle Exact Binding & Sync Precheck](references/gradle-binding.md)
- [IDEA 2026.3 Native Tools](references/idea263-native-tools.md)
- [Project Lifecycle & Safety Guards](references/project-lifecycle.md)
- [PostgreSQL Operations Contract](references/postgresql.md)
- [Multi-Client Verification Checklist](references/client-verification.md)
