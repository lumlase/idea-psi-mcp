# IDEA-PSI-MCP

English | [简体中文](README.zh-CN.md)

**High-performance IntelliJ IDEA MCP extension, zero-disk Shadow PSI engine, Rust CLI, and cross-client Agent Skills.**

> Works alongside JetBrains' official `com.intellij.mcpServer` plugin via official extension points — **zero binary patching of JetBrains plugins**.

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/lumlase/idea-psi-mcp)](https://github.com/lumlase/idea-psi-mcp/releases/latest)
[![CI](https://github.com/lumlase/idea-psi-mcp/actions/workflows/ci.yml/badge.svg)](https://github.com/lumlase/idea-psi-mcp/actions/workflows/ci.yml)
[![IntelliJ IDEA](https://img.shields.io/badge/IntelliJ_IDEA-2026.3%2B-orange.svg)](#requirements)

## Why IDEA-PSI-MCP?

JetBrains' built-in MCP Server (`127.0.0.1:64342/stream`) gives AI agents basic IDE tools, but real-world multi-agent / worktree / Remote Development workflows quickly hit hard walls:

| Limitation in Stock IDEA MCP | How IDEA-PSI-MCP Solves It |
| --- | --- |
| Every call requires an open `projectPath`; zero-project startup fails | Embedded lightweight control plane **`idea_control` (`127.0.0.1:64344/mcp`)** works even with 0 open projects |
| Opening worktrees steals IDE focus / pops unexpected windows in Remote Dev | **`EXISTING_PROJECTS_ONLY` window protection** + **`shadow_diagnostics`** in-memory PSI checks (`physicalFileModified=false`, zero disk writes) |
| Acquiring a project triggers heavy indexing for simple file reads | **On-demand file leases (`accessMode="files"`)** with SHA-256 CAS replace; upgrade to semantic mode only when needed |
| No fast read-only PSI outline/call-tree/type-tree/symbol-body without leases | **9 lease-free read-only PSI tools** (`file_outline_readonly`, `symbol_body_readonly`, `symbol_context_readonly`, `call_hierarchy_readonly`, `type_hierarchy_readonly`, `symbol_search_readonly`, `shadow_diagnostics*`) |
| Large JSON payloads & thundering-herd parallel agents | **Gzip + `X-Agent-Idea-Compact: 1` (~50% smaller JSON)** + **JSON-RPC 2.0 16-way concurrent Batch** + **`SingleFlight` deduplication** |
| `VIA_ROUTER` hides common tools; turning it off exposes unsafe tools | **`AgentIdeaExposure` (`McpToolFilterProvider`)** keeps `VIA_ROUTER` security while promoting 32 high-frequency file/semantic/DB/lease tools to `DIRECT` |
| Unbounded project opening OOMs shared dev machines | **Linux cgroup v2 + PSI (`avg10`/`avg60`) admission** + safe close barriers (`AnActionListener`, `CallBarrier`, `SessionCloseGuard`) |
| Every AI CLI has different MCP config & Skill conventions | **`idea-psi-setup`** wires 11 AI CLIs (Claude Code, Codex, Antigravity, Cursor, OpenCode, Gemini CLI, Pi, OMP, OmO, MiniMax, Windsurf) in one command |

## Performance & Practical Impact

### How It Compares in Real Coding Loops

| Workflow Dimension | Shell `grep` / Full File Reads | Stock JetBrains MCP (`:64342`) | **IDEA-PSI-MCP (`:64342` + `:64344`)** |
| --- | --- | --- | --- |
| **Understanding a large class / finding one method** | Reads entire 500–2,000 line file into context | Reads full file or requires open project lease | **`file_outline_readonly` (1–3 ms)** → **`symbol_body_readonly` (1 ms)** extracts only the exact target declaration & doc comments |
| **Impact analysis (callers / overrides / subtypes)** | Text grep misses overloads, interfaces & polymorphism | Requires project path & serial per-call roundtrips | **PSI `call_hierarchy_readonly(direction="both")` & `type_hierarchy_readonly`** with directory scoping (`pathPrefix`, `excludeTests`) & context-safe summarization |
| **Checking edits in an unopened Git worktree** | No semantic/type errors until full compiler run | Must open a new IDE window & trigger heavy indexing | **Zero-disk `shadow_diagnostics` (6–7 ms)** reuses open base-repo classpath with `physicalFileModified=false` and zero window popups |
| **Checking an already-open exact project (`0.1.54+`)** | Full build / slow CLI linter | Serial `get_file_problems` | **Zero-transfer Physical PSI (`OPEN_PROJECT_PSI`, ~6 ms)** skips text upload & `PsiFileFactory` |
| **Multi-agent / parallel exploration throughput** | Repeated disk scans | Duplicate JSON (`content` + `structuredContent`), 1 call/HTTP RTT | **Gzip + `X-Agent-Idea-Compact: 1` (~50% smaller JSON)** + **16-way JSON-RPC Batch** + **`SingleFlight`** deduplication |
| **Shared-machine stability** | Safe | Unbounded opens risk focus theft & OOM | **`EXISTING_PROJECTS_ONLY`** window protection + Linux cgroup v2/PSI admission + safe close barriers |

### Observed Production Telemetry & Latency

Measured on a real multi-repo IntelliJ IDEA 2026.3 instance running `IDEA-PSI-MCP 0.1.54+`:

- **End-to-end 18-check read-only suite (`idea-psi-regression`)**: **365 ms total** (0 failures, 0 leftover leases)
  - `health` / `tools/list` / `type_hierarchy_readonly`: **0–1 ms**
  - `file_outline_readonly` / `symbol_body_readonly` / `call_hierarchy_both`: **1–3 ms**
  - `symbol_context_readonly` / `shadow_diagnostics` / physical `OPEN_PROJECT_PSI`: **6–7 ms**
  - Directory-scoped `symbol_search_readonly`: **126–186 ms**
- **Cumulative transport savings over 76,600+ live control requests**:
  - **Gzip compression**: 37,786 compressed responses saved **413.7 MB** on the wire
  - **Compact mode (`X-Agent-Idea-Compact: 1`)**: 71,797 compact responses (~50% payload & serialization reduction)
  - **JSON-RPC 2.0 Batch**: 10,909 batch calls coalesced **33,640** read-only items into single roundtrips

## Quick Start (One-Command Setup — Linux / macOS / Windows)

Prebuilt release archives (`linux-x86_64`, `linux-aarch64`, `macos-aarch64`, `macos-x86_64`, `windows-x86_64`), the universal IntelliJ IDEA plugin ZIP (`idea-psi-mcp-0.1.56.zip`), and `SHA256SUMS.txt` are published on [GitHub Releases](https://github.com/lumlase/idea-psi-mcp/releases/latest).

### 1. Install the Rust CLI & Wire Detected AI CLIs

**Option A — Prebuilt Release Binaries (Fastest, No Rust Toolchain Required):**

Download the archive for your platform from [GitHub Releases (`v0.1.56`)](https://github.com/lumlase/idea-psi-mcp/releases/tag/v0.1.56), extract the 10 binaries onto your `PATH` (e.g. `~/.local/bin` or `%LOCALAPPDATA%\idea-psi-mcp\bin`), and run:

```bash
# Preview wiring into all detected AI CLIs
idea-psi-setup install --dry-run

# Apply (creates timestamped backups, preserves all existing MCPs/models/credentials)
idea-psi-setup install
```

**Option B — Build from Source:**

*Linux / macOS:*

```bash
git clone https://github.com/lumlase/idea-psi-mcp.git
cd idea-psi-mcp

# Build all 10 Rust binaries into ~/.local/bin and preview wiring into detected AI CLIs
./install.sh --setup --dry-run

# Apply (creates timestamped backups, preserves all existing MCPs/models/credentials)
./install.sh --setup
```

*Windows (PowerShell):*

```powershell
git clone https://github.com/lumlase/idea-psi-mcp.git
cd idea-psi-mcp

# Preview wiring
.\install.ps1 -Setup -DryRun

# Build & install 10 binaries into %LOCALAPPDATA%\idea-psi-mcp\bin and wire detected AI CLIs
.\install.ps1 -Setup
```

Manage individual clients explicitly at any time:

```bash
idea-psi-setup status
idea-psi-setup install --clients claude,codex,cursor,opencode,pi
idea-psi-setup uninstall --clients cursor
```

### 2. Install the IntelliJ IDEA Plugin

<a id="requirements"></a>
Requires **IntelliJ IDEA 2026.3+ (`263.*`)** with JetBrains' official **MCP Server** plugin enabled (building from source also requires **JDK 25**).

**Option A — Install Prebuilt Plugin ZIP (Fastest, No Gradle/JDK Build Required):**

Download `idea-psi-mcp-0.1.56.zip` from [GitHub Releases (`v0.1.56`)](https://github.com/lumlase/idea-psi-mcp/releases/tag/v0.1.56), then either install via **Settings → Plugins → ⚙️ → Install Plugin from Disk...** or run:

```bash
idea-psi-setup install-plugin --zip /path/to/idea-psi-mcp-0.1.56.zip
```

**Option B — Fast Local Build (against your installed IntelliJ IDEA, runs all 3 Kotlin test suites in seconds):**

```bash
idea-psi-build-plugin
idea-psi-setup install-plugin --zip plugin/build/distributions/idea-psi-mcp-0.1.56.zip
```

**Option C — Standard Gradle Build:**

```bash
cd plugin
gradle buildPlugin -PlocalIdeaPath=/path/to/intellij-idea
# Or fetch JetBrains platform remotely:
gradle buildPlugin
```

Restart IntelliJ IDEA, then verify live connectivity:

```bash
idea-psi-query health --pretty
idea-psi-regression --pretty
```

## Architecture

```text
AI Coding Clients (Claude Code / Codex / Antigravity / Cursor / OpenCode / Pi / ...)
  ├── MCP "idea"         ──▶ http://127.0.0.1:64342/stream  (JetBrains Official MCP + 32 DIRECT tools)
  ├── MCP "idea_control" ──▶ http://127.0.0.1:64344/mcp     (23 Control / Read-Only PSI / Shadow PSI tools)
  ├── Rust CLI           ──▶ idea-psi-query / idea-psi-shadow / idea-psi-setup / ...
  └── Agent Skill        ──▶ skills/idea-psi-mcp/SKILL.md + 10 focused references
```

## Supported AI Coding CLIs (`idea-psi-setup`)

| Client | ID | MCP Config | Skill Path |
| --- | --- | --- | --- |
| Claude Code | `claude` | `~/.claude.json` | `~/.claude/skills/idea-psi-mcp` |
| OpenAI Codex | `codex` | `~/.codex/config.toml` | `~/.codex/skills/idea-psi-mcp` |
| Antigravity CLI/IDE | `antigravity` | `~/.gemini/antigravity-cli/mcp_config.json` | `~/.gemini/config/skills/idea-psi-mcp` |
| Gemini CLI | `gemini` | `~/.gemini/settings.json` | `~/.gemini/skills/idea-psi-mcp` |
| Cursor | `cursor` | `~/.cursor/mcp.json` | `~/.cursor/skills/idea-psi-mcp` |
| OpenCode | `opencode` | `~/.config/opencode/opencode.json` | `~/.config/opencode/skills/idea-psi-mcp` |
| OmO | `omo` | `~/.omo/agent/mcp.json` | `~/.omo/agent/skills/idea-psi-mcp` |
| Pi | `pi` | `~/.pi/agent/mcp.json` | `~/.pi/agent/skills/idea-psi-mcp` |
| OMP | `omp` | `~/.omp/agent/mcp.json` | `~/.omp/agent/skills/idea-psi-mcp` |
| MiniMax Code | `minimax` | `~/.minimax/mcp.json` | `~/.minimax/skills/idea-psi-mcp` |
| Windsurf | `windsurf` | `~/.codeium/windsurf/mcp_config.json` | `~/.codeium/windsurf/skills/idea-psi-mcp` |

Ready-to-copy templates are also available in [`configs/`](configs/).

## Everyday CLI Examples

```bash
# Inspect live plugin health, cache hit rates, Gzip/Compact/Batch metrics
idea-psi-query health --pretty

# Fast lease-free PSI outline, symbol body, call hierarchy, and type hierarchy
idea-psi-query outline src/main/java/com/example/OrderService.java --pretty
idea-psi-query body src/main/java/com/example/OrderService.java --symbol OrderService.createOrder --pretty
idea-psi-query calls src/main/java/com/example/OrderService.java --symbol createOrder --direction both --exclude-tests --pretty
idea-psi-query types src/main/java/com/example/OrderService.java --symbol OrderService --pretty

# Zero-disk Shadow PSI diagnostics on all git-modified files (great for unopened worktrees!)
idea-psi-shadow --git-diff --pretty

# Zero-transfer Physical PSI diagnostics on an already-open exact project (0.1.54+)
idea-psi-shadow --physical --file src/main/java/com/example/OrderService.java --pretty

# Credential-safe PostgreSQL datasource discovery across open projects
idea-psi-database-discover --database app_db --schema app_schema
```

## Runtime Configuration (JVM System Properties / Env)

| Setting | Default | Description |
| --- | --- | --- |
| `-Didea.psi.mcp.control.port` / `IDEA_PSI_MCP_CONTROL_PORT` | `64344` | Control plane HTTP port (`0` disables; also accepts legacy `-Dagent.idea.control.port`, `AGENT_IDEA_CONTROL_PORT`, `-Dlumlase.idea.control.port`) |
| `-Didea.psi.mcp.blocked.roots` / `IDEA_PSI_MCP_BLOCKED_ROOTS` | *(empty)* | Comma/path-separator-delimited aggregate workspace roots blocked from code lease binding (also accepts legacy `-Dagent.idea.blocked.roots`, `AGENT_IDEA_BLOCKED_ROOTS`) |
| `IDEA_PSI_MCP_CONTROL_URL` / `IDEA_PSI_MCP_NATIVE_URL` | `127.0.0.1:64344/mcp` / `64342/stream` | Endpoint overrides for TS SDK & Pi Extension (also accepts `AGENT_IDEA_*`) |
| `AGENT_IDEA_WORKTREE_RESOLVER` | *(unset)* | Optional external CLI supporting `task-info --path <dir>` for custom overlay/worktree mounts |
| `AGENT_IDEA_PROTECTED_DBS` | *(empty)* | Optional comma-separated extra PostgreSQL DB/schema names permanently blocked from writes in Pi Extension |

## Repository Layout

- [`plugin/`](plugin/) — IntelliJ IDEA Kotlin plugin (`dev.lumlase.idea-psi-mcp`, 26 source files + 4 test suites + IntelliJ Platform Gradle Plugin `2.20.1`)
- [`cli/`](cli/) — Pure Rust CLI suite (10 binaries including `idea-psi-setup` and `idea-psi-build-plugin`)
- [`skills/idea-psi-mcp/`](skills/idea-psi-mcp/) — Cross-client Agent Skill (`SKILL.md`, `runtime-contract.json`, `agents/openai.yaml`, 10 references incl. PostgreSQL)
- [`configs/`](configs/) — Copy-paste MCP config templates for major AI CLIs
- [`CHANGELOG.md`](CHANGELOG.md) — Engineering evolution history (`0.1.18` → `0.1.56`)
- [`docs/protocol-v2.md`](docs/protocol-v2.md) — Control Plane Protocol v2 specification (23 tools, Compact, Batch, Shadow PSI)
- [`docs/marketplace-release.md`](docs/marketplace-release.md) — JetBrains Marketplace review, signing & automated release guide
- [`.github/workflows/`](.github/workflows/) — Cross-platform CI (`ci.yml`) and 5-architecture GitHub Release + JetBrains Marketplace publishing (`release.yml`)
- [`extras/pi-extension/`](extras/pi-extension/) — Self-contained native Pi Extension (9 semantic & shadow/physical PSI tools + 6 read-only-safe PostgreSQL tools + `/idea-status`, auto-installed by `idea-psi-setup install --clients pi`)
- [`extras/ts-client/`](extras/ts-client/) — Zero-dependency TypeScript Streamable HTTP MCP client SDK
- [`extras/linux-server-mode/`](extras/linux-server-mode/) — Optional Linux `serverMode` supervisor, stale lock guard & atomic offline plugin updater

## License

Licensed under the [Apache License 2.0](LICENSE).
