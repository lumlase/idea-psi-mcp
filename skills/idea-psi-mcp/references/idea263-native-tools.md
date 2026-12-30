# IDEA 2026.3 Native Tools

Applies to IntelliJ IDEA 2026.3 (`263.*`) MCP Server. Verify live tool schemas via `tools/list` or `capabilities(toolName=...)`. Use `execute_tool` only for tools not exposed directly — never as a retry bypass when a direct tool fails validation.

## Changelists (Grouping Only, Not Isolation)

| Tool | Key Parameters |
| --- | --- |
| `get_changelists` | `includeFiles`, `maxFilesPerChangelist` (optional) |
| `create_changelist` | `name` (required); `comment`, `activate` (optional) |
| `set_active_changelist` | `name` (required) |
| `move_changes_to_changelist` | `files` (array), `changeListName` (required); `createIfMissing`, `comment` (optional) |
| `delete_changelist` | `name` (required) |

- Always pass exact `projectPath`. Do not switch the active changelist on a shared project; changelists only group pending VCS changes in the IDE and do not provide concurrent task isolation.
- `create_changelist` is idempotent on existing names (check `created`). Moving existing changes requires `move_changes_to_changelist` and verifying `movedFiles` / `filesWithoutPendingChanges`.
- Deleting a changelist moves its pending changes back to the active list without deleting files. Restore any active changelist you changed before exiting.

## Optimize Imports

- `optimize_imports` is a **write operation** taking `files: ["src/A.java"]` (project-relative paths).
- It removes unused imports and sorts remaining imports according to project code style; it never adds missing imports and does not prove compilation or semantic cleanliness.
- Unified diffs may truncate at 200 lines; always read back modified files and re-run diagnostics (`shadow_diagnostics` or `agent_idea_project_status`).
- When calling via Router (`execute_tool`), wrap the JSON array in single quotes:
  `optimize_imports --files '["src/A.java","src/B.java"]'`

## Configurable Ports & Isolated Instances

- Native MCP port is controlled by `McpServerSettings.mcpServerPort` (default `64342`).
- `idea-psi-mcp` control plane port is controlled by `-Dagent.idea.control.port=<port>` (default `64344`, `0` disables).
- Any isolated test IDEA instance must use separate config, system, plugins, log directories, and ports — never point isolated tests at a shared developer endpoint.
