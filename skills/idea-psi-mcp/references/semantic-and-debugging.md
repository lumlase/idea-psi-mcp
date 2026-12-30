# Semantic Queries, Call/Type Hierarchies & Debugging

Applies to `idea-psi-mcp` `0.1.37–0.1.54+` (protocol revision 2). Always check `health()` and live `tools/list` on new sessions.

## Hybrid Tool Exposure & Capability Discovery

`AgentIdeaExposure` keeps JetBrains' `VIA_ROUTER` security posture while promoting 32 high-frequency file, search, semantic, diagnostic, database, and lease tools to `DIRECT` exposure; low-frequency tools (such as debugger actions) remain accessible via `execute_tool`.

- `capabilities()` lists available tools grouped into `DIRECT` and `ROUTER` without opening projects or renewing leases.
- `capabilities(q="debug")` filters tool names case-insensitively (`q` length 1–80, mutually exclusive with `toolName`).
- `capabilities(toolName="xdebug_set_breakpoints")` returns the complete native JSON `inputSchema` (including nested required fields and `additionalProperties`).

## Lease-Free Read-Only Semantic Family (`idea_control` `0.1.44–0.1.54+`)

For read-only code navigation on already-open projects, prefer these lease-free control-plane tools (backed by `SingleFlight` deduplication and 30s caches):

| Control Tool | Since | Key Capabilities & Parameters | Rust CLI Equivalent |
| --- | --- | --- | --- |
| `symbol_context_readonly` | `0.1.44+` | Declaration, direct PSI references, implementations, affected files; `0.1.52+` `symbolName`; `0.1.53+` `pathPrefix`, `excludeTests` | `idea-psi-query symbol` |
| `file_outline_readonly` / `file_outline_many` | `0.1.45+` / `0.1.49+` | Class/method/field outline tree (supports shadow `content`); `many` parallelizes 1–8 files | `idea-psi-query outline` |
| `symbol_search_readonly` | `0.1.46+` | Fast project symbol search; `0.1.53+` directory-scoped `GlobalSearchScope` + `timeoutMs` (100–10000) | `idea-psi-query search` |
| `call_hierarchy_readonly` | `0.1.47+` | 1–3 level PSI call tree; `incoming`/`outgoing`/`both`; `0.1.52+` `symbolName`; `0.1.54+` `pathPrefix`, `excludeTests` | `idea-psi-query calls` |
| `type_hierarchy_readonly` | `0.1.50+` | 1–3 level `supertypes`/`subtypes`/`both`; `0.1.52+` `symbolName`; `0.1.54+` `pathPrefix`, `excludeTests` | `idea-psi-query types` |
| `symbol_body_readonly` | `0.1.51+` | Extract exact declaration source + doc comments by `(line, column)` or `symbolName` (`Enclosing.member`, with ambiguity list) | `idea-psi-query body` |

- `scopeMode` reports `PROJECT`, `DIRECTORY_SCOPED`, or `PREFIX_EMPTY`. Directory scoping narrows read-only exploration and does not replace full repository builds.
- `idea-psi-query` automatically omits newer optional arguments when talking to older plugins (`<0.1.54`) to avoid `UNKNOWN_ARGUMENT`.

## Native Lease-Bound Semantic Queries (`0.1.37+`)

- `agent_idea_symbol_context` and `agent_idea_change_impact` require an active semantic lease, exact `projectPath`, declared `file_path`, and 1-based UTF-16 `(line, column)`.
- Concurrency cap: max 2 concurrent semantic queries (`SEMANTIC_QUERY_BUSY` if full), max 100 deduplicated results (`maxResults` 1–100), max 10s budget (`timeoutMs` 100–10000).
- Always inspect `ok`, `complete`, `truncated`, `reason`, and `sourceDocumentStamp`. Truncated or timed-out queries must not be treated as complete impact sets. Package targets return `UNSUPPORTED_SYMBOL_TARGET` rather than pretending zero references exist.

## Safe Refactoring & Official Debugger Tools

- Always run `rename_refactoring` with `preview=true` first; verify exact `pathInProject`, `symbolName`, position, and affected files before applying.
- For JetBrains' official `xdebug_*` debugger tools via `execute_tool`:
  1. Fetch exact schema via `capabilities(toolName=...)`.
  2. Pass JSON arrays/objects as a single quoted token in router commands.
  3. Record your own `breakpointId` and `sessionId`; never clear all breakpoints or stop someone else's debug session.
  4. Re-fetch `xdebug_get_stack` after every step/resume before referencing `frameIndex`.
  5. Note: native `xdebug_get_threads` can list the current thread more than once — do not rely on `totalCount` as a deduplicated JVM thread count.
