import { describe, expect, test } from "bun:test";
import { createServer } from "node:http";
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  IdeaMcpClient,
  assertSafeWorkspacePath,
  isProtectedDatabaseTarget,
  isReadOnlySqlStatement,
  resolveIdeaWorkspaceBinding,
  setupAgentIdeaExtension,
} from "../index.ts";

describe("SQL safety guards", () => {
  test("isReadOnlySqlStatement accepts single read queries and blocks writes/stacking", () => {
    expect(isReadOnlySqlStatement("SELECT id, name FROM app.users WHERE id = 1;")).toBe(true);
    expect(isReadOnlySqlStatement("/* comment */ WITH cte AS (SELECT 1) SELECT * FROM cte")).toBe(true);
    expect(isReadOnlySqlStatement("SELECT 'DELETE FROM users' AS msg")).toBe(true);

    expect(isReadOnlySqlStatement("DELETE FROM app.users WHERE id = 1")).toBe(false);
    expect(isReadOnlySqlStatement("UPDATE app.users SET active = false")).toBe(false);
    expect(isReadOnlySqlStatement("SELECT 1; DROP TABLE users")).toBe(false);
    expect(isReadOnlySqlStatement("SELECT * INTO backup_tbl FROM users")).toBe(false);
  });

  test("isProtectedDatabaseTarget blocks prod targets and custom env list while allowing dev/test", () => {
    expect(isProtectedDatabaseTarget("conn-1", "orders_prod", "public")).toBe(true);
    expect(isProtectedDatabaseTarget("conn-1", "production", "app")).toBe(true);
    expect(isProtectedDatabaseTarget("conn-1", "orders_dev", "app_dev")).toBe(false);
    expect(isProtectedDatabaseTarget("conn-1", "billing_main", "core", "billing_main,audit")).toBe(true);
  });
});

describe("Workspace binding & path safety", () => {
  test("resolves EXACT_PROJECT and rejects path traversal", () => {
    const tmp = mkdtempSync(path.join(os.tmpdir(), "pi-agent-idea-"));
    try {
      const repo = path.join(tmp, "repo-a");
      mkdirSync(path.join(repo, "src"), { recursive: true });
      writeFileSync(path.join(repo, "src/App.java"), "class App {}\n");

      const binding = resolveIdeaWorkspaceBinding(repo, [repo], {
        readExternalWorktreeInfo: () => null,
        readGitTopLevel: () => repo,
        readGitMainWorktree: () => repo,
      });
      expect(binding.mode).toBe("EXACT_PROJECT");
      expect(binding.ideaProjectPath).toBe(repo);
      expect(assertSafeWorkspacePath(repo, "src/App.java").relPath).toBe("src/App.java");
      expect(() => assertSafeWorkspacePath(repo, "../outside.txt")).toThrow(/escapes workspace root/);
    } finally {
      rmSync(tmp, { recursive: true, force: true });
    }
  });
});

describe("setupAgentIdeaExtension end-to-end with mock control plane", () => {
  test("warms up via JSON-RPC batch, registers semantic + postgres tools, and enforces SQL write gates", async () => {
    const tmp = mkdtempSync(path.join(os.tmpdir(), "pi-agent-idea-e2e-"));
    const repo = path.join(tmp, "demo-service");
    mkdirSync(path.join(repo, "src"), { recursive: true });
    writeFileSync(path.join(repo, "src/OrderService.java"), "public class OrderService {}\n");

    const server = createServer((req, res) => {
      const chunks: Buffer[] = [];
      req.on("data", (c) => chunks.push(c));
      req.on("end", () => {
        const parsed = JSON.parse(Buffer.concat(chunks).toString("utf8"));
        const handleOne = (item: any) => {
          if (item.method === "tools/list") {
            return {
              jsonrpc: "2.0",
              id: item.id,
              result: {
                tools: [
                  "health",
                  "projects",
                  "capabilities",
                  "file_outline_readonly",
                  "file_outline_many",
                  "symbol_body_readonly",
                  "symbol_context_readonly",
                  "call_hierarchy_readonly",
                  "type_hierarchy_readonly",
                  "symbol_search_readonly",
                  "shadow_diagnostics",
                  "shadow_diagnostics_many",
                ].map((name) => ({ name })),
              },
            };
          }
          if (item.method === "tools/call" && item.params?.name === "health") {
            return {
              jsonrpc: "2.0",
              id: item.id,
              result: {
                structuredContent: { ok: true, pluginVersion: "0.1.54", openProjects: [repo] },
              },
            };
          }
          if (item.method === "tools/call" && item.params?.name === "projects") {
            return {
              jsonrpc: "2.0",
              id: item.id,
              result: {
                structuredContent: { ok: true, projects: [{ projectPath: repo }] },
              },
            };
          }
          if (item.method === "tools/call" && item.params?.name === "file_outline_readonly") {
            return {
              jsonrpc: "2.0",
              id: item.id,
              result: {
                structuredContent: { ok: true, items: [{ name: "OrderService", kind: "CLASS", line: 1 }] },
              },
            };
          }
          return { jsonrpc: "2.0", id: item.id, result: { structuredContent: { ok: true } } };
        };

        res.setHeader("Content-Type", "application/json");
        if (Array.isArray(parsed)) {
          res.end(JSON.stringify(parsed.map(handleOne)));
        } else {
          res.end(JSON.stringify(handleOne(parsed)));
        }
      });
    });

    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", () => resolve()));
    const addr = server.address() as { port: number };
    const controlUrl = `http://127.0.0.1:${addr.port}/mcp`;

    try {
      const tools = new Map<string, any>();
      const commands = new Map<string, any>();
      const handlers = new Map<string, any>();
      const mockPi = {
        registerTool: (def: any) => tools.set(def.name, def),
        registerCommand: (name: string, def: any) => commands.set(name, def),
        on: (event: string, fn: any) => handlers.set(event, fn),
      };

      const client = new IdeaMcpClient({ controlUrl, nativeUrl: controlUrl });
      const state = await setupAgentIdeaExtension(mockPi, {
        cwd: repo,
        client,
        workspaceResolvers: {
          readExternalWorktreeInfo: () => null,
          readGitTopLevel: () => repo,
          readGitMainWorktree: () => repo,
        },
      });

      expect(state.reachable).toBe(true);
      expect(state.pluginVersion).toBe("0.1.54");
      expect(tools.has("idea_file_outline")).toBe(true);
      expect(tools.has("idea_symbol_body")).toBe(true);
      expect(tools.has("idea_change_impact")).toBe(true);
      expect(tools.has("idea_shadow_check")).toBe(true);
      expect(tools.has("idea_db_query")).toBe(true);
      expect(commands.has("idea-status")).toBe(true);

      // Call outline tool
      const outlineRes = await tools.get("idea_file_outline").execute("call-1", { filePath: "src/OrderService.java" });
      expect(outlineRes.isError).toBe(false);
      expect(outlineRes.details.items[0].name).toBe("OrderService");

      // Prod write must be permanently blocked
      const blockedProd = await tools.get("idea_db_query").execute("call-2", {
        connectionId: "prod-conn",
        databaseName: "orders_prod",
        schemaName: "public",
        queryText: "DELETE FROM orders WHERE id = 1",
        confirmWrite: true,
        writeReason: "cleanup",
      });
      expect(blockedProd.isError).toBe(true);
      expect(blockedProd.details.error).toContain("PROTECTED_PROD_DB_WRITE_BLOCKED");

      // Non-prod write without confirmWrite must be rejected
      const blockedUnconfirmed = await tools.get("idea_db_query").execute("call-3", {
        connectionId: "dev-conn",
        databaseName: "orders_dev",
        schemaName: "app_dev",
        queryText: "UPDATE orders SET status = 'DONE' WHERE id = 1",
      });
      expect(blockedUnconfirmed.isError).toBe(true);
      expect(blockedUnconfirmed.details.error).toContain("WRITE_SQL_CONFIRMATION_REQUIRED");

      // Prompt guidelines hook keeps prompt cache friendly
      const event = { systemPromptOptions: { promptGuidelines: [] as string[] } };
      handlers.get("before_agent_start")(event);
      expect(event.systemPromptOptions.promptGuidelines.length).toBe(2);
    } finally {
      server.close();
      rmSync(tmp, { recursive: true, force: true });
    }
  });
});
