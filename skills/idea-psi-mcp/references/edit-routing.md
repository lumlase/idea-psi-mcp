# Edit Routing (IDEA MCP vs Fast Apply / Native Edit)

IDEA MCP owns project binding, code search, exact patching, symbol refactoring, and semantic diagnostics. External Fast Apply / native edit tools are merge-writers for already-bound files — they never bypass leases or replace semantic diagnostics.

## First-Choice Write Tool Matrix

After holding a valid lease (`fileReadReady=true`) or verifying read-only boundaries, choose the write path cleanly:

| Task | Primary Tool | Condition / Guardrail |
| --- | --- | --- |
| Small exact patch, single-line fix, localized edit | IDEA `apply_patch` (or `idea_control` `file_replace`) | Exact match / CAS SHA-256 available |
| New file when exact target root is open as its own IDEA project | IDEA `create_new_file` | `projectPath == exact target root`, relative `pathInProject`, `overwrite=false` |
| New file when target root is **not** open as its own project | Client native `write` | Pass verified absolute path inside target worktree; never write through another open project |
| Symbol rename or signature-aware refactor | IDEA `rename_refactoring` (`preview=true` first) | Never guess identifiers with text search/replace or Fast Apply |
| Large existing file (>=300 lines) with scattered edits | Client Fast Apply or native structured edit | Valid lease held; target path stays inside `projectRoot` |
| `apply_patch` fails once on context match | Re-read file, retry once or fall back to client edit | Never run parallel writes on the same file |

## Hard Guardrails

1. Start code discovery with IDEA search/PSI tools (`search_symbol`, `file_outline_readonly`, `symbol_body_readonly`) rather than blind full-file shell reads.
2. `semanticReady=false` or `ANALYSIS_PENDING` is **not** a reason to abandon IDEA file tools or claim diagnostics passed.
3. Never run parallel writes (`apply_patch` + native edit/Fast Apply) on the same file in the same turn.
4. After any write, verify with `shadow_diagnostics` / `agent_idea_project_status` / `get_file_problems` (and `git diff -- <file>` if a timeout or disconnect occurred).
5. On a second consecutive IDEA transport failure, pause IDEA calls for 60s, fall back to native tools, and explicitly record that IDEA semantic diagnostics were not executed.
