# Background Diagnostics, Window Protection & Shadow PSI

When IntelliJ IDEA is shared between an interactive developer (local or Remote Development) and AI agents, agent leases and queries must never open unexpected windows, steal focus, replace the active project window, or spawn hidden IDE instances.

## Verify Runtime Policy First

Starting in `0.1.39`, `idea_control.health` returns `projectOpeningPolicy="EXISTING_PROJECTS_ONLY"`. Verify this field at runtime rather than assuming it from source or version notes.

## Default Binding & Window Protection Rules

1. Always pass `accessMode: "files"` on `project_acquire` with the exact Git/worktree root, unique `ownerId`, and existing `probeFiles`.
2. Before requesting full semantic diagnostics, inspect `idea_control.projects()` or `health().openProjects`. Call `project_require_semantic` only if the exact target root is already open.
3. If the target worktree is not open, keep the file lease. The plugin returns `accessMode="files"`, `semanticReady=false`, and `fallbackReason="BACKGROUND_PROJECT_NOT_OPEN"` along with `openProjects`. Do not loop release/acquire or retry semantic upgrades blindly.
4. Once a human explicitly opens the target project, upgrade the existing lease to recover full background diagnostics. Releasing an agent lease never closes a human-opened project.

## Unopened Worktrees & Overlay Mounts: Shadow PSI & Physical PSI

- When editing files in an unopened linked Git worktree or copy-on-write/overlay mount, keep window protection intact and call `shadow_diagnostics` / `shadow_diagnostics_many` (or CLI `idea-psi-shadow --git-diff`) against an already-open base project of the same repository.
- Shadow diagnostics create an isolated in-memory `PsiFile` via `PsiFileFactory` inheriting the base project's module & dependency classpath, returning `ERROR`/`WARNING` highlights while guaranteeing `mode="IN_MEMORY_SHADOW"`, `physicalFileModified=false`, and `crossFileOverlaySupported=false`.
- **Precision boundary**: Shadow PSI validates single-file syntax, types, and resolved base dependencies. If your change introduces cross-file symbol changes across multiple files or the file is unbound (`moduleBound=false`), verify with your full compiler / build pipeline before claiming full closure pass.
- **Zero-transfer Physical PSI (`0.1.54+`)**: When the file lives directly in an already-open exact project with no conflicting unsaved editor buffers, omit `content` (CLI `--physical`) to run `OPEN_PROJECT_PSI` directly without shipping file text over HTTP. Never omit `content` for unopened worktrees or overlay mounts where disk contents differ from the open base project.
