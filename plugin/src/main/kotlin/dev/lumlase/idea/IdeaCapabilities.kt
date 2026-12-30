package dev.lumlase.idea

import com.google.gson.JsonParser
import com.intellij.mcpserver.McpToolInvocationMode
import com.intellij.mcpserver.impl.McpServerService

/** Metadata only. Query with all permission/filter providers intact; never call tools or change exposure. */
class IdeaCapabilities {
    fun inspect(toolName: String?, q: String? = null): Map<String, Any?> {
        val service = McpServerService.getInstance()
        val direct = service.getMcpTools(null, true, null, null, McpToolInvocationMode.DIRECT_WITH_ROUTER_ENABLED)
            .associateBy { it.descriptor.name }
        val routed = service.getMcpTools(null, true, null, null, McpToolInvocationMode.VIA_ROUTER)
            .associateBy { it.descriptor.name }
        val available = routed + direct
        require(available.size <= 512) { "TOOL_CATALOG_LIMIT" }
        val selected = selectCapabilityNames(available.keys, toolName, q)
        return mapOf("ok" to true, "clientContext" to "DEFAULT_CLIENT_FILTERS",
            "invocationVerified" to false, "changesExposure" to false,
            "totalTools" to available.size, "matchedTools" to selected.size,
            "tools" to selected.map { name ->
                val descriptor = available.getValue(name).descriptor
                val row = linkedMapOf<String, Any?>("name" to name,
                    "route" to if (name in direct) "DIRECT" else "ROUTER",
                    "requiredParameters" to descriptor.inputSchema.requiredProperties)
                if (toolName != null) {
                    row["description"] = descriptor.description
                    row["inputSchema"] = JsonParser.parseString(descriptor.inputSchema.prettyPrint())
                    row["properties"] = JsonParser.parseString(descriptor.inputSchema.propertiesSchema.toString())
                    row["definitions"] = descriptor.inputSchema.definitions.mapValues { JsonParser.parseString(it.value.toString()) }
                }
                row
            })
    }
}
