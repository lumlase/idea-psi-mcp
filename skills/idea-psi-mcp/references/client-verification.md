# Multi-Client Verification Checklist

Verify three independent gates whenever onboarding or upgrading an AI coding client (Claude Code, Codex, Antigravity, Gemini CLI, Cursor, OpenCode, OmO, Pi, OMP, MiniMax Code, Windsurf):

1. **Configuration & Skill discovery**:
   - Run `idea-psi-setup status` to verify both `idea` (`64342/stream`) and `idea_control` (`64344/mcp`) are registered without clobbering existing MCP servers, models, or credentials.
   - Confirm `SKILL.md` and all `requiredFiles` declared in `runtime-contract.json` exist in the client's skill directory.
2. **Live MCP protocol handshake**:
   - Run `idea-psi-query health --pretty` and `idea-psi-regression --pretty` to confirm the running IDEA plugin version, protocol revision, and 18 read-only control checks pass with zero leftover leases.
   - Confirm the target client session actually sees `idea` and `idea_control` tools in `tools/list` (existing long-running sessions must reconnect or restart to pick up config changes).
3. **Minimal end-to-end task loop**:
   - On an isolated test repository, run `file_outline_readonly` → `symbol_body_readonly` → `shadow_diagnostics` (or `project_acquire` → `apply_patch` → `agent_idea_project_status` → `project_release`).
   - Record tool latency, any schema mismatch, diagnostic completeness, and clean lease release.
