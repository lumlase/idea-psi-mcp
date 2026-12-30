# IDEA-PSI-MCP

[English](README.md) | 简体中文

**高性能 IntelliJ IDEA MCP 扩展插件、零落盘 Shadow PSI 诊断引擎、纯 Rust CLI 与跨客户端 Agent Skills。**

> 通过 JetBrains 官方公开扩展点与内置 `com.intellij.mcpServer` 协同工作——**零二进制补丁侵入官方插件**。

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Release](https://img.shields.io/github/v/release/lumlase/idea-psi-mcp)](https://github.com/lumlase/idea-psi-mcp/releases/latest)
[![CI](https://github.com/lumlase/idea-psi-mcp/actions/workflows/ci.yml/badge.svg)](https://github.com/lumlase/idea-psi-mcp/actions/workflows/ci.yml)
[![IntelliJ IDEA](https://img.shields.io/badge/IntelliJ_IDEA-2026.3%2B-orange.svg)](#环境要求)

## 为什么需要 IDEA-PSI-MCP？

JetBrains 原生内置的 MCP Server（`127.0.0.1:64342/stream`）提供了基础 IDE 能力，但在多 Agent 并发、Git Worktree 隔离、远程开发（Remote Development）等真实工程场景下存在明显瓶颈：

| 原生 IDEA MCP 的痛点 | IDEA-PSI-MCP 的解决方案 |
| --- | --- |
| 每次调用都强依赖已打开的 `projectPath`，零项目时无法路由 | 内置轻量控制面 **`idea_control`（`127.0.0.1:64344/mcp`）**，即使 0 个打开项目也能正常控制与探测 |
| 打开隔离 worktree 会弹窗/抢焦点，打断本地或远程开发窗口 | **`EXISTING_PROJECTS_ONLY` 同实例窗口保护** + **`shadow_diagnostics` 无盘内存影子 PSI 诊断**（`physicalFileModified=false`，零写盘） |
| 仅做文件读取也会触发重型项目打开与全量索引 | **按需文件租约（`accessMode="files"`）**，支持 SHA-256 CAS 精确替换；仅在需要符号/诊断时显式升级语义模式 |
| 缺少免租约的高速只读 PSI 大纲、调用链、继承树与源码体提取 | **9 个免租约只读 PSI 工具**（`file_outline_readonly`、`symbol_body_readonly`、`symbol_context_readonly`、`call_hierarchy_readonly`、`type_hierarchy_readonly`、`symbol_search_readonly`、`shadow_diagnostics*`） |
| 大体积 JSON 响应传输慢、多 Agent 并发查询易引发惊群 | **Gzip + `X-Agent-Idea-Compact: 1`（载荷直降 ~50%）** + **JSON-RPC 2.0 16 路并发 Batch** + **`SingleFlight` 单飞去重** |
| 开启 `VIA_ROUTER` 隐藏常用工具，关闭又会放开低频高危工具 | **`AgentIdeaExposure`（`McpToolFilterProvider`）** 保留 `VIA_ROUTER` 安全策略，精准将 32 个高频文件/语义/数据库/租约工具提升为 `DIRECT` 直出 |
| 共享开发机无约束打开项目极易触发 OOM | **Linux cgroup v2 + PSI（`avg10`/`avg60`）内存准入控制** + 安全关闭屏障（`AnActionListener`、`CallBarrier`、`SessionCloseGuard`） |
| 各家 AI CLI 的 MCP 配置格式与 Skill 目录各不相同 | **`idea-psi-setup`** 一键无损接入 11 种主流 AI CLI（Claude Code、Codex、Antigravity、Cursor、OpenCode、Gemini CLI、Pi、OMP、OmO、MiniMax、Windsurf） |

## 性能对比与实际作用

### 真实编码闭环横向对比

| 工程场景 | 纯文本 `grep` / 整文件读取 | 原生 JetBrains MCP（`:64342`） | **IDEA-PSI-MCP（`:64342` + `:64344`）** |
| --- | --- | --- | --- |
| **浏览大文件 / 精读单个方法** | 动辄读取 500–2,000 行塞满上下文 | 整文件读或需先绑定项目路径 | **`file_outline_readonly`（1–3 ms）→ `symbol_body_readonly`（1 ms）** 精准只取目标声明与注释，大幅节省 Token |
| **改前影响面评估（调用链 / 接口实现 / 继承树）** | 字符串匹配易漏重载、接口多态与跨模块引用 | 需传 `projectPath` 且逐次串行往返 | **PSI 双向 `call_hierarchy_readonly` + `type_hierarchy_readonly`**，支持目录范围收敛（`pathPrefix`/`excludeTests`）与防爆上下文自动摘要 |
| **未打开窗口的 Git worktree 改后快检** | 只能跑慢速完整编译才能发现类型错误 | 必须新开 IDEA 窗口并触发重型索引 | **零落盘 `shadow_diagnostics`（6–7 ms）** 借主仓 classpath 做内存影子诊断，`physicalFileModified=false`、不弹窗 |
| **已打开精确项目诊断（`0.1.54+`）** | 依赖外部构建或慢速 Linter | 串行调用 `get_file_problems` | **零文本传输物理 PSI（`OPEN_PROJECT_PSI`，约 6 ms）**，跳过正文上传与 `PsiFileFactory` |
| **多 Agent 并发 / 批量探索吞吐** | 重复扫盘 | 双份 JSON（`content` + `structuredContent`），单次单请求 | **Gzip + `X-Agent-Idea-Compact: 1`（体积降 ~50%）+ 16 路 JSON-RPC Batch + `SingleFlight` 去重** |
| **共享开发机稳定性** | 安全但无语义 | 无约束开项目易抢焦点、OOM | **`EXISTING_PROJECTS_ONLY` 窗口保护** + Linux cgroup v2/PSI 内存准入 + 安全关闭屏障 |

### 实机运行观测数据

在真实多仓 IntelliJ IDEA 2026.3 实例（`IDEA-PSI-MCP 0.1.54+`）上的实测指标：

- **18 项端到端只读回归（`idea-psi-regression`）**：总耗时 **365 ms**（0 失败、0 租约残留）
  - `health` / `tools/list` / `type_hierarchy_readonly`：**0–1 ms**
  - `file_outline_readonly` / `symbol_body_readonly` / `call_hierarchy_both`：**1–3 ms**
  - `symbol_context_readonly` / `shadow_diagnostics` / 物理 `OPEN_PROJECT_PSI`：**6–7 ms**
  - 目录级收敛 `symbol_search_readonly`：**126–186 ms**
- **76,600+ 次真实控制面请求累计传输收益**：
  - **Gzip 响应压缩**：37,786 次压缩响应累计节省 **413.7 MB** 传输流量
  - **Compact 协议（`X-Agent-Idea-Compact: 1`）**：71,797 次紧凑响应，大载荷 JSON 体积与序列化 CPU 约降 **50%**
  - **JSON-RPC 2.0 Batch**：10,909 次批量请求合并 **33,640 项**只读调用，显著削减多文件/多符号探索往返次数

## 快速开始（全平台开箱即用：Linux / macOS / Windows）

[GitHub Releases（最新 `v0.1.56`）](https://github.com/lumlase/idea-psi-mcp/releases/latest) 已自动提供全平台预编译 CLI 压缩包（`linux-x86_64`、`linux-aarch64`、`macos-aarch64`、`macos-x86_64`、`windows-x86_64`）、全平台通用 IntelliJ IDEA 插件包（`idea-psi-mcp-0.1.56.zip`）与 `SHA256SUMS.txt`，无需本地安装 Rust 或 Gradle 即可直接使用，也支持从源码一键编译。

### 1. 安装 Rust CLI 并一键接入所有已检测到的 AI CLI

**方式 A — 直接下载预编译 Release（最快，免装 Rust 工具链）：**

从 [GitHub Releases (`v0.1.56`)](https://github.com/lumlase/idea-psi-mcp/releases/tag/v0.1.56) 下载对应平台的压缩包，将 10 个二进制解压到 `PATH`（如 `~/.local/bin` 或 `%LOCALAPPDATA%\idea-psi-mcp\bin`），然后运行：

```bash
# 预览对已安装 AI CLI 的接入改动
idea-psi-setup install --dry-run

# 正式应用（自动创建带时间戳的 .bak 备份，完整保留已有其他 MCP、模型与凭据）
idea-psi-setup install
```

**方式 B — 源码一键编译安装：**

*Linux / macOS：*

```bash
git clone https://github.com/lumlase/idea-psi-mcp.git
cd idea-psi-mcp

# 编译全部 10 个 Rust 二进制到 ~/.local/bin，并预览对已安装 AI CLI 的接入改动
./install.sh --setup --dry-run

# 正式应用（自动创建带时间戳的 .bak 备份，完整保留已有其他 MCP、模型与凭据）
./install.sh --setup
```

*Windows（PowerShell）：*

```powershell
git clone https://github.com/lumlase/idea-psi-mcp.git
cd idea-psi-mcp

# 预览接入改动
.\install.ps1 -Setup -DryRun

# 编译安装 10 个 .exe 到 %LOCALAPPDATA%\idea-psi-mcp\bin 并一键接入已检测到的 AI CLI
.\install.ps1 -Setup
```

随时查看或管理指定客户端：

```bash
idea-psi-setup status
idea-psi-setup install --clients claude,codex,cursor,opencode,pi
idea-psi-setup uninstall --clients cursor
```

### 2. 安装 IntelliJ IDEA 插件

<a id="环境要求"></a>
**环境要求**：**IntelliJ IDEA 2026.3+（`263.*`）**（已启用官方 **MCP Server** 插件；从源码构建时另需 **JDK 25**）。

**方式 A — 直接安装预编译插件 ZIP（最快，免 Gradle/JDK 编译）：**

从 [GitHub Releases (`v0.1.56`)](https://github.com/lumlase/idea-psi-mcp/releases/tag/v0.1.56) 下载 `idea-psi-mcp-0.1.56.zip`，在 IDEA 中通过 **Settings → Plugins → ⚙️ → Install Plugin from Disk...** 安装，或直接执行：

```bash
idea-psi-setup install-plugin --zip /path/to/idea-psi-mcp-0.1.56.zip
```

**方式 B — 本机极速构建（自动探测本机 IDEA 安装目录，数秒内跑通全部 3 套 Kotlin 行为单测并打包）：**

```bash
idea-psi-build-plugin
idea-psi-setup install-plugin --zip plugin/build/distributions/idea-psi-mcp-0.1.56.zip
```

**方式 C — 标准 Gradle 构建：**

```bash
cd plugin
gradle buildPlugin -PlocalIdeaPath=/path/to/intellij-idea
# 或从 JetBrains 仓库在线拉取平台依赖：
gradle buildPlugin
```

重启 IntelliJ IDEA 后，运行在线只读自检：

```bash
idea-psi-query health --pretty
idea-psi-regression --pretty
```

## 系统架构

```text
AI Coding 客户端 (Claude Code / Codex / Antigravity / Cursor / OpenCode / Pi / ...)
  ├── MCP "idea"         ──▶ http://127.0.0.1:64342/stream  (JetBrains 官方 MCP + 32 个 DIRECT 直出工具)
  ├── MCP "idea_control" ──▶ http://127.0.0.1:64344/mcp     (23 个控制面 / 免租约只读 PSI / 影子 PSI 工具)
  ├── Rust CLI           ──▶ idea-psi-query / idea-psi-shadow / idea-psi-setup / ...
  └── Agent Skill        ──▶ skills/idea-psi-mcp/SKILL.md + 10 份专题参考（含 PostgreSQL 契约）
```

## 一键接入支持的 AI CLI 清单（`idea-psi-setup`）

| 客户端 | 标识 (`--clients`) | MCP 配置文件 | Skill 安装路径 |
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

如需手工配置，也可直接复制 [`configs/`](configs/) 下的即用模板。

## 日常 CLI 使用示例

```bash
# 查看插件运行态健康度、缓存命中率、Gzip/Compact/Batch 流量节省统计
idea-psi-query health --pretty

# 免租约只读 PSI 大纲、精确符号源码体、双向调用链与类型继承树
idea-psi-query outline src/main/java/com/example/OrderService.java --pretty
idea-psi-query body src/main/java/com/example/OrderService.java --symbol OrderService.createOrder --pretty
idea-psi-query calls src/main/java/com/example/OrderService.java --symbol createOrder --direction both --exclude-tests --pretty
idea-psi-query types src/main/java/com/example/OrderService.java --symbol OrderService --pretty

# 对全部 git 改动文件执行零落盘 Shadow PSI 诊断（特别适合未打开窗口的 linked worktree）
idea-psi-shadow --git-diff --pretty

# 已打开精确项目下走零文本传输物理 PSI 诊断（0.1.54+）
idea-psi-shadow --physical --file src/main/java/com/example/OrderService.java --pretty

# 跨已打开项目只读发现 PostgreSQL 数据源（绝不泄露凭据）
idea-psi-database-discover --database app_db --schema app_schema
```

## 运行时配置项（JVM 系统属性 / 环境变量）

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `-Didea.psi.mcp.control.port` / `IDEA_PSI_MCP_CONTROL_PORT` | `64344` | 控制面 HTTP 端口（设为 `0` 禁用；同时向下兼容 `-Dagent.idea.control.port`、`AGENT_IDEA_CONTROL_PORT`、`-Dlumlase.idea.control.port`） |
| `-Didea.psi.mcp.blocked.roots` / `IDEA_PSI_MCP_BLOCKED_ROOTS` | *(空)* | 逗号或路径分隔符分隔的聚合工作区根目录列表，禁止被绑定为代码编辑 worktree（兼容 `-Dagent.idea.blocked.roots`、`AGENT_IDEA_BLOCKED_ROOTS`） |
| `IDEA_PSI_MCP_CONTROL_URL` / `IDEA_PSI_MCP_NATIVE_URL` | `127.0.0.1:64344/mcp` / `64342/stream` | TS SDK 与 Pi 扩展的服务端地址覆盖（向下兼容 `AGENT_IDEA_*`） |
| `AGENT_IDEA_WORKTREE_RESOLVER` | *(未设置)* | 可选外部工作区解析命令（支持 `task-info --path <dir>`），用于自定义 overlay/挂载工作区 |
| `AGENT_IDEA_PROTECTED_DBS` | *(空)* | 可选逗号分隔的额外受保护 PostgreSQL 库/Schema 名，在 Pi 扩展中永久禁止写操作 |

## 仓库目录结构

- [`plugin/`](plugin/) — IntelliJ IDEA Kotlin 插件源码（`dev.lumlase.idea-psi-mcp`，26 个源码文件 + 4 套测试 + IntelliJ Platform Gradle Plugin `2.20.1`）
- [`cli/`](cli/) — 纯 Rust CLI 工具集（10 个二进制，含 `idea-psi-setup` 与 `idea-psi-build-plugin`）
- [`skills/idea-psi-mcp/`](skills/idea-psi-mcp/) — 跨客户端标准 Agent Skill（`SKILL.md`、`runtime-contract.json`、`agents/openai.yaml` 及 10 份参考文档，含 PostgreSQL 契约）
- [`configs/`](configs/) — 主流 AI CLI 即用型 MCP 配置模板
- [`CHANGELOG.md`](CHANGELOG.md) — 从 `0.1.18` 到 `0.1.56` 的完整演进史
- [`docs/protocol-v2.md`](docs/protocol-v2.md) — 控制面协议 v2 完整规范（23 工具、Compact、Batch、Shadow PSI）
- [`docs/marketplace-release.md`](docs/marketplace-release.md) — JetBrains Marketplace 上架、插件签名与自动发布清单
- [`.github/workflows/`](.github/workflows/) — 跨平台 CI（`ci.yml`）与 5 架构 GitHub Release + JetBrains Marketplace 自动发布流水线（`release.yml`）
- [`extras/pi-extension/`](extras/pi-extension/) — 零外部依赖原生 Pi Extension（9 个高阶语义与影子/物理 PSI 诊断工具 + 6 个只读安全 PostgreSQL 工具 + `/idea-status` 命令，可由 `idea-psi-setup install --clients pi` 一键安装）
- [`extras/ts-client/`](extras/ts-client/) — 零依赖 TypeScript Streamable HTTP MCP 客户端 SDK
- [`extras/linux-server-mode/`](extras/linux-server-mode/) — 可选 Linux `serverMode` 守护、僵尸锁隔离与停机后原子插件更新器

## 开源协议

基于 [Apache License 2.0](LICENSE) 开源。
