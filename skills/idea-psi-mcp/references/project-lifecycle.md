# Project Lifecycle & Safety Guards

> Window protection takes precedence: follow [Background Diagnostics & Window Protection](background-diagnostics.md). Agents must not force-open unopened projects into new IDE windows.

## Leases & Isolation

- `project_acquire` accepts `projectRoot`, `ownerId`, `probeFiles`, and `accessMode` (`"files"` by default).
- Canonical `realpath` deduplication preserves independent Git worktree identities — sibling worktrees sharing a Git common-dir are never merged into one project.
- Default resource admission guardrails:
  - Max 8–12 managed projects, max 2 concurrent cold-open/indexing startups (tightens to 1 under low headroom).
  - Linux cgroup v2 + PSI (`avg10`/`avg60`) aware memory headroom checks (4 GiB IDEA headroom, 8 GiB host `MemAvailable`; clean inactive file cache receives up to 50% credit only under low memory pressure).
  - Never raise IDE memory limits or bypass admission queues.

## Queue Reasons & Polling Budget

When a lease returns `QUEUED`, inspect `queueReason` and `blockingProjects`:
- `MANAGED_PROJECT_LIMIT`: Managed project pool is full.
- `PROJECT_STARTUP_IN_PROGRESS`: Another project is currently opening/indexing.
- `IDEA_MEMORY_HEADROOM` / `SYSTEM_MEMORY_LOW`: Memory admission threshold not met.

Poll the same `leaseId` at `retryAfterMs` (max ~60s queue wait or ~10m indexing wait). If the budget expires, fall back to text/shadow checks while keeping the lease rather than release/acquire looping.

## Safe Close Barriers

Leases expire after 30 minutes (renewed by `project_status`, never by `health`). An idle managed project is eligible for automatic close **only** when all conditions hold simultaneously:
1. Opened and managed by the current IDEA process (unknown ownership after restart is never auto-closed).
2. Zero active leases, and all leases released or expired for at least 60 seconds.
3. No manual human takeover (`AnActionListener`), no unsaved documents, no running tasks, no in-flight MCP/analysis calls (`CallBarrier`), and no loaded AI Assistant session ambiguity (`SessionCloseGuard`).

For explicit operator-authorized cleanup of post-restart orphan managed projects, use `agent_idea_project_reclaim(targetRoot, preview=true)` followed by `preview=false, expectedFingerprint=<value>`.
