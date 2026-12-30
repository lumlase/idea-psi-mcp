import { spawnSync } from "node:child_process";
import { existsSync, realpathSync } from "node:fs";
import path from "node:path";

export interface ExternalWorktreeInfo {
  readonly repoRoot?: string;
  readonly task?: string;
}

export interface WorkspaceBinding {
  readonly mode: "EXACT_PROJECT" | "BASE_REPO_READONLY" | "UNAVAILABLE";
  readonly ideaProjectPath?: string;
  readonly baseRepoPath?: string;
  readonly relPrefix: string;
  readonly isExactRepoProject: boolean;
  readonly externalTask?: string;
  readonly reason?: string;
}

export interface WorkspaceResolvers {
  realpath?: (p: string) => string;
  exists?: (p: string) => boolean;
  readExternalWorktreeInfo?: (cwd: string) => ExternalWorktreeInfo | null;
  readGitTopLevel?: (dir: string) => string | null;
  readGitMainWorktree?: (dir: string) => string | null;
}

const SHADOW_ELIGIBLE_EXTS = new Set([
  ".java",
  ".kt",
  ".kts",
  ".groovy",
  ".scala",
  ".ts",
  ".tsx",
  ".js",
  ".jsx",
  ".mjs",
  ".cjs",
  ".vue",
  ".py",
  ".rs",
  ".go",
  ".xml",
  ".json",
  ".yml",
  ".yaml",
  ".sql",
]);

function canonicalizePath(rawPath: string, resolvers: WorkspaceResolvers = {}): string {
  const abs = path.resolve(rawPath);
  const exists = resolvers.exists ?? existsSync;
  const rp = resolvers.realpath ?? ((p: string) => realpathSync(p));
  if (exists(abs)) {
    try {
      return path.resolve(rp(abs));
    } catch {
      return abs;
    }
  }
  return abs;
}

function isUnderDir(target: string, ancestor: string): boolean {
  return target === ancestor || target.startsWith(ancestor + path.sep);
}

function findLongestAncestorMatch(target: string, openProjects: readonly string[]): string | undefined {
  let best: string | undefined;
  for (const project of openProjects) {
    if (isUnderDir(target, project) && (!best || project.length > best.length)) {
      best = project;
    }
  }
  return best;
}

/**
 * Optional external worktree/overlay resolver hook.
 * If `AGENT_IDEA_WORKTREE_RESOLVER` is set, invokes `<resolver> task-info --path <cwd>`.
 */
export function defaultReadExternalWorktreeInfo(cwd: string): ExternalWorktreeInfo | null {
  const resolver = process.env.AGENT_IDEA_WORKTREE_RESOLVER?.trim();
  if (!resolver) return null;
  try {
    const proc = spawnSync(resolver, ["task-info", "--path", cwd], {
      encoding: "utf8",
      timeout: 1500,
    });
    if (proc.status !== 0) return null;
    const parsed = JSON.parse((proc.stdout ?? "").trim());
    if (!parsed || typeof parsed !== "object") return null;
    return {
      repoRoot: typeof parsed.repoRoot === "string" ? parsed.repoRoot : undefined,
      task: typeof parsed.task === "string" ? parsed.task : undefined,
    };
  } catch {
    return null;
  }
}

function defaultReadGitTopLevel(dir: string): string | null {
  try {
    const proc = spawnSync("git", ["-C", dir, "rev-parse", "--show-toplevel"], {
      encoding: "utf8",
      timeout: 1500,
    });
    if (proc.status !== 0) return null;
    return (proc.stdout ?? "").trim() || null;
  } catch {
    return null;
  }
}

function defaultReadGitMainWorktree(dir: string): string | null {
  try {
    const proc = spawnSync("git", ["-C", dir, "worktree", "list", "--porcelain"], {
      encoding: "utf8",
      timeout: 1500,
    });
    if (proc.status !== 0) return null;
    for (const line of (proc.stdout ?? "").split(/\r?\n/)) {
      if (line.startsWith("worktree ")) {
        const wt = line.slice("worktree ".length).trim();
        if (wt) return wt;
      }
    }
    return null;
  } catch {
    return null;
  }
}

/** Ensures a user-supplied file path stays strictly inside `workspaceRoot`. */
export function assertSafeWorkspacePath(workspaceRoot: string, rawPath: string): { absPath: string; relPath: string } {
  const rootCanon = canonicalizePath(workspaceRoot);
  const candidate = path.isAbsolute(rawPath) ? path.resolve(rawPath) : path.resolve(rootCanon, rawPath);
  const candidateCanon = canonicalizePath(candidate);
  if (!isUnderDir(candidateCanon, rootCanon)) {
    throw new Error(`path '${rawPath}' escapes workspace root`);
  }
  const relPath = path.relative(rootCanon, candidateCanon).replace(/\\/g, "/");
  return { absPath: candidateCanon, relPath };
}

/**
 * Resolves how `cwd` maps to currently open IntelliJ IDEA projects:
 * - `EXACT_PROJECT` when `cwd` sits inside an open IDEA project;
 * - `BASE_REPO_READONLY` when `cwd` is an unopened linked Git worktree or custom overlay
 *   whose base repository is open in IDEA;
 * - `UNAVAILABLE` otherwise.
 */
export function resolveIdeaWorkspaceBinding(
  cwd: string,
  openProjectsRaw: readonly string[],
  resolvers: WorkspaceResolvers = {},
): WorkspaceBinding {
  const openProjects = Array.from(
    new Set(
      openProjectsRaw
        .filter((p) => typeof p === "string" && p.trim().length > 0)
        .map((p) => canonicalizePath(p, resolvers)),
    ),
  );
  if (openProjects.length === 0) {
    return { mode: "UNAVAILABLE", relPrefix: "", isExactRepoProject: false, reason: "NO_OPEN_PROJECTS" };
  }

  const cwdCanon = canonicalizePath(cwd, resolvers);
  const readExt = resolvers.readExternalWorktreeInfo ?? defaultReadExternalWorktreeInfo;
  const readGitTop = resolvers.readGitTopLevel ?? defaultReadGitTopLevel;
  const readGitMain = resolvers.readGitMainWorktree ?? defaultReadGitMainWorktree;

  const extInfo = readExt(cwdCanon);
  if (extInfo?.repoRoot) {
    const baseRepo = canonicalizePath(extInfo.repoRoot, resolvers);
    const matched = findLongestAncestorMatch(baseRepo, openProjects);
    if (!matched) {
      return {
        mode: "UNAVAILABLE",
        relPrefix: "",
        isExactRepoProject: false,
        baseRepoPath: baseRepo,
        externalTask: extInfo.task,
        reason: "BASE_REPO_NOT_OPEN",
      };
    }
    const relPrefix = path.relative(matched, baseRepo).replace(/\\/g, "/");
    return {
      mode: "BASE_REPO_READONLY",
      ideaProjectPath: matched,
      baseRepoPath: baseRepo,
      relPrefix,
      isExactRepoProject: baseRepo === matched,
      externalTask: extInfo.task,
    };
  }

  const directMatch = findLongestAncestorMatch(cwdCanon, openProjects);
  if (directMatch) {
    const relPrefix = path.relative(directMatch, cwdCanon).replace(/\\/g, "/");
    const gitTop = readGitTop(cwdCanon);
    const gitTopCanon = gitTop ? canonicalizePath(gitTop, resolvers) : undefined;
    return {
      mode: "EXACT_PROJECT",
      ideaProjectPath: directMatch,
      baseRepoPath: gitTopCanon ?? directMatch,
      relPrefix,
      isExactRepoProject: gitTopCanon ? gitTopCanon === directMatch : relPrefix === "",
    };
  }

  const mainWorktree = readGitMain(cwdCanon);
  if (mainWorktree) {
    const baseRepo = canonicalizePath(mainWorktree, resolvers);
    const matched = findLongestAncestorMatch(baseRepo, openProjects);
    if (matched) {
      const gitTop = readGitTop(cwdCanon);
      const wtRel = gitTop ? path.relative(canonicalizePath(gitTop, resolvers), cwdCanon).replace(/\\/g, "/") : "";
      const baseRel = path.relative(matched, baseRepo).replace(/\\/g, "/");
      const relPrefix = [baseRel, wtRel].filter(Boolean).join("/");
      return {
        mode: "BASE_REPO_READONLY",
        ideaProjectPath: matched,
        baseRepoPath: baseRepo,
        relPrefix,
        isExactRepoProject: baseRepo === matched,
      };
    }
  }

  return { mode: "UNAVAILABLE", relPrefix: "", isExactRepoProject: false, reason: "NO_MATCHING_OPEN_PROJECT" };
}

/** Converts a workspace-relative or absolute path into an IDEA project-relative POSIX path. */
export function toIdeaRelativePath(cwd: string, rawPath: string, binding: WorkspaceBinding): string {
  const { relPath } = assertSafeWorkspacePath(cwd, rawPath);
  const parts = [binding.relPrefix, relPath].filter((s) => s && s !== ".");
  return parts.join("/").replace(/\/+/g, "/");
}

/** Collects git-modified and untracked source files under `cwd` suitable for shadow diagnostics. */
export function collectGitDiffCandidateFiles(cwd: string, maxFiles = 8): string[] {
  const out: string[] = [];
  const seen = new Set<string>();
  const add = (rel: string) => {
    const clean = rel.trim().replace(/\\/g, "/").replace(/^\.\//, "");
    if (!clean || seen.has(clean)) return;
    const ext = path.extname(clean).toLowerCase();
    if (!SHADOW_ELIGIBLE_EXTS.has(ext)) return;
    if (!existsSync(path.resolve(cwd, clean))) return;
    seen.add(clean);
    out.push(clean);
  };

  for (const args of [
    ["-C", cwd, "diff", "--name-only", "--diff-filter=ACMR", "HEAD"],
    ["-C", cwd, "ls-files", "--others", "--exclude-standard"],
  ]) {
    try {
      const proc = spawnSync("git", args, { encoding: "utf8", timeout: 2500 });
      if (proc.status !== 0) continue;
      for (const line of (proc.stdout ?? "").split(/\r?\n/)) {
        if (out.length >= maxFiles) return out;
        add(line);
      }
    } catch {
      // ignore git unavailable
    }
  }
  return out;
}
