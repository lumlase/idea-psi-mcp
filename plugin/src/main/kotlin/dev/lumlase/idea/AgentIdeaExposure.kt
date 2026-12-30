package dev.lumlase.idea

import com.intellij.mcpserver.*
import com.intellij.mcpserver.impl.McpServerService
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

class AgentIdeaExposure : McpToolFilterProvider {
    override fun applyFilters(context: McpToolFilterProvider.McpToolFilterContext, clientInfo: Implementation?,
                              sessionOptions: McpServerService.McpSessionOptions?, invocationMode: McpToolInvocationMode) {
        // Never re-enable tools disabled by user/security filters; router invocation stays intact.
        if (invocationMode == McpToolInvocationMode.VIA_ROUTER) return
        context.updateState(routerOnly = true) { it.descriptor.name !in DIRECT }
        context.updateState(routerOnly = false) { it.descriptor.name in DIRECT }
    }
    override fun getUpdates(clientInfo: Implementation?, scope: CoroutineScope,
                            sessionOptions: McpServerService.McpSessionOptions?, invocationMode: McpToolInvocationMode): Flow<Unit> = emptyFlow()
    companion object {
        val DIRECT = setOf(
            "agent_idea_symbol_context", "agent_idea_change_impact",
            "read_file", "apply_patch", "create_new_file",
            "search_file", "search_text", "search_regex", "search_symbol",
            "get_symbol_info", "analyze_calls", "get_file_problems", "lint_files",
            "rename_refactoring", "reformat_file", "optimize_imports",
            "get_project_modules", "get_project_dependencies",
            "list_database_connections", "list_database_schemas",
            "list_schema_object_kinds", "list_schema_objects",
            "get_database_object_description", "execute_sql_query", "fetch_query_result",
            "agent_idea_project_acquire", "agent_idea_project_status",
            "agent_idea_project_release", "agent_idea_project_reclaim",
            "execute_tool", "agent_idea_projects", "agent_idea_config_cleanup",
        )
    }
}
