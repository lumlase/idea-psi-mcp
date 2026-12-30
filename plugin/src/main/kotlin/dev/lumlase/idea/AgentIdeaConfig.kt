package dev.lumlase.idea

import java.io.File
import java.nio.file.Path

/**
 * Runtime configuration for IDEA-PSI-MCP.
 *
 * All environment-specific boundaries (control port, blocked aggregate roots) are
 * configurable via JVM system properties or environment variables with zero hardcoded paths.
 */
object AgentIdeaConfig {
    const val PLUGIN_ID: String = "dev.lumlase.idea-psi-mcp"
    const val CONTROL_SERVER_NAME: String = "idea-psi-mcp-control"

    fun controlPort(): Int {
        val raw = System.getProperty("idea.psi.mcp.control.port")
            ?: System.getProperty("agent.idea.control.port")
            ?: System.getProperty("lumlase.idea.control.port")
            ?: System.getenv("IDEA_PSI_MCP_CONTROL_PORT")
            ?: System.getenv("AGENT_IDEA_CONTROL_PORT")
            ?: "64344"
        return raw.trim().toInt()
    }

    /**
     * Optional comma- or path-separator-delimited list of aggregate root paths that
     * must not be bound as code-editing worktrees (e.g. a multi-repo parent workspace).
     */
    fun blockedAggregateRoots(): Set<Path> {
        val raw = System.getProperty("idea.psi.mcp.blocked.roots")
            ?: System.getProperty("agent.idea.blocked.roots")
            ?: System.getenv("IDEA_PSI_MCP_BLOCKED_ROOTS")
            ?: System.getenv("AGENT_IDEA_BLOCKED_ROOTS")
            ?: return emptySet()
        return raw.split(',', File.pathSeparatorChar)
            .mapNotNull { token ->
                val trimmed = token.trim()
                if (trimmed.isEmpty()) null
                else runCatching {
                    val p = Path.of(trimmed)
                    if (java.nio.file.Files.exists(p)) p.toRealPath() else p.toAbsolutePath().normalize()
                }.getOrNull()
            }
            .toSet()
    }

    fun isBlockedAggregateRoot(path: Path): Boolean {
        val blocked = blockedAggregateRoots()
        if (blocked.isEmpty()) return false
        val normalized = runCatching { path.toRealPath() }.getOrElse { path.toAbsolutePath().normalize() }
        return normalized in blocked
    }

    fun isBlockedAggregateRootPath(pathStr: String): Boolean {
        val blocked = blockedAggregateRoots()
        if (blocked.isEmpty()) return false
        val p = runCatching {
            val raw = Path.of(pathStr)
            if (java.nio.file.Files.exists(raw)) raw.toRealPath() else raw.toAbsolutePath().normalize()
        }.getOrNull() ?: return false
        return p in blocked
    }
}
