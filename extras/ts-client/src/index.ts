declare const process: { readonly env?: Readonly<Record<string, string | undefined>> } | undefined;

export const DEFAULT_IDEA_CONTROL_URL = "http://127.0.0.1:64344/mcp";
export const DEFAULT_IDEA_NATIVE_URL = "http://127.0.0.1:64342/stream";

export interface McpToolCallResult<T = any> {
  readonly isError: boolean;
  readonly payload: T;
  readonly rawText?: string;
}

export class IdeaMcpError extends Error {
  readonly code: string;
  readonly status?: number;
  constructor(code: string, message: string, status?: number) {
    super(message);
    this.name = "IdeaMcpError";
    this.code = code;
    this.status = status;
  }
}

export function resolveIdeaControlUrl(): string {
  const env = typeof process !== "undefined" ? process?.env : undefined;
  return env?.IDEA_PSI_MCP_CONTROL_URL?.trim() || env?.AGENT_IDEA_CONTROL_URL?.trim() || env?.LUMA_IDEA_CONTROL_URL?.trim() || DEFAULT_IDEA_CONTROL_URL;
}

export function resolveIdeaNativeUrl(): string {
  const env = typeof process !== "undefined" ? process?.env : undefined;
  return env?.IDEA_PSI_MCP_NATIVE_URL?.trim() || env?.AGENT_IDEA_NATIVE_URL?.trim() || env?.LUMA_IDEA_NATIVE_URL?.trim() || DEFAULT_IDEA_NATIVE_URL;
}

/** Parses both plain JSON and text/event-stream SSE MCP HTTP responses. */
export async function parseMcpHttpResponse(res: Response): Promise<any> {
  const raw = await res.text();
  if (!raw.trim()) return {};
  const contentType = res.headers.get("content-type")?.toLowerCase() ?? "";
  if (contentType.includes("text/event-stream") || /^data:/m.test(raw)) {
    let lastPayload: any = undefined;
    for (const line of raw.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed.startsWith("data:")) continue;
      const body = trimmed.slice(5).trim();
      if (!body || body === "[DONE]") continue;
      try {
        const parsed = JSON.parse(body);
        lastPayload = parsed;
        if (parsed && typeof parsed === "object" && ("result" in parsed || "error" in parsed)) {
          return parsed;
        }
      } catch {
        // Ignore partial non-JSON event frames.
      }
    }
    if (lastPayload !== undefined) return lastPayload;
    throw new IdeaMcpError("INVALID_SSE_RESPONSE", `Failed to parse SSE MCP body: ${raw.slice(0, 200)}`);
  }
  try {
    return JSON.parse(raw);
  } catch {
    throw new IdeaMcpError("INVALID_JSON_RESPONSE", `Failed to parse JSON MCP body: ${raw.slice(0, 200)}`);
  }
}

/** Extracts `structuredContent` first, falling back to `content[0].text` JSON parsing. */
export function extractToolPayload<T = any>(rpcResult: any): McpToolCallResult<T> {
  const isError = Boolean(rpcResult?.isError);
  if (rpcResult && typeof rpcResult === "object" && "structuredContent" in rpcResult && rpcResult.structuredContent !== undefined) {
    return {
      isError,
      payload: rpcResult.structuredContent,
    };
  }
  const blocks = Array.isArray(rpcResult?.content) ? rpcResult.content : [];
  const textBlock = blocks.find((b: any) => b && b.type === "text" && typeof b.text === "string");
  if (!textBlock) {
    return {
      isError,
      payload: rpcResult ?? {},
    };
  }
  const rawText = String(textBlock.text);
  try {
    return {
      isError,
      payload: JSON.parse(rawText),
      rawText,
    };
  } catch {
    return {
      isError,
      payload: { rawText } as unknown as T,
      rawText,
    };
  }
}

function isSessionExpiredError(status: number, message: string): boolean {
  if (status === 404) return true;
  const lower = message.toLowerCase();
  return (
    lower.includes("session not found") ||
    lower.includes("invalid session") ||
    lower.includes("unknown session") ||
    lower.includes("mcp-session-id")
  );
}

function isMissingNativeToolError(message: string): boolean {
  const lower = message.toLowerCase();
  return (
    lower.includes("unknown tool") ||
    lower.includes("tool not found") ||
    /\btool\s+\S+\s+not found\b/i.test(message) ||
    lower.includes("method not found") ||
    lower.includes("not found in toolset")
  );
}

export function formatExecuteToolCommand(
  toolName: string,
  args: Record<string, unknown> = {},
): string {
  const parts = [toolName];
  for (const [key, value] of Object.entries(args)) {
    if (value === undefined || value === null) continue;
    const raw =
      typeof value === "string"
        ? value
        : typeof value === "number" || typeof value === "boolean"
          ? String(value)
          : JSON.stringify(value);
    const needsQuotes = raw.length === 0 || /[\s"'\\]/.test(raw);
    const formatted = needsQuotes
      ? `"${raw.replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`
      : raw;
    parts.push(`--${key}`, formatted);
  }
  return parts.join(" ");
}

export class IdeaMcpClient {
  private readonly controlUrl: string;
  private readonly nativeUrl: string;
  private nativeSessionId?: string;
  private inFlightNativeInit?: Promise<string | undefined>;
  private cachedControlTools?: {
    names: Set<string>;
    argNames: Map<string, Set<string>>;
    argEnums: Map<string, Map<string, Set<string>>>;
    expiresAt: number;
  };
  private inFlightControlTools?: Promise<{
    names: Set<string>;
    argNames: Map<string, Set<string>>;
    argEnums: Map<string, Map<string, Set<string>>>;
  } | null>;
  private seq = 1;
  private cachedHealth?: { value: Record<string, any>; expiresAt: number };
  private cachedProjects?: {
    value: { projects: Array<{ projectPath: string; indexing?: boolean; activeLeaseCount?: number }>; raw?: any };
    expiresAt: number;
  };
  private inFlightHealth?: Promise<Record<string, any> | null>;
  private inFlightProjects?: Promise<{
    projects: Array<{ projectPath: string; indexing?: boolean; activeLeaseCount?: number }>;
    raw?: any;
  } | null>;
  private inFlightWarmup?: Promise<Record<string, any> | null>;
  private controlBatchSupported?: boolean;
  private lastControlError?: IdeaMcpError;

  constructor(options?: { controlUrl?: string; nativeUrl?: string }) {
    this.controlUrl = options?.controlUrl?.trim() || resolveIdeaControlUrl();
    this.nativeUrl = options?.nativeUrl?.trim() || resolveIdeaNativeUrl();
  }

  private nextId(): number {
    this.seq += 1;
    return this.seq;
  }

  private async rpcPost(
    url: string,
    payload: unknown,
    opts: { timeoutMs: number; sessionId?: string },
  ): Promise<{ res: Response; body: any }> {
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
      "Accept-Encoding": "gzip",
    };
    if (url === this.controlUrl) {
      headers["X-Agent-Idea-Compact"] = "1";
    }
    if (opts.sessionId) {
      headers["mcp-session-id"] = opts.sessionId;
    }
    let res: Response;
    try {
      res = await fetch(url, {
        method: "POST",
        headers,
        body: JSON.stringify(payload),
        signal: AbortSignal.timeout(opts.timeoutMs),
      });
    } catch (error) {
      const detail = error instanceof Error ? error.message : String(error);
      throw new IdeaMcpError(
        "IDEA_UNREACHABLE",
        `Cannot reach IDEA MCP endpoint ${url}. Ensure the IDE plugin is running and listening, ` +
          `or set AGENT_IDEA_CONTROL_URL / AGENT_IDEA_NATIVE_URL to its configured endpoint. (${detail})`,
      );
    }
    const sessionHeader = res.headers.get("mcp-session-id");
    if (sessionHeader && url === this.nativeUrl) {
      this.nativeSessionId = sessionHeader;
    }
    if (!res.ok) {
      const text = await res.text().catch(() => "");
      throw new IdeaMcpError(
        res.status === 404 ? "SESSION_EXPIRED" : `HTTP_${res.status}`,
        `MCP HTTP ${res.status}: ${text.slice(0, 200)}`,
        res.status,
      );
    }
    const body = await parseMcpHttpResponse(res);
    return { res, body };
  }

  private async ensureNativeSession(timeoutMs: number): Promise<string | undefined> {
    if (this.nativeSessionId) return this.nativeSessionId;
    if (this.inFlightNativeInit) return await this.inFlightNativeInit;
    const run = (async () => {
      const { res, body } = await this.rpcPost(
        this.nativeUrl,
        {
          jsonrpc: "2.0",
          id: this.nextId(),
          method: "initialize",
          params: {
            protocolVersion: "2025-03-26",
            capabilities: {},
            clientInfo: { name: "agent-idea-ts-client", version: "0.1.54" },
          },
        },
        { timeoutMs },
      );
      if (body?.error) {
        throw new IdeaMcpError("NATIVE_INIT_FAILED", String(body.error.message ?? "initialize failed"));
      }
      const headerSid = res.headers.get("mcp-session-id");
      if (headerSid) {
        this.nativeSessionId = headerSid;
      }
      // Best-effort initialized notification; servers without stateful sessions may ignore 202.
      await fetch(this.nativeUrl, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json, text/event-stream",
          ...(this.nativeSessionId ? { "mcp-session-id": this.nativeSessionId } : {}),
        },
        body: JSON.stringify({ jsonrpc: "2.0", method: "notifications/initialized" }),
        signal: AbortSignal.timeout(Math.min(timeoutMs, 1500)),
      }).catch(() => {});
      return this.nativeSessionId;
    })();
    this.inFlightNativeInit = run;
    try {
      return await run;
    } finally {
      this.inFlightNativeInit = undefined;
    }
  }

  private parseControlToolsResult(toolsArr: any[]): {
    names: Set<string>;
    argNames: Map<string, Set<string>>;
    argEnums: Map<string, Map<string, Set<string>>>;
  } {
    const names = new Set<string>();
    const argNames = new Map<string, Set<string>>();
    const argEnums = new Map<string, Map<string, Set<string>>>();
    for (const t of toolsArr) {
      if (!t || typeof t.name !== "string" || !t.name) continue;
      names.add(t.name);
      const props = t.inputSchema?.properties;
      if (props && typeof props === "object") {
        argNames.set(t.name, new Set(Object.keys(props)));
        const toolEnums = new Map<string, Set<string>>();
        for (const [argKey, schemaObj] of Object.entries(props)) {
          const enumArr = (schemaObj as any)?.enum;
          if (Array.isArray(enumArr)) {
            toolEnums.set(argKey, new Set(enumArr.map(String)));
          }
        }
        if (toolEnums.size > 0) {
          argEnums.set(t.name, toolEnums);
        }
      }
    }
    this.cachedControlTools = { names, argNames, argEnums, expiresAt: Date.now() + 30_000 };
    return { names, argNames, argEnums };
  }

  private async loadControlToolMeta(
    timeoutMs = 1500,
  ): Promise<{
    names: Set<string>;
    argNames: Map<string, Set<string>>;
    argEnums: Map<string, Map<string, Set<string>>>;
  } | null> {
    const now = Date.now();
    if (this.cachedControlTools && this.cachedControlTools.expiresAt > now) {
      return {
        names: this.cachedControlTools.names,
        argNames: this.cachedControlTools.argNames,
        argEnums: this.cachedControlTools.argEnums,
      };
    }
    if (this.inFlightControlTools) {
      return await this.inFlightControlTools;
    }
    const run = (async () => {
      try {
        const { body } = await this.rpcPost(
          this.controlUrl,
          {
            jsonrpc: "2.0",
            id: this.nextId(),
            method: "tools/list",
            params: {},
          },
          { timeoutMs },
        );
        if (body?.error || !Array.isArray(body?.result?.tools)) {
          return null;
        }
        return this.parseControlToolsResult(body.result.tools);
      } catch {
        return null;
      } finally {
        this.inFlightControlTools = undefined;
      }
    })();
    this.inFlightControlTools = run;
    return await run;
  }

  async listControlTools(timeoutMs = 1500): Promise<Set<string> | null> {
    const meta = await this.loadControlToolMeta(timeoutMs);
    return meta ? meta.names : null;
  }

  async hasControlTool(toolName: string, timeoutMs = 1500): Promise<boolean | null> {
    const names = await this.listControlTools(timeoutMs);
    if (!names) return null;
    return names.has(toolName);
  }

  async hasControlToolArg(toolName: string, argName: string, timeoutMs = 1500): Promise<boolean | null> {
    const meta = await this.loadControlToolMeta(timeoutMs);
    if (!meta) return null;
    if (!meta.names.has(toolName)) return false;
    return meta.argNames.get(toolName)?.has(argName) ?? false;
  }

  async hasControlToolEnum(
    toolName: string,
    argName: string,
    enumValue: string,
    timeoutMs = 1500,
  ): Promise<boolean | null> {
    const meta = await this.loadControlToolMeta(timeoutMs);
    if (!meta) return null;
    if (!meta.names.has(toolName)) return false;
    return meta.argEnums.get(toolName)?.get(argName)?.has(enumValue) ?? false;
  }

  async callControl<T = any>(
    toolName: string,
    args: Record<string, unknown> = {},
    opts?: { timeoutMs?: number },
  ): Promise<McpToolCallResult<T>> {
    const timeoutMs = opts?.timeoutMs ?? 5000;
    const { body } = await this.rpcPost(
      this.controlUrl,
      {
        jsonrpc: "2.0",
        id: this.nextId(),
        method: "tools/call",
        params: { name: toolName, arguments: args },
      },
      { timeoutMs },
    );
    if (body?.error) {
      throw new IdeaMcpError("CONTROL_RPC_ERROR", String(body.error.message ?? JSON.stringify(body.error)));
    }
    return extractToolPayload(body?.result);
  }

  async callControlBatch<T = any>(
    calls: ReadonlyArray<{ toolName: string; args?: Record<string, unknown> }>,
    opts?: { timeoutMs?: number },
  ): Promise<Array<McpToolCallResult<T>>> {
    if (calls.length === 0) return [];
    if (calls.length === 1) {
      const only = calls[0];
      return [await this.callControl<T>(only.toolName, only.args ?? {}, opts)];
    }
    if (this.controlBatchSupported === false) {
      return await Promise.all(calls.map((c) => this.callControl<T>(c.toolName, c.args ?? {}, opts)));
    }

    const timeoutMs = opts?.timeoutMs ?? 8000;
    const requests = calls.map((c) => ({
      jsonrpc: "2.0" as const,
      id: this.nextId(),
      method: "tools/call",
      params: { name: c.toolName, arguments: c.args ?? {} },
    }));

    try {
      const { body } = await this.rpcPost(this.controlUrl, requests, { timeoutMs });
      if (!Array.isArray(body) || body.length !== requests.length) {
        this.controlBatchSupported = false;
        return await Promise.all(calls.map((c) => this.callControl<T>(c.toolName, c.args ?? {}, opts)));
      }
      const byId = new Map<number, any>();
      for (const item of body) {
        if (item && typeof item.id === "number") {
          byId.set(item.id, item);
        }
      }
      if (byId.size !== requests.length) {
        this.controlBatchSupported = false;
        return await Promise.all(calls.map((c) => this.callControl<T>(c.toolName, c.args ?? {}, opts)));
      }
      this.controlBatchSupported = true;
      return requests.map((req) => {
        const item = byId.get(req.id);
        if (item?.error) {
          return {
            payload: { ok: false, error: "RPC_ERROR", message: String(item.error.message ?? JSON.stringify(item.error)) } as unknown as T,
            rawText: JSON.stringify(item.error),
            isError: true,
          };
        }
        return extractToolPayload<T>(item?.result);
      });
    } catch (err) {
      if (
        err instanceof IdeaMcpError &&
        (err.status === 400 || err.code === "CONTROL_RPC_ERROR" || err.code === "HTTP_400")
      ) {
        this.controlBatchSupported = false;
        return await Promise.all(calls.map((c) => this.callControl<T>(c.toolName, c.args ?? {}, opts)));
      }
      throw err;
    }
  }

  async warmupControl(timeoutMs = 1000): Promise<Record<string, any> | null> {
    const now = Date.now();
    if (
      this.cachedHealth &&
      this.cachedHealth.expiresAt > now &&
      this.cachedProjects &&
      this.cachedProjects.expiresAt > now &&
      this.cachedControlTools &&
      this.cachedControlTools.expiresAt > now
    ) {
      return this.cachedHealth.value;
    }
    if (this.inFlightWarmup) {
      return await this.inFlightWarmup;
    }

    const fallbackConcurrent = async (): Promise<Record<string, any> | null> => {
      const [h] = await Promise.all([
        this.probeHealth(timeoutMs),
        this.listProjects(timeoutMs),
        this.listControlTools(timeoutMs),
      ]);
      return h;
    };

    const run = (async () => {
      if (this.controlBatchSupported === false) {
        return await fallbackConcurrent();
      }
      const healthId = this.nextId();
      const projectsId = this.nextId();
      const toolsId = this.nextId();
      const batchRequests = [
        { jsonrpc: "2.0" as const, id: healthId, method: "tools/call", params: { name: "health", arguments: {} } },
        { jsonrpc: "2.0" as const, id: projectsId, method: "tools/call", params: { name: "projects", arguments: {} } },
        { jsonrpc: "2.0" as const, id: toolsId, method: "tools/list", params: {} },
      ];
      try {
        const { body } = await this.rpcPost(this.controlUrl, batchRequests, { timeoutMs });
        if (!Array.isArray(body) || body.length !== batchRequests.length) {
          this.controlBatchSupported = false;
          return await fallbackConcurrent();
        }
        const byId = new Map<number, any>();
        for (const item of body) {
          if (item && typeof item.id === "number") {
            byId.set(item.id, item);
          }
        }
        if (byId.size !== batchRequests.length) {
          this.controlBatchSupported = false;
          return await fallbackConcurrent();
        }
        this.controlBatchSupported = true;
        const ts = Date.now();

        let healthPayload: Record<string, any> | null = null;
        const healthItem = byId.get(healthId);
        if (!healthItem?.error) {
          const parsed = extractToolPayload<Record<string, any>>(healthItem?.result);
          if (!parsed.isError && parsed.payload && typeof parsed.payload === "object") {
            this.cachedHealth = { value: parsed.payload, expiresAt: ts + 2000 };
            healthPayload = parsed.payload;
          }
        }

        const projItem = byId.get(projectsId);
        if (!projItem?.error) {
          const parsed = extractToolPayload<any>(projItem?.result);
          if (!parsed.isError && parsed.payload && typeof parsed.payload === "object") {
            const list = Array.isArray(parsed.payload.projects) ? parsed.payload.projects : [];
            this.cachedProjects = { value: { projects: list, raw: parsed.payload }, expiresAt: ts + 2000 };
          }
        }

        const toolsItem = byId.get(toolsId);
        if (!toolsItem?.error && Array.isArray(toolsItem?.result?.tools)) {
          this.parseControlToolsResult(toolsItem.result.tools);
        }

        return healthPayload;
      } catch (err) {
        if (err instanceof IdeaMcpError && err.code === "IDEA_UNREACHABLE") {
          this.lastControlError = err;
        }
        if (
          err instanceof IdeaMcpError &&
          (err.status === 400 || err.code === "CONTROL_RPC_ERROR" || err.code === "HTTP_400")
        ) {
          this.controlBatchSupported = false;
          return await fallbackConcurrent();
        }
        return null;
      } finally {
        this.inFlightWarmup = undefined;
      }
    })();

    this.inFlightWarmup = run;
    return await run;
  }

  async probeHealth(timeoutMs = 800): Promise<Record<string, any> | null> {
    const now = Date.now();
    if (this.cachedHealth && this.cachedHealth.expiresAt > now) {
      return this.cachedHealth.value;
    }
    if (this.inFlightHealth) {
      return await this.inFlightHealth;
    }
    const run = (async () => {
      try {
        const res = await this.callControl<Record<string, any>>("health", {}, { timeoutMs });
        if (res.isError || !res.payload || typeof res.payload !== "object") return null;
        this.cachedHealth = { value: res.payload, expiresAt: Date.now() + 2000 };
        return res.payload;
      } catch (error) {
        if (error instanceof IdeaMcpError && error.code === "IDEA_UNREACHABLE") {
          this.lastControlError = error;
        }
        return null;
      } finally {
        this.inFlightHealth = undefined;
      }
    })();
    this.inFlightHealth = run;
    return await run;
  }

  getLastControlError(): IdeaMcpError | undefined {
    return this.lastControlError;
  }

  async callControlCapabilities(
    params: { q?: string; toolName?: string } = {},
    timeoutMs = 1500,
  ): Promise<Record<string, any> | null> {
    try {
      const args: Record<string, unknown> = {};
      if (params.toolName && params.toolName.trim()) {
        args.toolName = params.toolName.trim();
      } else if (params.q && params.q.trim()) {
        args.q = params.q.trim().slice(0, 80);
      }
      const res = await this.callControl<Record<string, any>>("capabilities", args, { timeoutMs });
      if (res.isError || !res.payload || typeof res.payload !== "object") return null;
      return res.payload;
    } catch {
      return null;
    }
  }

  async listProjects(timeoutMs = 800): Promise<{
    projects: Array<{ projectPath: string; indexing?: boolean; activeLeaseCount?: number }>;
    raw?: any;
  } | null> {
    const now = Date.now();
    if (this.cachedProjects && this.cachedProjects.expiresAt > now) {
      return this.cachedProjects.value;
    }
    if (this.inFlightProjects) {
      return await this.inFlightProjects;
    }
    const run = (async () => {
      try {
        const res = await this.callControl<any>("projects", {}, { timeoutMs });
        if (res.isError || !res.payload || typeof res.payload !== "object") return null;
        const list = Array.isArray(res.payload.projects) ? res.payload.projects : [];
        const val = { projects: list, raw: res.payload };
        this.cachedProjects = { value: val, expiresAt: Date.now() + 2000 };
        return val;
      } catch {
        return null;
      } finally {
        this.inFlightProjects = undefined;
      }
    })();
    this.inFlightProjects = run;
    return await run;
  }

  async callNative<T = any>(
    toolName: string,
    args: Record<string, unknown> = {},
    opts?: {
      projectPath?: string;
      timeoutMs?: number;
      readOnly?: boolean;
      fallbackRouter?: boolean;
    },
  ): Promise<McpToolCallResult<T>> {
    const timeoutMs = opts?.timeoutMs ?? 15000;
    const callArgs: Record<string, unknown> = { ...args };
    if (opts?.projectPath && callArgs.projectPath === undefined) {
      callArgs.projectPath = opts.projectPath;
    }

    const executeOnce = async (
      name: string,
      payloadArgs: Record<string, unknown>,
    ): Promise<McpToolCallResult<T>> => {
      const sid = await this.ensureNativeSession(Math.min(timeoutMs, 3000));
      const { body } = await this.rpcPost(
        this.nativeUrl,
        {
          jsonrpc: "2.0",
          id: this.nextId(),
          method: "tools/call",
          params: { name, arguments: payloadArgs },
        },
        { timeoutMs, sessionId: sid },
      );
      if (body?.error) {
        const msg = String(body.error.message ?? JSON.stringify(body.error));
        throw new IdeaMcpError("NATIVE_RPC_ERROR", msg);
      }
      const extracted = extractToolPayload(body?.result);
      if (extracted.isError) {
        const msg =
          typeof extracted.payload?.error === "string"
            ? extracted.payload.error
            : typeof extracted.payload?.rawText === "string"
              ? extracted.payload.rawText
              : "";
        if (msg && isMissingNativeToolError(msg)) {
          throw new IdeaMcpError("NATIVE_TOOL_MISSING", msg);
        }
      }
      return extracted;
    };

    const callWithSessionRetry = async (
      name: string,
      payloadArgs: Record<string, unknown>,
    ): Promise<McpToolCallResult<T>> => {
      try {
        return await executeOnce(name, payloadArgs);
      } catch (err: any) {
        const status = typeof err?.status === "number" ? err.status : 0;
        const message = err instanceof Error ? err.message : String(err);
        if (isSessionExpiredError(status, message)) {
          this.nativeSessionId = undefined;
          if (opts?.readOnly) {
            return await executeOnce(name, payloadArgs);
          }
          throw new IdeaMcpError(
            "SESSION_EXPIRED_MUTATION",
            `Native MCP session expired during mutating tool '${name}'; refusing blind replay`,
            status || 404,
          );
        }
        throw err;
      }
    };

    try {
      return await callWithSessionRetry(toolName, callArgs);
    } catch (err: any) {
      const message = err instanceof Error ? err.message : String(err);
      if (
        opts?.fallbackRouter &&
        toolName !== "execute_tool" &&
        opts.projectPath &&
        (err?.code === "NATIVE_TOOL_MISSING" || isMissingNativeToolError(message))
      ) {
        const { projectPath: _ignored, ...routerArgs } = callArgs;
        return await callWithSessionRetry("execute_tool", {
          command: formatExecuteToolCommand(toolName, routerArgs),
          projectPath: opts.projectPath,
        });
      }
      throw err;
    }
  }
}

const sharedClients = new Map<string, IdeaMcpClient>();

export function getSharedIdeaMcpClient(options?: { controlUrl?: string; nativeUrl?: string }): IdeaMcpClient {
  const controlUrl = options?.controlUrl?.trim() || resolveIdeaControlUrl();
  const nativeUrl = options?.nativeUrl?.trim() || resolveIdeaNativeUrl();
  const key = `${controlUrl}|${nativeUrl}`;
  let existing = sharedClients.get(key);
  if (!existing) {
    existing = new IdeaMcpClient({ controlUrl, nativeUrl });
    sharedClients.set(key, existing);
  }
  return existing;
}

export function resetSharedIdeaMcpClients(): void {
  sharedClients.clear();
}
