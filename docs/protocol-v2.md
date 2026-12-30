# IDEA-PSI-MCP Control Plane Protocol (v2)

Endpoint: `http://127.0.0.1:64344/mcp` (configurable via `-Didea.psi.mcp.control.port=<port>` / `IDEA_PSI_MCP_CONTROL_PORT`, `0` disables; legacy `-Dagent.idea.control.port` also supported).

## Transport Enhancements

1. **Streamable HTTP JSON-RPC 2.0**: Standard `initialize`, `ping`, `tools/list`, `tools/call` methods.
2. **Gzip Compression**: Send `Accept-Encoding: gzip` to compress large PSI/outline/diagnostic payloads.
3. **Compact Mode (`0.1.53+`)**: Send `X-Agent-Idea-Compact: 1` to receive `structuredContent` without the duplicated stringified `content[0].text` payload (~50% smaller responses).
4. **JSON-RPC 2.0 Batch (`0.1.52+`)**: Send an array of 1–16 JSON-RPC requests in one HTTP POST. When 2+ items are all read-only control tools, the server executes them concurrently on a 4-thread pool and returns a single Gzip-compressed batch response.
5. **SingleFlight Deduplication (`0.1.51+`)**: Concurrent cache misses on the same PSI/shadow key coalesce into a single execution (`coalescedHits` reported in `health()`).

## Tool Inventory (23 Tools)

### Lifecycle, Discovery & File-Lease Tools (14)
- `health` — Runtime metrics (plugin version, heap, leases, caches, `openProjects`, `projectOpeningPolicy`, `transport` counters). Never renews leases.
- `capabilities` — Native `DIRECT`/`ROUTER` tool inventory; `q` literal filter or exact `toolName` full JSON `inputSchema`.
- `projects` — Live open projects, indexing state, active/expired lease counts, close blockers.
- `project_acquire` — Acquire `"files"` (default, zero IDE window/index cost) or `"semantic"` lease for an exact Git worktree root.
- `project_status` — Poll lease state, queue reason, readiness, and renew TTL.
- `project_require_semantic` — Upgrade an existing file lease to semantic mode (respects `EXISTING_PROJECTS_ONLY` window protection).
- `project_update_scope` — Append probe files (up to 32) to an existing lease.
- `project_release` — Release an owned lease.
- `project_analysis_configure` — Preview (`preview=true`) or apply module load/unload & generated-dir exclusion optimization.
- `file_read` / `file_read_many` — UTF-8 read with whole-file `sha256` and optional 1-based `startLine`/`endLine`.
- `file_search` / `file_search_many` — Single-pass literal line search across declared lease files.
- `file_replace` — CAS (`expectedSha256`) unique-match replacement with unsaved-document and symlink protection.

### Lease-Free Read-Only PSI & Shadow Diagnostics Tools (9)
- `shadow_diagnostics` / `shadow_diagnostics_many` — In-memory non-physical PSI diagnostics (`physicalFileModified=false`, up to 8 files); on `0.1.54+` omitting `content` on an open physical file uses zero-transfer `OPEN_PROJECT_PSI`.
- `file_outline_readonly` / `file_outline_many` — PSI class/method/field outline tree (parallelized for 2–8 files, supports shadow `content`).
- `symbol_search_readonly` — Fast symbol search with `pathPrefix` directory `GlobalSearchScope` and `timeoutMs` cancellation guard.
- `symbol_context_readonly` — Declaration, direct PSI references, implementations, and related tests (`symbolName`, `pathPrefix`, `excludeTests`).
- `call_hierarchy_readonly` — 1–3 level `incoming`/`outgoing`/`both` call hierarchy (`symbolName`, `pathPrefix`, `excludeTests`).
- `type_hierarchy_readonly` — 1–3 level `supertypes`/`subtypes`/`both` type hierarchy (`symbolName`, `pathPrefix`, `excludeTests`).
- `symbol_body_readonly` — Exact source block & doc-comment extraction by `(line, column)` or `symbolName` (`Enclosing.member`).
