# IDEA-PSI-MCP — Native Pi Extension

Zero-dependency, self-contained Pi Extension bundling high-level IntelliJ IDEA semantic navigation, shadow/physical PSI diagnostics, and read-only-safe PostgreSQL tools.

## Features

- **Single-roundtrip startup warmup**: Probes `health`, `projects`, and `tools/list` in one JSON-RPC 2.0 Batch with `Accept-Encoding: gzip` + `X-Agent-Idea-Compact: 1`.
- **9 Semantic & Diagnostic Tools**: `idea_file_outline`, `idea_symbol_body` (1–8 batch), `idea_symbol_context`, `idea_change_impact` (auto context-budget summarization), `idea_type_hierarchy`, `idea_search_symbol`, `idea_shadow_check` (in-memory Shadow PSI + `0.1.54+` zero-transfer Physical PSI), `idea_optimize_imports`, `idea_control_capabilities`.
- **6 Safe PostgreSQL Tools**: `idea_db_connections`, `idea_db_schemas`, `idea_db_objects` (full-list `nameFilter` before 24 KiB truncation), `idea_db_describe` (1–8 concurrent batch), `idea_db_query` (read-only default, permanent production write block, interactive `ctx.ui.confirm` prompt on non-prod writes), `idea_db_fetch_page`.
- **Prompt-cache friendly**: Contributes guidance via Pi's `before_agent_start` `promptGuidelines` without invalidating leading system prompts.
- **`/idea-status` command**: Inspect live plugin version, workspace binding mode, and registered tools in TUI.

## Installation

**Automatic (via `idea-psi-setup`)**:

```bash
idea-psi-setup install --clients pi
```

**Manual**:

```bash
cp -r extras/pi-extension ~/.pi/agent/extensions/idea-psi-mcp
# Or test directly without installing:
pi -e ./extras/pi-extension/index.ts
```

## Environment Variables

- `IDEA_PSI_MCP_CONTROL_URL` (default `http://127.0.0.1:64344/mcp`; also accepts legacy `AGENT_IDEA_CONTROL_URL`)
- `IDEA_PSI_MCP_NATIVE_URL` (default `http://127.0.0.1:64342/stream`; also accepts legacy `AGENT_IDEA_NATIVE_URL`)
- `AGENT_IDEA_PROTECTED_DBS` (optional comma-separated extra database/schema names permanently blocked from SQL writes)
- `AGENT_IDEA_WORKTREE_RESOLVER` (optional external CLI for custom overlay/worktree base-repo resolution)
