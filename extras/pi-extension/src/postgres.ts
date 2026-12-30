import path from "node:path";
import type { IdeaMcpClient } from "./client.ts";

const MAX_OUTPUT_CHARS = 24_576;
const META_CACHE_LIMIT = 64;
const META_CACHE_TTL_MS = 30_000;

const MUTATING_SQL_KEYWORDS =
  /\b(?:INSERT|UPDATE|DELETE|MERGE|UPSERT|DROP|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|COPY|CALL|DO|EXECUTE|VACUUM|REINDEX|CLUSTER|LOCK\s+TABLE|SET\s+ROLE|SET\s+SESSION)\b/i;

interface MetadataCacheEntry {
  readonly payload: any;
  readonly expiresAt: number;
}

interface MetaFetchOutcome {
  readonly payload: any;
  readonly isError: boolean;
}

export interface PostgresRegistrationSummary {
  readonly available: boolean;
  readonly projectPath?: string;
  readonly registeredTools: readonly string[];
  readonly reason?: string;
}

/**
 * Strips SQL comments and string literals before checking for mutating keywords
 * or stacked statements, ensuring read-only mode only allows a single read query.
 */
export function isReadOnlySqlStatement(rawSql: string): boolean {
  if (typeof rawSql !== "string") return false;
  let cleaned = rawSql
    .replace(/'(?:''|[^'])*'/g, "''")
    .replace(/\/\*[\s\S]*?\*\//g, " ")
    .replace(/--[^\n]*/g, " ")
    .trim();

  if (!cleaned) return false;
  if (cleaned.endsWith(";")) {
    cleaned = cleaned.slice(0, -1).trim();
  }
  if (!cleaned || cleaned.includes(";")) return false;
  if (!/^(?:SELECT|EXPLAIN|SHOW|WITH)\b/i.test(cleaned)) return false;
  if (MUTATING_SQL_KEYWORDS.test(cleaned)) return false;
  if (/\bINTO\s+OUTFILE\b/i.test(cleaned) || /\bSELECT\b[\s\S]*?\bINTO\b/i.test(cleaned)) return false;
  return true;
}

/**
 * Returns true if the target connection/database/schema looks like a protected production
 * database where mutating SQL is always blocked regardless of `confirmWrite`.
 *
 * Additional protected database/schema names can be configured via `AGENT_IDEA_PROTECTED_DBS`
 * (comma-separated, case-insensitive).
 */
export function isProtectedDatabaseTarget(
  connectionId: string,
  databaseName: string,
  schemaName: string,
  extraProtectedRaw = process.env.AGENT_IDEA_PROTECTED_DBS ?? "",
): boolean {
  const extraProtected = new Set(
    extraProtectedRaw
      .split(",")
      .map((s) => s.trim().toLowerCase())
      .filter(Boolean),
  );
  const tokens = [connectionId, databaseName, schemaName].map((s) => String(s ?? "").trim().toLowerCase());
  const nonProdHint = (s: string) => /(?:^|[_-])(?:dev|test|local|sandbox|staging)(?:[_-]|$)/.test(s);
  for (const t of tokens) {
    if (!t) continue;
    if (extraProtected.has(t)) return true;
    if (nonProdHint(t)) continue;
    if (/(?:^|[_-])prod(?:uction)?(?:[_-]|$)/.test(t)) return true;
  }
  return false;
}

function boundOutput(payload: any): { data: any; truncated: boolean } {
  const json = typeof payload === "string" ? payload : JSON.stringify(payload);
  if (json.length <= MAX_OUTPUT_CHARS) {
    return { data: payload, truncated: false };
  }
  return {
    data: { preview: json.slice(0, MAX_OUTPUT_CHARS), totalChars: json.length },
    truncated: true,
  };
}

function selectDatabaseProjectPath(cwd: string, openProjects: readonly string[]): string | undefined {
  if (openProjects.length === 0) return undefined;
  const cwdAbs = path.resolve(cwd);
  let best: string | undefined;
  for (const raw of openProjects) {
    const p = path.resolve(raw);
    if (cwdAbs === p || cwdAbs.startsWith(p + path.sep)) {
      if (!best || p.length > best.length) best = raw;
    }
  }
  return best ?? openProjects[0];
}

export function registerIdeaPostgresTools(
  pi: any,
  client: IdeaMcpClient,
  options: {
    cwd: string;
    openProjects: readonly string[];
    readOnly?: boolean;
  },
): PostgresRegistrationSummary {
  const projectPath = selectDatabaseProjectPath(options.cwd, options.openProjects);
  if (!projectPath) {
    return { available: false, registeredTools: [], reason: "NO_OPEN_PROJECTS" };
  }

  const registeredTools: string[] = [];
  const metadataCache = new Map<string, MetadataCacheEntry>();
  const inFlightMeta = new Map<string, Promise<MetaFetchOutcome>>();

  const wrap = (payload: Record<string, unknown>, isError = false) => ({
    content: [{ type: "text", text: JSON.stringify(payload, null, 2) }],
    details: payload,
    isError,
  });

  const cachedRawNativeMeta = async (
    cacheKey: string,
    refresh: boolean | undefined,
    toolName: string,
    args: Record<string, unknown>,
  ): Promise<{ payload: any; cacheHit: boolean; coalesced: boolean; isError: boolean }> => {
    const now = Date.now();
    if (!refresh) {
      const hit = metadataCache.get(cacheKey);
      if (hit && hit.expiresAt > now) {
        return { payload: hit.payload, cacheHit: true, coalesced: false, isError: false };
      }
      const existing = inFlightMeta.get(cacheKey);
      if (existing) {
        const out = await existing;
        return { payload: out.payload, cacheHit: false, coalesced: true, isError: out.isError };
      }
    }

    const work = (async (): Promise<MetaFetchOutcome> => {
      const res = await client.callNative(toolName, args, {
        projectPath,
        readOnly: true,
        fallbackRouter: true,
      });
      if (!res.isError) {
        if (metadataCache.size >= META_CACHE_LIMIT) {
          const oldest = metadataCache.keys().next().value;
          if (oldest !== undefined) metadataCache.delete(oldest);
        }
        metadataCache.set(cacheKey, { payload: res.payload, expiresAt: Date.now() + META_CACHE_TTL_MS });
      }
      return { payload: res.payload, isError: res.isError };
    })();

    if (!refresh) inFlightMeta.set(cacheKey, work);
    try {
      const out = await work;
      return { payload: out.payload, cacheHit: false, coalesced: false, isError: out.isError };
    } finally {
      if (!refresh && inFlightMeta.get(cacheKey) === work) {
        inFlightMeta.delete(cacheKey);
      }
    }
  };

  const cachedNativeMeta = async (
    cacheKey: string,
    refresh: boolean | undefined,
    toolName: string,
    args: Record<string, unknown>,
  ) => {
    const raw = await cachedRawNativeMeta(cacheKey, refresh, toolName, args);
    const bounded = boundOutput(raw.payload);
    return {
      data: bounded.data,
      truncated: bounded.truncated,
      cacheHit: raw.cacheHit,
      coalesced: raw.coalesced,
      isError: raw.isError,
    };
  };

  pi.registerTool({
    name: "idea_db_connections",
    label: "IDEA DB Connections",
    description: "List configured database connections in IntelliJ IDEA (30s cached unless refresh=true).",
    parameters: {
      type: "object",
      properties: {
        refresh: { type: "boolean", description: "Bypass 30s metadata cache" },
      },
    },
    async execute(_id: string, params?: { refresh?: boolean }) {
      try {
        const out = await cachedNativeMeta("connections", params?.refresh, "list_database_connections", {});
        return wrap({ connections: out.data, truncated: out.truncated, cacheHit: out.cacheHit }, out.isError);
      } catch (err) {
        return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
      }
    },
  });
  registeredTools.push("idea_db_connections");

  pi.registerTool({
    name: "idea_db_schemas",
    label: "IDEA DB Schemas",
    description: "List schemas for a database connectionId (30s cached unless refresh=true).",
    parameters: {
      type: "object",
      properties: {
        connectionId: { type: "string", description: "Database connection UUID" },
        refresh: { type: "boolean", description: "Bypass 30s metadata cache" },
      },
      required: ["connectionId"],
    },
    async execute(_id: string, params: { connectionId: string; refresh?: boolean }) {
      try {
        const out = await cachedNativeMeta(
          `schemas:${params.connectionId}`,
          params.refresh,
          "list_database_schemas",
          { connectionId: params.connectionId },
        );
        return wrap({ schemas: out.data, truncated: out.truncated, cacheHit: out.cacheHit }, out.isError);
      } catch (err) {
        return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
      }
    },
  });
  registeredTools.push("idea_db_schemas");

  pi.registerTool({
    name: "idea_db_objects",
    label: "IDEA DB Objects",
    description:
      "List database objects (tables, views, routines) inside a schema with optional substring nameFilter applied before 24 KiB truncation (30s cached unless refresh=true).",
    parameters: {
      type: "object",
      properties: {
        connectionId: { type: "string" },
        databaseName: { type: "string" },
        schemaName: { type: "string" },
        kind: { type: "string", description: "Optional object kind e.g. table, view" },
        nameFilter: {
          type: "string",
          description: "Case-insensitive substring filter applied across all cached objects before bounding",
        },
        refresh: { type: "boolean", description: "Bypass 30s metadata cache" },
      },
      required: ["connectionId", "databaseName", "schemaName"],
    },
    async execute(
      _id: string,
      params: {
        connectionId: string;
        databaseName: string;
        schemaName: string;
        kind?: string;
        nameFilter?: string;
        refresh?: boolean;
      },
    ) {
      try {
        const args: Record<string, unknown> = {
          connectionId: params.connectionId,
          databaseName: params.databaseName,
          schemaName: params.schemaName,
          ...(params.kind ? { kind: params.kind } : {}),
        };
        const raw = await cachedRawNativeMeta(
          `objects:${params.connectionId}:${params.databaseName}:${params.schemaName}:${params.kind ?? ""}`,
          params.refresh,
          "list_schema_objects",
          args,
        );
        const needle = params.nameFilter?.trim().toLowerCase();
        let targetPayload = raw.payload;
        if (needle && !raw.isError) {
          const matchName = (item: any) => {
            const cand = typeof item === "string" ? item : String(item?.name ?? item?.objectName ?? "");
            return cand.toLowerCase().includes(needle);
          };
          if (Array.isArray(raw.payload)) {
            targetPayload = raw.payload.filter(matchName);
          } else if (raw.payload && typeof raw.payload === "object") {
            if (Array.isArray(raw.payload.objects)) {
              const filtered = raw.payload.objects.filter(matchName);
              targetPayload = { ...raw.payload, objects: filtered, matchedCount: filtered.length, nameFilter: params.nameFilter };
            } else if (Array.isArray(raw.payload.items)) {
              const filtered = raw.payload.items.filter(matchName);
              targetPayload = { ...raw.payload, items: filtered, matchedCount: filtered.length, nameFilter: params.nameFilter };
            }
          }
        }
        const bounded = boundOutput(targetPayload);
        return wrap(
          {
            objects: bounded.data,
            truncated: bounded.truncated,
            cacheHit: raw.cacheHit,
            ...(raw.coalesced ? { coalesced: true } : {}),
            ...(needle ? { nameFilter: params.nameFilter } : {}),
          },
          raw.isError,
        );
      } catch (err) {
        return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
      }
    },
  });
  registeredTools.push("idea_db_objects");

  pi.registerTool({
    name: "idea_db_describe",
    label: "IDEA DB Describe Object",
    description:
      "Describe columns, types, keys and indexes for one objectName or 1-8 objectNames concurrently (30s cached unless refresh=true).",
    parameters: {
      type: "object",
      properties: {
        connectionId: { type: "string" },
        databaseName: { type: "string" },
        schemaName: { type: "string" },
        kind: { type: "string" },
        objectName: { type: "string", description: "Single object name" },
        objectNames: {
          type: "array",
          items: { type: "string" },
          minItems: 1,
          maxItems: 8,
          description: "Optional list of 1-8 object names to describe concurrently",
        },
        refresh: { type: "boolean", description: "Bypass 30s metadata cache" },
      },
      required: ["connectionId", "databaseName", "schemaName", "kind"],
    },
    async execute(
      _id: string,
      params: {
        connectionId: string;
        databaseName: string;
        schemaName: string;
        kind: string;
        objectName?: string;
        objectNames?: string[];
        refresh?: boolean;
      },
    ) {
      try {
        if (Array.isArray(params.objectNames) && params.objectNames.length > 0) {
          if (params.objectNames.length > 8) {
            return wrap({ error: "objectNames accepts at most 8 items" }, true);
          }
          const names = params.objectNames.map((n) => String(n ?? "").trim()).filter(Boolean);
          if (names.length === 0) {
            return wrap({ error: "objectNames must contain non-empty object names" }, true);
          }
          const results = await Promise.all(
            names.map(async (objectName) => {
              const out = await cachedNativeMeta(
                `describe:${params.connectionId}:${params.databaseName}:${params.schemaName}:${params.kind}:${objectName}`,
                params.refresh,
                "get_database_object_description",
                {
                  connectionId: params.connectionId,
                  databaseName: params.databaseName,
                  schemaName: params.schemaName,
                  kind: params.kind,
                  objectName,
                },
              );
              return {
                objectName,
                description: out.data,
                truncated: out.truncated,
                cacheHit: out.cacheHit,
                isError: out.isError,
              };
            }),
          );
          return wrap(
            {
              descriptions: results,
              objectCount: results.length,
              anyTruncated: results.some((r) => r.truncated),
            },
            results.some((r) => r.isError),
          );
        }
        const singleName = params.objectName?.trim();
        if (!singleName) {
          return wrap({ error: "Either objectName or objectNames is required" }, true);
        }
        const out = await cachedNativeMeta(
          `describe:${params.connectionId}:${params.databaseName}:${params.schemaName}:${params.kind}:${singleName}`,
          params.refresh,
          "get_database_object_description",
          {
            connectionId: params.connectionId,
            databaseName: params.databaseName,
            schemaName: params.schemaName,
            kind: params.kind,
            objectName: singleName,
          },
        );
        return wrap(
          {
            description: out.data,
            truncated: out.truncated,
            cacheHit: out.cacheHit,
            ...(out.coalesced ? { coalesced: true } : {}),
          },
          out.isError,
        );
      } catch (err) {
        return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
      }
    },
  });
  registeredTools.push("idea_db_describe");

  pi.registerTool({
    name: "idea_db_query",
    label: "IDEA DB Query",
    description:
      "Execute SQL via IntelliJ IDEA data source (read-only safe mode by default). Mutating SQL requires non-production target, confirmWrite=true, and non-empty writeReason; results are bounded to 24 KiB.",
    parameters: {
      type: "object",
      properties: {
        connectionId: { type: "string" },
        databaseName: { type: "string" },
        schemaName: { type: "string" },
        queryText: { type: "string", description: "Formatted SQL statement" },
        confirmWrite: { type: "boolean", description: "Explicit opt-in required for non-SELECT SQL on non-prod databases" },
        writeReason: { type: "string", description: "Audit reason required when confirmWrite=true" },
      },
      required: ["connectionId", "databaseName", "schemaName", "queryText"],
    },
    async execute(
      _id: string,
      params: {
        connectionId: string;
        databaseName: string;
        schemaName: string;
        queryText: string;
        confirmWrite?: boolean;
        writeReason?: string;
      },
      _signal?: AbortSignal,
      _onUpdate?: unknown,
      ctx?: any,
    ) {
      const readOnlySql = isReadOnlySqlStatement(params.queryText);
      if (!readOnlySql) {
        if (options.readOnly) {
          return wrap(
            {
              error:
                "READONLY_SQL_VIOLATION: read-only mode only permits single SELECT/EXPLAIN/SHOW/WITH statements",
            },
            true,
          );
        }
        if (isProtectedDatabaseTarget(params.connectionId, params.databaseName, params.schemaName)) {
          return wrap(
            {
              error:
                "PROTECTED_PROD_DB_WRITE_BLOCKED: mutating SQL against protected production database/schema is permanently blocked",
            },
            true,
          );
        }
        if (params.confirmWrite !== true || !String(params.writeReason ?? "").trim()) {
          return wrap(
            {
              error:
                "WRITE_SQL_CONFIRMATION_REQUIRED: mutating SQL requires explicit confirmWrite=true and a non-empty writeReason",
            },
            true,
          );
        }
        if (typeof ctx?.ui?.confirm === "function") {
          const ok = await ctx.ui.confirm(
            `IDEA SQL Write (${params.databaseName}.${params.schemaName})`,
            `Reason: ${params.writeReason}\n\n${params.queryText.slice(0, 400)}`,
          );
          if (!ok) {
            return wrap({ error: "WRITE_SQL_REJECTED_BY_USER" }, true);
          }
        }
      }
      try {
        const startedAt = Date.now();
        const res = await client.callNative(
          "execute_sql_query",
          {
            connectionId: params.connectionId,
            databaseName: params.databaseName,
            schemaName: params.schemaName,
            queryText: params.queryText,
          },
          { projectPath, readOnly: readOnlySql, fallbackRouter: true },
        );
        const bounded = boundOutput(res.payload);
        const elapsedMs = Math.max(0, Date.now() - startedAt);
        return wrap({ result: bounded.data, truncated: bounded.truncated, elapsedMs }, res.isError);
      } catch (err) {
        return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
      }
    },
  });
  registeredTools.push("idea_db_query");

  pi.registerTool({
    name: "idea_db_fetch_page",
    label: "IDEA DB Fetch Result Page",
    description: "Fetch additional rows from a previous query resultSetId (read-only pagination, bounded to 24 KiB).",
    parameters: {
      type: "object",
      properties: {
        resultSetId: { type: "string", description: "Result set ID returned by idea_db_query" },
        offset: { type: "integer", description: "0-based row offset" },
        pageSize: { type: "integer", description: "Page size (1-1000, default 100)" },
      },
      required: ["resultSetId", "offset"],
    },
    async execute(_id: string, params: { resultSetId: string; offset: number; pageSize?: number }) {
      try {
        const offset = Math.max(0, Math.floor(Number(params.offset ?? 0) || 0));
        const pageSize = Math.min(Math.max(Math.floor(Number(params.pageSize ?? 100) || 100), 1), 1000);
        const res = await client.callNative(
          "fetch_query_result",
          {
            resultSetId: params.resultSetId,
            offset,
            pageSize,
          },
          { projectPath, readOnly: true, fallbackRouter: true },
        );
        const bounded = boundOutput(res.payload);
        return wrap({ page: bounded.data, truncated: bounded.truncated }, res.isError);
      } catch (err) {
        return wrap({ error: err instanceof Error ? err.message : String(err) }, true);
      }
    },
  });
  registeredTools.push("idea_db_fetch_page");

  return {
    available: true,
    projectPath,
    registeredTools,
  };
}
