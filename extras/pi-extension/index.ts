import { getSharedIdeaMcpClient, IdeaMcpClient } from "./src/client.ts";
import { registerIdeaPostgresTools, type PostgresRegistrationSummary } from "./src/postgres.ts";
import { registerIdeaSemanticTools, type SemanticRegistrationSummary } from "./src/semantic.ts";
import { resolveIdeaWorkspaceBinding, type WorkspaceResolvers } from "./src/workspace.ts";

export { IdeaMcpClient } from "./src/client.ts";
export {
  isProtectedDatabaseTarget,
  isReadOnlySqlStatement,
  registerIdeaPostgresTools,
} from "./src/postgres.ts";
export { registerIdeaSemanticTools } from "./src/semantic.ts";
export {
  assertSafeWorkspacePath,
  collectGitDiffCandidateFiles,
  resolveIdeaWorkspaceBinding,
  toIdeaRelativePath,
} from "./src/workspace.ts";

export interface AgentIdeaExtensionOptions {
  readonly cwd?: string;
  readonly client?: IdeaMcpClient;
  readonly readOnly?: boolean;
  readonly enableSemantic?: boolean;
  readonly enablePostgres?: boolean;
  readonly warmupTimeoutMs?: number;
  readonly workspaceResolvers?: WorkspaceResolvers;
}

export interface AgentIdeaExtensionState {
  readonly reachable: boolean;
  readonly pluginVersion?: string;
  readonly openProjects: readonly string[];
  readonly semantic?: SemanticRegistrationSummary;
  readonly postgres?: PostgresRegistrationSummary;
}

/**
 * Pi Extension entry point for IDEA-PSI-MCP.
 *
 * Place this directory in `~/.pi/agent/extensions/idea-psi-mcp/` (or load via `pi -e ./index.ts`).
 * On startup it warms up `idea_control` in a single JSON-RPC Batch, binds the current workspace
 * to the matching open IDEA project, registers high-level semantic & safe PostgreSQL tools,
 * adds a `/idea-status` command, and contributes cache-friendly `promptGuidelines`.
 */
export async function setupAgentIdeaExtension(
  pi: any,
  options: AgentIdeaExtensionOptions = {},
): Promise<AgentIdeaExtensionState> {
  const cwd = options.cwd ?? process.cwd();
  const client = options.client ?? getSharedIdeaMcpClient();
  const warmupTimeoutMs = options.warmupTimeoutMs ?? 800;

  const health = await client.warmupControl(warmupTimeoutMs);
  if (!health) {
    pi.registerCommand?.("idea-status", {
      description: "Show IDEA-PSI-MCP runtime connectivity and registered tools",
      handler: async (_args: string, ctx: any) => {
        ctx?.ui?.notify?.("IDEA-PSI-MCP control plane is offline (check IntelliJ IDEA & plugin)", "warning");
      },
    });
    return { reachable: false, openProjects: [] };
  }

  const [projList, controlToolList] = await Promise.all([
    client.listProjects(warmupTimeoutMs),
    client.listControlTools(warmupTimeoutMs),
  ]);
  const openProjectSet = new Set<string>();
  for (const p of projList?.projects ?? []) {
    if (typeof p?.projectPath === "string") openProjectSet.add(p.projectPath);
  }
  if (Array.isArray(health.openProjects)) {
    for (const p of health.openProjects) {
      if (typeof p === "string") openProjectSet.add(p);
    }
  }
  const openProjects = [...openProjectSet];
  const pluginVersion = typeof health.pluginVersion === "string" ? health.pluginVersion : undefined;
  const controlTools = new Set<string>(controlToolList ?? []);

  let semantic: SemanticRegistrationSummary | undefined;
  if (options.enableSemantic !== false) {
    const binding = resolveIdeaWorkspaceBinding(cwd, openProjects, options.workspaceResolvers);
    semantic = registerIdeaSemanticTools(pi, client, {
      cwd,
      binding,
      pluginVersion,
      controlTools,
      readOnly: options.readOnly,
    });
  }

  let postgres: PostgresRegistrationSummary | undefined;
  if (options.enablePostgres !== false) {
    postgres = registerIdeaPostgresTools(pi, client, {
      cwd,
      openProjects,
      readOnly: options.readOnly,
    });
  }

  const guidelines: string[] = [];
  if (semantic?.available && semantic.registeredTools.length > 0) {
    guidelines.push(
      `[agent-idea:semantic mode=${semantic.mode} project=${semantic.ideaProjectPath} v=${pluginVersion ?? "unknown"}] ` +
        `Prefer idea_file_outline / idea_symbol_body for targeted code reading, idea_search_symbol / idea_symbol_context / idea_change_impact / idea_type_hierarchy for PSI navigation, and idea_shadow_check for zero-disk diagnostics.`,
    );
  }
  if (postgres?.available && postgres.registeredTools.length > 0) {
    guidelines.push(
      `[agent-idea:postgres project=${postgres.projectPath}] ` +
        `Inspect datasources via idea_db_connections / idea_db_schemas / idea_db_objects before querying; always schema-qualify table names; mutating SQL is read-only-blocked by default and permanently blocked on production targets.`,
    );
  }

  if (guidelines.length > 0 && typeof pi.on === "function") {
    pi.on("before_agent_start", (event: any) => {
      if (Array.isArray(event?.systemPromptOptions?.promptGuidelines)) {
        for (const line of guidelines) {
          if (!event.systemPromptOptions.promptGuidelines.includes(line)) {
            event.systemPromptOptions.promptGuidelines.push(line);
          }
        }
        return;
      }
      if (typeof event?.systemPrompt === "string") {
        return { systemPrompt: `${event.systemPrompt}\n\n${guidelines.join("\n")}` };
      }
      return undefined;
    });
  }

  pi.registerCommand?.("idea-status", {
    description: "Show IDEA-PSI-MCP runtime version, workspace binding, and registered tools",
    handler: async (_args: string, ctx: any) => {
      const summary = [
        `IDEA-PSI-MCP v${pluginVersion ?? "unknown"} (${openProjects.length} open projects)`,
        `Semantic: ${semantic?.available ? `${semantic.mode} (${semantic.registeredTools.length} tools)` : (semantic?.reason ?? "disabled")}`,
        `Postgres: ${postgres?.available ? `${postgres.projectPath} (${postgres.registeredTools.length} tools)` : (postgres?.reason ?? "disabled")}`,
      ].join(" | ");
      ctx?.ui?.notify?.(summary, "info");
    },
  });

  return {
    reachable: true,
    pluginVersion,
    openProjects,
    semantic,
    postgres,
  };
}

export default function agentIdeaPiExtension(pi: any): Promise<AgentIdeaExtensionState> {
  return setupAgentIdeaExtension(pi);
}
