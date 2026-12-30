import { existsSync, readFileSync, statSync } from "node:fs";
import type { IdeaMcpClient } from "./client.ts";
import {
  assertSafeWorkspacePath,
  collectGitDiffCandidateFiles,
  toIdeaRelativePath,
  type WorkspaceBinding,
} from "./workspace.ts";

const MAX_SHADOW_SINGLE_BYTES = 256 * 1024;
const MAX_SHADOW_TOTAL_BYTES = 1024 * 1024;

export interface SemanticRegistrationSummary {
  readonly available: boolean;
  readonly mode: WorkspaceBinding["mode"];
  readonly ideaProjectPath?: string;
  readonly pluginVersion?: string;
  readonly registeredTools: readonly string[];
  readonly reason?: string;
}

function summarizePayload(payload: any, maxChars = 16_000): any {
  const json = typeof payload === "string" ? payload : JSON.stringify(payload);
  if (json.length <= maxChars) return payload;
  return { truncated: true, originalChars: json.length, preview: json.slice(0, maxChars) };
}

function summarizeCallHierarchy(payload: any, maxChars = 16_000): any {
  if (!payload || typeof payload !== "object") return payload;
  const full = JSON.stringify(payload);
  if (full.length <= maxChars) return payload;
  const base: Record<string, any> = {
    ok: payload.ok,
    complete: payload.complete,
    truncated: true,
    summaryTruncated: true,
    originalChars: full.length,
    reason: payload.reason ?? "PAYLOAD_SUMMARIZED_FOR_CONTEXT",
    direction: payload.direction,
    depth: payload.depth,
    scope: payload.scope,
    root: payload.root,
    nodeCount: payload.nodeCount,
    edgeCount: payload.edgeCount,
    entryPoints: Array.isArray(payload.entryPoints) ? payload.entryPoints.slice(0, 20) : payload.entryPoints,
    leafCallees: Array.isArray(payload.leafCallees) ? payload.leafCallees.slice(0, 20) : payload.leafCallees,
    relatedTests: Array.isArray(payload.relatedTests) ? payload.relatedTests.slice(0, 20) : payload.relatedTests,
    elapsedMs: payload.elapsedMs,
  };
  const rawNodes = Array.isArray(payload.nodes) ? payload.nodes : [];
  const rawEdges = Array.isArray(payload.edges) ? payload.edges : [];
  const compactEdges = rawEdges.map((edge: any) => {
    if (!edge || typeof edge !== "object") return edge;
    const { lineText: _drop, ...rest } = edge;
    return rest;
  });
  for (const keepNodes of [rawNodes.length, 40, 20, 10, 5, 0]) {
    for (const useCompactEdges of [false, true]) {
      const edgeSrc = useCompactEdges ? compactEdges : rawEdges;
      for (const keepEdges of [edgeSrc.length, 40, 20, 10, 5, 0]) {
        const candidate = {
          ...base,
          nodes: rawNodes.slice(0, keepNodes),
          edges: edgeSrc.slice(0, keepEdges),
          ...(keepNodes < rawNodes.length ? { nodesShown: keepNodes } : {}),
          ...(keepEdges < rawEdges.length ? { edgesShown: keepEdges } : {}),
        };
        if (JSON.stringify(candidate).length <= maxChars) return candidate;
      }
    }
  }
  return { ...base, nodes: [], edges: [], nodesShown: 0, edgesShown: 0 };
}

function summarizeTypeHierarchy(payload: any, maxChars = 16_000): any {
  if (!payload || typeof payload !== "object") return payload;
  const full = JSON.stringify(payload);
  if (full.length <= maxChars) return payload;
  const base: Record<string, any> = {
    ok: payload.ok,
    complete: payload.complete,
    truncated: true,
    summaryTruncated: true,
    originalChars: full.length,
    reason: payload.reason ?? "PAYLOAD_SUMMARIZED_FOR_CONTEXT",
    direction: payload.direction,
    depth: payload.depth,
    root: payload.root,
    nodeCount: payload.nodeCount,
    edgeCount: payload.edgeCount,
    elapsedMs: payload.elapsedMs,
  };
  const rawNodes = Array.isArray(payload.nodes) ? payload.nodes : [];
  const rawEdges = Array.isArray(payload.edges) ? payload.edges : [];
  for (const keepNodes of [rawNodes.length, 40, 20, 10, 5, 0]) {
    for (const keepEdges of [rawEdges.length, 40, 20, 10, 5, 0]) {
      const candidate = {
        ...base,
        nodes: rawNodes.slice(0, keepNodes),
        edges: rawEdges.slice(0, keepEdges),
        ...(keepNodes < rawNodes.length ? { nodesShown: keepNodes } : {}),
        ...(keepEdges < rawEdges.length ? { edgesShown: keepEdges } : {}),
      };
      if (JSON.stringify(candidate).length <= maxChars) return candidate;
    }
  }
  return { ...base, nodes: [], edges: [], nodesShown: 0, edgesShown: 0 };
}

function compareSemver(version: string | undefined, target: [number, number, number]): boolean {
  if (!version) return false;
  const parts = version
    .trim()
    .split(".")
    .map((s) => Number.parseInt(s, 10));
  if (parts.length < 3 || parts.some((n) => !Number.isFinite(n))) return false;
  for (let i = 0; i < 3; i++) {
    if (parts[i]! > target[i]!) return true;
    if (parts[i]! < target[i]!) return false;
  }
  return true;
}

function readUtf8Checked(absPath: string, maxBytes: number): { content: string; bytes: number } {
  if (!existsSync(absPath)) throw new Error(`file does not exist: ${absPath}`);
  const st = statSync(absPath);
  if (!st.isFile()) throw new Error(`not a regular file: ${absPath}`);
  if (st.size > maxBytes) {
    throw new Error(`file exceeds ${maxBytes} bytes limit (${st.size} bytes)`);
  }
  const buf = readFileSync(absPath);
  if (buf.includes(0)) throw new Error(`binary file rejected: ${absPath}`);
  return { content: buf.toString("utf8"), bytes: buf.length };
}

export function registerIdeaSemanticTools(
  pi: any,
  client: IdeaMcpClient,
  options: {
    cwd: string;
    binding: WorkspaceBinding;
    pluginVersion?: string;
    controlTools: ReadonlySet<string>;
    readOnly?: boolean;
  },
): SemanticRegistrationSummary {
  const { cwd, binding, pluginVersion, controlTools } = options;
  if (binding.mode === "UNAVAILABLE" || !binding.ideaProjectPath) {
    return {
      available: false,
      mode: binding.mode,
      pluginVersion,
      registeredTools: [],
      reason: binding.reason ?? "IDEA_PROJECT_UNAVAILABLE",
    };
  }

  const ideaProjectPath = binding.ideaProjectPath;
  const isBaseReadOnly = binding.mode === "BASE_REPO_READONLY";
  const supportsSymbolName = compareSemver(pluginVersion, [0, 1, 52]);
  const supportsContextScope = compareSemver(pluginVersion, [0, 1, 53]);
  const supportsHierarchyScope = compareSemver(pluginVersion, [0, 1, 54]);
  const supportsPhysicalShadow = compareSemver(pluginVersion, [0, 1, 54]);
  const registeredTools: string[] = [];

  const wrap = (payload: Record<string, unknown>, isError = false) => ({
    content: [{ type: "text", text: JSON.stringify(payload, null, 2) }],
    details: payload,
    isError,
  });

  const resolveRel = (rawPath: string) => toIdeaRelativePath(cwd, rawPath, binding);

  const normalizePrefix = (rawPrefix?: string): string | undefined => {
    const trimmed = rawPrefix?.trim().replace(/\\/g, "/").replace(/^\/+|\/+$/g, "");
    if (!trimmed) return binding.relPrefix || undefined;
    if (binding.relPrefix && !trimmed.startsWith(binding.relPrefix + "/") && trimmed !== binding.relPrefix) {
      return `${binding.relPrefix}/${trimmed}`.replace(/\/+/g, "/");
    }
    return trimmed;
  };

  // 1. idea_file_outline (single or 1-8 files)
  if (controlTools.has("file_outline_readonly")) {
    pi.registerTool({
      name: "idea_file_outline",
      label: "IDEA File Outline",
      description:
        "Return PSI structural outline (classes, methods, fields, signatures, line ranges) for 1 file or 1-8 files without reading full file text.",
      parameters: {
        type: "object",
        properties: {
          filePath: { type: "string", description: "Workspace-relative or absolute path for single-file outline" },
          files: {
            type: "array",
            items: { type: "string" },
            minItems: 1,
            maxItems: 8,
            description: "1-8 workspace paths for parallel batch outline",
          },
          useLocalContent: {
            type: "boolean",
            description: "Send local file text for shadow PSI outline (defaults to true in unopened worktrees)",
          },
        },
      },
      async execute(_id: string, params: { filePath?: string; files?: string[]; useLocalContent?: boolean }) {
        try {
          const sendContent = params.useLocalContent ?? isBaseReadOnly;
          if (Array.isArray(params.files) && params.files.length > 0) {
            if (params.files.length > 8) return wrap({ error: "files accepts at most 8 paths" }, true);
            if (controlTools.has("file_outline_many")) {
              const items = params.files.map((f) => {
                const { absPath } = assertSafeWorkspacePath(cwd, f);
                const rel = resolveRel(f);
                return sendContent
                  ? { filePath: rel, content: readUtf8Checked(absPath, MAX_SHADOW_SINGLE_BYTES).content }
                  : { filePath: rel };
              });
              const res = await client.callControl("file_outline_many", { projectPath: ideaProjectPath, files: items });
              return wrap(summarizePayload(res.payload), res.isError);
            }
            const results = await Promise.all(
              params.files.map(async (f) => {
                const { absPath } = assertSafeWorkspacePath(cwd, f);
                const rel = resolveRel(f);
                const args: Record<string, unknown> = {
                  projectPath: ideaProjectPath,
                  filePath: rel,
                  ...(sendContent ? { content: readUtf8Checked(absPath, MAX_SHADOW_SINGLE_BYTES).content } : {}),
                };
                const r = await client.callControl("file_outline_readonly", args);
                return { filePath: rel, ...r.payload };
              }),
            );
            return wrap(summarizePayload({ ok: true, results }));
          }
          if (!params.filePath?.trim()) {
            return wrap({ error: "Either filePath or files is required" }, true);
          }
          const { absPath } = assertSafeWorkspacePath(cwd, params.filePath);
          const rel = resolveRel(params.filePath);
          const args: Record<string, unknown> = {
            projectPath: ideaProjectPath,
            filePath: rel,
            ...(sendContent ? { content: readUtf8Checked(absPath, MAX_SHADOW_SINGLE_BYTES).content } : {}),
          };
          const res = await client.callControl("file_outline_readonly", args);
          return wrap(summarizePayload(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_file_outline");
  }

  // 2. idea_symbol_body (single or batch 1-8 symbols)
  if (controlTools.has("symbol_body_readonly")) {
    pi.registerTool({
      name: "idea_symbol_body",
      label: "IDEA Symbol Body",
      description:
        "Extract exact declaration source block and doc comments by (line, column), symbolName (including Enclosing.member), or symbols[] (1-8 batch).",
      parameters: {
        type: "object",
        properties: {
          filePath: { type: "string", description: "Workspace-relative or absolute file path" },
          symbolName: { type: "string", description: "Symbol name or Enclosing.member" },
          symbols: {
            type: "array",
            items: { type: "string" },
            minItems: 1,
            maxItems: 8,
            description: "1-8 symbol names in the same file fetched in one JSON-RPC batch",
          },
          line: { type: "integer", description: "1-based line number (when symbolName omitted)" },
          column: { type: "integer", description: "1-based column number (when symbolName omitted)" },
          includeComments: { type: "boolean", description: "Include leading doc comments (default true)" },
          useLocalContent: { type: "boolean", description: "Send local text for shadow PSI body extraction" },
        },
        required: ["filePath"],
      },
      async execute(
        _id: string,
        params: {
          filePath: string;
          symbolName?: string;
          symbols?: string[];
          line?: number;
          column?: number;
          includeComments?: boolean;
          useLocalContent?: boolean;
        },
      ) {
        try {
          const { absPath } = assertSafeWorkspacePath(cwd, params.filePath);
          const rel = resolveRel(params.filePath);
          const sendContent = params.useLocalContent ?? isBaseReadOnly;
          const content = sendContent ? readUtf8Checked(absPath, MAX_SHADOW_SINGLE_BYTES).content : undefined;

          if (Array.isArray(params.symbols) && params.symbols.length > 0) {
            if (params.symbols.length > 8) return wrap({ error: "symbols accepts at most 8 items" }, true);
            const calls = params.symbols.map((sym) => ({
              name: "symbol_body_readonly",
              arguments: {
                projectPath: ideaProjectPath,
                filePath: rel,
                symbolName: sym,
                ...(params.includeComments !== undefined ? { includeComments: params.includeComments } : {}),
                ...(content !== undefined ? { content } : {}),
              },
            }));
            const batchResults = await client.callControlBatch(calls);
            return wrap(
              summarizePayload({
                ok: batchResults.every((r) => !r.isError),
                filePath: rel,
                results: batchResults.map((r, i) => ({ symbol: params.symbols![i], isError: r.isError, ...r.payload })),
              }),
              batchResults.some((r) => r.isError),
            );
          }

          const args: Record<string, unknown> = {
            projectPath: ideaProjectPath,
            filePath: rel,
            ...(params.symbolName ? { symbolName: params.symbolName } : {}),
            ...(params.line !== undefined ? { line: params.line } : {}),
            ...(params.column !== undefined ? { column: params.column } : {}),
            ...(params.includeComments !== undefined ? { includeComments: params.includeComments } : {}),
            ...(content !== undefined ? { content } : {}),
          };
          const res = await client.callControl("symbol_body_readonly", args);
          return wrap(summarizePayload(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_symbol_body");
  }

  // 3. idea_symbol_context
  if (controlTools.has("symbol_context_readonly")) {
    pi.registerTool({
      name: "idea_symbol_context",
      label: "IDEA Symbol Context",
      description:
        "Inspect a symbol's declaration, direct PSI references, implementations/overrides, and related tests without acquiring a lease.",
      parameters: {
        type: "object",
        properties: {
          filePath: { type: "string" },
          symbolName: { type: "string", description: "Symbol name or Enclosing.member (0.1.52+)" },
          line: { type: "integer", description: "1-based line number" },
          column: { type: "integer", description: "1-based column number" },
          pathPrefix: { type: "string", description: "Optional directory scope prefix" },
          excludeTests: { type: "boolean", description: "Exclude test files from references" },
          maxResults: { type: "integer", description: "1-100 (default 50)" },
        },
        required: ["filePath"],
      },
      async execute(
        _id: string,
        params: {
          filePath: string;
          symbolName?: string;
          line?: number;
          column?: number;
          pathPrefix?: string;
          excludeTests?: boolean;
          maxResults?: number;
        },
      ) {
        try {
          const rel = resolveRel(params.filePath);
          const prefix = normalizePrefix(params.pathPrefix);
          const args: Record<string, unknown> = {
            projectPath: ideaProjectPath,
            filePath: rel,
            ...(params.symbolName && supportsSymbolName ? { symbolName: params.symbolName } : {}),
            ...(params.line !== undefined ? { line: params.line } : {}),
            ...(params.column !== undefined ? { column: params.column } : {}),
            ...(params.maxResults !== undefined ? { maxResults: params.maxResults } : {}),
            ...(supportsContextScope && prefix ? { pathPrefix: prefix } : {}),
            ...(supportsContextScope && params.excludeTests !== undefined ? { excludeTests: params.excludeTests } : {}),
          };
          const res = await client.callControl("symbol_context_readonly", args);
          return wrap(summarizePayload(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_symbol_context");
  }

  // 4. idea_change_impact (call hierarchy incoming/outgoing/both with auto context summarization)
  if (controlTools.has("call_hierarchy_readonly")) {
    pi.registerTool({
      name: "idea_change_impact",
      label: "IDEA Call Hierarchy & Impact",
      description:
        "Trace 1-3 level PSI call hierarchy (incoming callers, outgoing callees, or both) with automatic context-safe summarization.",
      parameters: {
        type: "object",
        properties: {
          filePath: { type: "string" },
          symbolName: { type: "string", description: "Method/function name or Enclosing.member (0.1.52+)" },
          line: { type: "integer" },
          column: { type: "integer" },
          direction: { type: "string", enum: ["incoming", "outgoing", "both"], description: "Default incoming" },
          depth: { type: "integer", description: "Traversal depth 1-3 (default 2)" },
          pathPrefix: { type: "string" },
          excludeTests: { type: "boolean" },
        },
        required: ["filePath"],
      },
      async execute(
        _id: string,
        params: {
          filePath: string;
          symbolName?: string;
          line?: number;
          column?: number;
          direction?: "incoming" | "outgoing" | "both";
          depth?: number;
          pathPrefix?: string;
          excludeTests?: boolean;
        },
      ) {
        try {
          const rel = resolveRel(params.filePath);
          const prefix = normalizePrefix(params.pathPrefix);
          const args: Record<string, unknown> = {
            projectPath: ideaProjectPath,
            filePath: rel,
            direction: params.direction ?? "incoming",
            depth: Math.min(Math.max(params.depth ?? 2, 1), 3),
            ...(params.symbolName && supportsSymbolName ? { symbolName: params.symbolName } : {}),
            ...(params.line !== undefined ? { line: params.line } : {}),
            ...(params.column !== undefined ? { column: params.column } : {}),
            ...(supportsHierarchyScope && prefix ? { pathPrefix: prefix } : {}),
            ...(supportsHierarchyScope && params.excludeTests !== undefined
              ? { excludeTests: params.excludeTests }
              : {}),
          };
          const res = await client.callControl("call_hierarchy_readonly", args);
          return wrap(summarizeCallHierarchy(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_change_impact");
  }

  // 5. idea_type_hierarchy
  if (controlTools.has("type_hierarchy_readonly")) {
    pi.registerTool({
      name: "idea_type_hierarchy",
      label: "IDEA Type Hierarchy",
      description:
        "Inspect 1-3 level PSI supertypes, subtypes, or both for a class/interface with automatic context-safe summarization.",
      parameters: {
        type: "object",
        properties: {
          filePath: { type: "string" },
          symbolName: { type: "string" },
          line: { type: "integer" },
          column: { type: "integer" },
          direction: { type: "string", enum: ["supertypes", "subtypes", "both"], description: "Default both" },
          depth: { type: "integer", description: "1-3 (default 2)" },
          pathPrefix: { type: "string" },
          excludeTests: { type: "boolean" },
        },
        required: ["filePath"],
      },
      async execute(
        _id: string,
        params: {
          filePath: string;
          symbolName?: string;
          line?: number;
          column?: number;
          direction?: "supertypes" | "subtypes" | "both";
          depth?: number;
          pathPrefix?: string;
          excludeTests?: boolean;
        },
      ) {
        try {
          const rel = resolveRel(params.filePath);
          const prefix = normalizePrefix(params.pathPrefix);
          const args: Record<string, unknown> = {
            projectPath: ideaProjectPath,
            filePath: rel,
            direction: params.direction ?? "both",
            depth: Math.min(Math.max(params.depth ?? 2, 1), 3),
            ...(params.symbolName && supportsSymbolName ? { symbolName: params.symbolName } : {}),
            ...(params.line !== undefined ? { line: params.line } : {}),
            ...(params.column !== undefined ? { column: params.column } : {}),
            ...(supportsHierarchyScope && prefix ? { pathPrefix: prefix } : {}),
            ...(supportsHierarchyScope && params.excludeTests !== undefined
              ? { excludeTests: params.excludeTests }
              : {}),
          };
          const res = await client.callControl("type_hierarchy_readonly", args);
          return wrap(summarizeTypeHierarchy(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_type_hierarchy");
  }

  // 6. idea_search_symbol
  if (controlTools.has("symbol_search_readonly")) {
    pi.registerTool({
      name: "idea_search_symbol",
      label: "IDEA Symbol Search",
      description: "Fast lease-free IntelliJ IDEA symbol index search with optional directory scoping and timeout guard.",
      parameters: {
        type: "object",
        properties: {
          query: { type: "string", description: "Symbol name or camel-case query" },
          pathPrefix: { type: "string", description: "Optional directory scope prefix" },
          maxResults: { type: "integer", description: "1-100 (default 30)" },
          timeoutMs: { type: "integer", description: "100-10000 ms" },
        },
        required: ["query"],
      },
      async execute(
        _id: string,
        params: { query: string; pathPrefix?: string; maxResults?: number; timeoutMs?: number },
      ) {
        try {
          const prefix = normalizePrefix(params.pathPrefix);
          const args: Record<string, unknown> = {
            projectPath: ideaProjectPath,
            q: params.query,
            ...(prefix ? { pathPrefix: prefix } : {}),
            ...(params.maxResults !== undefined ? { maxResults: params.maxResults } : {}),
            ...(supportsContextScope && params.timeoutMs !== undefined ? { timeoutMs: params.timeoutMs } : {}),
          };
          const res = await client.callControl("symbol_search_readonly", args);
          return wrap(summarizePayload(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_search_symbol");
  }

  // 7. idea_shadow_check (Shadow PSI & 0.1.54+ zero-transfer Physical PSI)
  if (controlTools.has("shadow_diagnostics")) {
    pi.registerTool({
      name: "idea_shadow_check",
      label: "IDEA Shadow / Physical PSI Check",
      description:
        "Run zero-disk IntelliJ IDEA PSI diagnostics on 1-8 files (or auto-discovered git diff files). Uses in-memory Shadow PSI for unopened worktrees and optional zero-transfer Physical PSI (useLocalContent=false) on 0.1.54+ open exact projects.",
      parameters: {
        type: "object",
        properties: {
          files: {
            type: "array",
            items: { type: "string" },
            maxItems: 8,
            description: "Workspace file paths (omit to auto-check up to 8 git-modified files)",
          },
          errorsOnly: { type: "boolean", description: "Return only ERROR diagnostics (default false)" },
          useLocalContent: {
            type: "boolean",
            description: "Send local file text (true=IN_MEMORY_SHADOW_PSI; false=OPEN_PROJECT_PSI on 0.1.54+ open exact project)",
          },
        },
      },
      async execute(_id: string, params?: { files?: string[]; errorsOnly?: boolean; useLocalContent?: boolean }) {
        try {
          const targetFiles =
            Array.isArray(params?.files) && params.files.length > 0
              ? params.files
              : collectGitDiffCandidateFiles(cwd, 8);
          if (targetFiles.length === 0) {
            return wrap({ ok: true, filesChecked: 0, message: "No modified eligible source files found" });
          }
          if (targetFiles.length > 8) {
            return wrap({ error: "files accepts at most 8 paths per call" }, true);
          }
          const allowPhysical = !isBaseReadOnly && supportsPhysicalShadow && params?.useLocalContent === false;
          let totalBytes = 0;
          const prepared = targetFiles.map((f) => {
            const { absPath } = assertSafeWorkspacePath(cwd, f);
            const rel = resolveRel(f);
            if (allowPhysical) {
              return { filePath: rel };
            }
            const { content, bytes } = readUtf8Checked(absPath, MAX_SHADOW_SINGLE_BYTES);
            totalBytes += bytes;
            if (totalBytes > MAX_SHADOW_TOTAL_BYTES) {
              throw new Error(`total shadow payload exceeds ${MAX_SHADOW_TOTAL_BYTES} bytes`);
            }
            return { filePath: rel, content };
          });

          if (prepared.length === 1) {
            const one = prepared[0]!;
            const res = await client.callControl("shadow_diagnostics", {
              projectPath: ideaProjectPath,
              filePath: one.filePath,
              ...(one.content !== undefined ? { content: one.content } : {}),
              ...(params?.errorsOnly !== undefined ? { errorsOnly: params.errorsOnly } : {}),
            });
            return wrap(summarizePayload(res.payload), res.isError);
          }

          if (controlTools.has("shadow_diagnostics_many")) {
            const res = await client.callControl("shadow_diagnostics_many", {
              projectPath: ideaProjectPath,
              files: prepared,
              ...(params?.errorsOnly !== undefined ? { errorsOnly: params.errorsOnly } : {}),
            });
            return wrap(summarizePayload(res.payload), res.isError);
          }

          const results = await Promise.all(
            prepared.map(async (item) => {
              const r = await client.callControl("shadow_diagnostics", {
                projectPath: ideaProjectPath,
                filePath: item.filePath,
                ...(item.content !== undefined ? { content: item.content } : {}),
                ...(params?.errorsOnly !== undefined ? { errorsOnly: params.errorsOnly } : {}),
              });
              return { filePath: item.filePath, ...r.payload };
            }),
          );
          return wrap(summarizePayload({ ok: true, results }));
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_shadow_check");
  }

  // 8. idea_optimize_imports (only when writable and exact project)
  if (!options.readOnly && !isBaseReadOnly) {
    pi.registerTool({
      name: "idea_optimize_imports",
      label: "IDEA Optimize Imports",
      description: "Remove unused imports and sort imports on specific project files via IntelliJ IDEA.",
      parameters: {
        type: "object",
        properties: {
          files: {
            type: "array",
            items: { type: "string" },
            minItems: 1,
            maxItems: 16,
          },
        },
        required: ["files"],
      },
      async execute(_id: string, params: { files: string[] }) {
        try {
          const relFiles = params.files.map((f) => resolveRel(f));
          const res = await client.callNative(
            "optimize_imports",
            { files: relFiles },
            { projectPath: ideaProjectPath, readOnly: false, fallbackRouter: true },
          );
          return wrap(summarizePayload(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_optimize_imports");
  }

  // 9. idea_control_capabilities
  if (controlTools.has("capabilities")) {
    pi.registerTool({
      name: "idea_control_capabilities",
      label: "IDEA Capabilities",
      description: "Query available native IDEA DIRECT/ROUTER tools or inspect a specific tool's full JSON inputSchema.",
      parameters: {
        type: "object",
        properties: {
          q: { type: "string", description: "Case-insensitive substring filter (mutually exclusive with toolName)" },
          toolName: { type: "string", description: "Exact native tool name to inspect full inputSchema" },
        },
      },
      async execute(_id: string, params?: { q?: string; toolName?: string }) {
        try {
          const res = await client.callControl("capabilities", {
            ...(params?.q ? { q: params.q } : {}),
            ...(params?.toolName ? { toolName: params.toolName } : {}),
          });
          return wrap(summarizePayload(res.payload), res.isError);
        } catch (err) {
          return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
        }
      },
    });
    registeredTools.push("idea_control_capabilities");
  }

  return {
    available: true,
    mode: binding.mode,
    ideaProjectPath,
    pluginVersion,
    registeredTools,
  };
}
