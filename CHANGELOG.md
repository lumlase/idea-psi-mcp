# Changelog

All notable engineering milestones of **IDEA-PSI-MCP** (covering its evolution from internal IntelliJ MCP lease extension `0.1.18` through standalone cross-platform open-source release `0.1.56`) are documented in this file.

## [0.1.56] — First Full All-Platform GitHub Release & Dual-Arch macOS Cross-Build

- Published complete 7-asset GitHub Release (`v0.1.56`) with all 6 workflow jobs green: `idea-psi-mcp-0.1.56.zip`, prebuilt CLI archives for `linux-x86_64`, `linux-aarch64`, `macos-aarch64`, `macos-x86_64`, `windows-x86_64`, and `SHA256SUMS.txt`.
- Switched macOS CI and Release workflows to `macos-15-intel`, cross-compiling both `aarch64-apple-darwin` (Apple Silicon) and `x86_64-apple-darwin` (Intel) in a single job.
- Added resilient release guards (`always()`) and updated GitHub Actions to Node 24-ready versions (`checkout@v7`, `setup-node@v7`, `setup-java@v6`, `upload-artifact@v7`, `download-artifact@v8`, `setup-gradle@v6`, `action-gh-release@v3`).

## [0.1.55] — Cross-Platform CI & Automated All-Platform GitHub Release

- Upgraded IntelliJ Platform Gradle Plugin to `2.20.1` (`2026.3.2` baseline) and declared IDEA 2026.3 `intellij.platform.externalSystem` / `intellij.platform.externalSystem.impl` bundled modules.
- Stabilized cross-platform Rust CLI tests across Linux, macOS, and Windows (explicit `Connection: close` in mock HTTP tests, canonical path assertions, and Windows command compatibility).
- Added automated 5-architecture GitHub Release packaging (`linux-x86_64`, `linux-aarch64`, `macos-aarch64`, `macos-x86_64`, `windows-x86_64`) + IntelliJ IDEA plugin ZIP + `SHA256SUMS.txt`.

## [0.1.54] — Standalone Open-Source Release & Zero-Transfer Physical PSI

### Added
- **Zero-transfer Physical PSI (`OPEN_PROJECT_PSI`)**: `shadow_diagnostics` and `shadow_diagnostics_many` allow omitting `content` for already-open physical project files with no unsaved buffer conflicts, caching by `(mtime, size)` and skipping `PsiFileFactory.createFileFromText` while keeping `physicalFileModified=false`.
- **Directory & Test Scoping on Hierarchies**: `call_hierarchy_readonly` and `type_hierarchy_readonly` support `pathPrefix` and `excludeTests` (with isolated cache keys and `scopeMode` reporting `PROJECT` / `DIRECTORY_SCOPED` / `PREFIX_EMPTY`), plus fast whitespace/comment skipping in outgoing call traversal.
- **Standalone Open-Source Distribution**:
  - Standard Gradle + IntelliJ Platform Gradle Plugin 2.x build with JetBrains Marketplace metadata, 40×40 light/dark SVG icons, `verifyPlugin`, signing, and automated GitHub Releases across Linux (`x86_64`/`aarch64`), macOS (`aarch64`/`x86_64`), and Windows (`x86_64`).
  - `idea-psi-setup` one-command installer wiring MCP + Skills across 11 AI coding CLIs with automatic backups and `--dry-run`, plus `install.sh` / `install.ps1`.
  - Self-contained native Pi Extension (`@lumlase/pi-idea-psi-mcp`) bundling 9 semantic/diagnostic tools and 6 read-only-safe PostgreSQL tools with production write blocking.
  - Externalized runtime configuration (`-Didea.psi.mcp.control.port`, `-Didea.psi.mcp.blocked.roots`, `AGENT_IDEA_WORKTREE_RESOLVER`) and cross-platform macOS/Windows `OperatingSystemMXBean` capacity fallback.

## [0.1.53] — Compact Protocol & Directory-Scoped Symbol Search

- Added `X-Agent-Idea-Compact: 1` control header to return `structuredContent` without duplicating stringified `content[0].text` (~50% payload and JSON CPU reduction), tracked via `health.transport.compactResponses`.
- Added directory-level `GlobalSearchScopesCore.directoryScope` narrowing, lazy `Document` loading, and `DaemonProgressIndicator` timeout protection (`timeoutMs` 100–10000) to `symbol_search_readonly`.
- Added `pathPrefix` and `excludeTests` to `symbol_context_readonly`.
- Added multi-target batch `body --target <file>:<symbol|line:col>...` to `idea-psi-query`.

## [0.1.52] — JSON-RPC 2.0 Batch & Universal `symbolName` Resolution

- Added 1–16 item JSON-RPC 2.0 array batching on `/mcp` with a 4-thread `batchRpcExecutor` for concurrent read-only control queries returned in a single Gzip response (`transport.batchRequests`, `transport.batchItems`).
- Unified `SymbolBody.resolveDeclarationByName` (supporting short names and `Enclosing.member`) across `symbol_context_readonly`, `call_hierarchy_readonly`, and `type_hierarchy_readonly`.
- Added 2-second TTL caching to `AgentIdeaControl.sampleCapacity()` for fast health probing.

## [0.1.51] — `SingleFlight` Deduplication, Parallel Outlines & Symbol Body Extraction

- Introduced pure-JDK `SingleFlight<Key, Value>` across cache-miss paths in `ShadowDiagnostics`, `SemanticQueries`, `FileOutline`, `SymbolSearch`, and `SymbolBody` (`coalescedHits` in `health()`).
- Eliminated double Gson serialization on `tools/call` responses.
- Parallelized `file_outline_many` (2–8 files) on a daemon pool while preserving result ordering.
- Added `direction="both"` to `call_hierarchy_readonly` and introduced `symbol_body_readonly` for exact declaration + doc-comment extraction.

## [0.1.44 – 0.1.50] — Lease-Free Read-Only PSI Tool Family

- Progressively introduced lease-free control-plane PSI tools on already-open projects: `symbol_context_readonly` (`0.1.44`), `file_outline_readonly` (`0.1.45`), `symbol_search_readonly` (`0.1.46`), `call_hierarchy_readonly` (`0.1.47` incoming / `0.1.48` outgoing), `file_outline_many` (`0.1.49`), and `type_hierarchy_readonly` (`0.1.50`).

## [0.1.42 – 0.1.43] — Zero-Disk In-Memory Shadow PSI Diagnostics

- Added `shadow_diagnostics` and `shadow_diagnostics_many` (up to 8 files, 256 KiB/file) using `PsiFileFactory` in memory against an open base project's module and dependency classpath, with strict `mode="IN_MEMORY_SHADOW"` and `physicalFileModified=false` guarantees.

## [0.1.41] — Structured Outputs, Line-Range Reads & Incremental Diagnostics

- Added dual `structuredContent` + `content[0].text` responses on `idea_control`.
- Added optional 1-based `startLine`/`endLine` slicing to `file_read` / `file_read_many` while keeping whole-file `sha256` for CAS `file_replace`.
- Raised `DiagnosticCoordinator` concurrency to 3 with incremental signature skipping on unchanged probes.
- Moved analysis metadata backups outside repositories to `${idea.system.path}/agent-idea/analysis-backups/`.

## [0.1.40] — Lock Separation, Non-Blocking Reads & 32 DIRECT Tools

- Moved disk IO, SHA-256 hashing, and text search outside `LeaseEngine` locks; switched control-plane read checks from EDT blocking to `runReadAction`.
- Expanded `AgentIdeaExposure` DIRECT tools from 24 to 32 (promoting `optimize_imports` and 7 core database tools).
- Added `openProjects`, `failureCounts`, `semanticBlockCounts`, and `cacheCreditBytes` observability to `health()`.

## [0.1.39] — Same-Instance Window Protection (`EXISTING_PROJECTS_ONLY`)

- Prevented agent leases from opening new IDE windows or stealing developer focus in local and Remote Development sessions; unopened targets stay in `files` mode and report `BACKGROUND_PROJECT_NOT_OPEN`.
- Releasing agent leases never closes human-opened projects.

## [0.1.37 – 0.1.38] — Capability Discovery & Read-Only Semantic Budgets

- Added `capabilities(q=..., toolName=...)` exposing full native JSON `inputSchema` without opening projects or altering user filters.
- Added lease-bound `agent_idea_symbol_context` and `agent_idea_change_impact` with concurrency cap (2), 100-result budget, 10s timeout, VFS symlink boundary checks, and explicit `UNSUPPORTED_SYMBOL_TARGET` reporting.

## [0.1.34 – 0.1.36] — Control Plane Protocol v2, Worktree Reuse & PSI-Gated Cache Credit

- Launched embedded `idea_control` Streamable HTTP server (protocol revision 2) supporting zero-project startup, `file_read_many`, `file_search_many`, `project_update_scope`, and `project_analysis_configure` (module load/unload + generated-dir exclusion preview/apply).
- Added 120s idle retention for rapid worktree lease reuse and adaptive cold-startup throttling.
- Refined Linux cgroup v2 `memory.high` headroom calculation to credit up to 50% of clean inactive disk cache only when PSI `avg10`/`avg60` pressure stays below threshold.

## [0.1.32] — IntelliJ IDEA 2026.3 (`263.*`) & JVM 25 Adaptation

- Migrated `ToolCallListener` 5-argument completion barrier, `OpenProjectTask.beforeOpenTasks`, `com.intellij.platform.vcs` dependency, and JVM 25 target.

## [0.1.18 – 0.1.31] — Foundation: Worktree Leases, Gradle Handoff & Safety Guards

- Built exact Git worktree lease engine (`realpath` isolation without collapsing sibling worktrees), per-probe diagnostic completeness verification (preventing silent empty `lint_files` false passes and TextMate misreporting), Java source-root scaffolding with safe Gradle takeover, `agent_idea_database_refresh` first-time namespace bootstrap, cgroup v2 capacity sampling, `PluginManagerCore.isLoaded` AI Assistant session guard, and preview-fingerprinted `agent_idea_config_cleanup` / `agent_idea_project_reclaim`.
