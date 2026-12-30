package dev.lumlase.idea

/** Literal metadata filtering only; no tool invocation or permission changes. */
fun selectCapabilityNames(names: Collection<String>, toolName: String?, q: String?): List<String> {
    require(toolName == null || toolName.matches(Regex("[A-Za-z0-9_]{1,120}"))) { "INVALID_TOOL_NAME" }
    require(q == null || q.length in 1..80 && q.isNotBlank() && q.none { it.isISOControl() }) { "INVALID_CAPABILITY_QUERY" }
    require(toolName == null || q == null) { "SELECT_TOOL_OR_QUERY" }
    require(toolName == null || toolName in names) { "TOOL_NOT_AVAILABLE" }
    return names.distinct().sorted().filter { (toolName == null || it == toolName) && (q == null || it.contains(q, ignoreCase = true)) }
}
