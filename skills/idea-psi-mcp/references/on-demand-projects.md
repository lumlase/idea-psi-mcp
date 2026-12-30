# On-Demand Projects & Control Plane Protocol

Use `idea_control` (`http://127.0.0.1:64344/mcp`) whenever discovered and verified; fall back to native `idea` lifecycle tools only on older installations.
`idea_control` is an embedded Streamable HTTP server hosted inside the `idea-psi-mcp` plugin — it is not a proxy for native tools. Native semantic tools stay on `http://127.0.0.1:64342/stream`.
For isolated IDEA instances, set `-Dagent.idea.control.port=<port>` (or `0` to disable; legacy `-Dlumlase.idea.control.port` is also accepted as a fallback).

## Lightweight First, Upgrade on Demand

1. Pure Git, build, or log tasks do not need an IDEA lease. For code tasks, call `project_acquire` with the exact Git/worktree root, a unique `ownerId`, real `probeFiles`, and `accessMode: "files"` (no `projectPath` needed on `idea_control`). File mode registers the lease without opening the project, triggering Gradle import, or consuming a semantic project slot.
2. `file_read(leaseId, file_path)` returns UTF-8 text and `sha256` (optional 1-based `startLine`/`endLine` since `0.1.41`, while preserving whole-file `sha256` for CAS). `file_search(leaseId, q, paths)` performs literal line search within declared files (max 256 KiB/file, max 100 matches, check `truncated`).
3. For small exact edits, use `file_replace(leaseId, file_path, expectedSha256, oldText, newText)`: requires matching `sha256` and unique `oldText`; rejects stale hashes, unsaved IDE documents, symlinks, metadata directories, and out-of-scope paths. Never auto-replay on timeout — read back first.
4. Upgrade to semantic mode with `project_require_semantic(leaseId)` only when symbol search, refactoring, dependency resolution, or full diagnostics are needed.
5. Poll with `project_status(leaseId)`. Once `nativeAnalysisRequired=true` and `fileReadReady=true` on an open exact project, call native `agent_idea_project_status(leaseId, projectPath=<exactTarget>)` for complete diagnostics.
6. End every task with `project_release(leaseId)`. Managed projects are eligible for safe closing only after the last active lease exits and all safety guards pass (no manual takeover, unsaved documents, in-flight tool/analysis calls, running tasks, or unknown AI sessions).

## Protocol v2 Performance & Batch Features (`0.1.34–0.1.54`)

- **Health & observability**: `health()` returns plugin version, IDE build, JVM heap usage, active leases, queue reasons, diagnostic concurrency, cache stats, `failureCounts`, `openProjects`, `semanticBlockCounts`, `fileIo.readActionChecks`, `capacity.cacheCreditBytes`, and `transport` counters (`gzipResponses`, `gzipSavedBytes`, `compactResponses`, `batchRequests`, `batchItems`). Calling `health()` never renews leases.
- **Compact + Gzip transport (`0.1.53+`)**: Responses emit both `structuredContent` and `content[0].text` by default. Sending header `X-Agent-Idea-Compact: 1` omits the redundant `content[0].text` copy (~50% smaller JSON payloads).
- **JSON-RPC 2.0 Batch + `SingleFlight` (`0.1.51–0.1.52+`)**: `/mcp` accepts 1–16 item JSON-RPC arrays; read-only control tools run concurrently on a 4-thread pool and return in a single Gzip response. Concurrent cache misses coalesce via `SingleFlight` (`coalescedHits`).
- **Batch file tools (`0.1.34+`)**: `file_read_many(leaseId, paths)` (up to 8 files / 1 MiB total), `file_search_many(leaseId, queries, paths)` (single-pass multi-literal scan, up to 8 queries), and `project_update_scope(leaseId, probeFiles)` (append files up to 32 total).
- **Shadow & Physical PSI diagnostics (`0.1.42–0.1.54+`)**: `shadow_diagnostics` and `shadow_diagnostics_many` (up to 8 files) run lease-free, zero-disk PSI checks; on `0.1.54+`, omitting `content` for an open physical file uses `OPEN_PROJECT_PSI` with `(mtime, size)` caching.

## Module & Excluded-Directory Optimization (`project_analysis_configure`)

After a semantic project is ready, preview with `project_analysis_configure(leaseId, preview=true)`. It computes the probe modules plus transitive dependencies, suggested load/unload changes, generated-directory exclusions, and any blockers.
Apply (`preview=false` with `expectedFingerprint`) only when the project is managed by the current process and exclusively owned by this lease. Backups are stored outside the repo under `${idea.system.path}/agent-idea/analysis-backups/`.
