package dev.lumlase.idea
import com.intellij.mcpserver.*
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.AnActionListener
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Observe native calls; no tool wrapping, transport changes, or permission changes. */
class ProjectSafety : ToolCallListener, AnActionListener {
    private fun normalizePath(raw: String?): String? = raw?.let {
        runCatching { Path.of(it).toRealPath().toString() }
            .getOrElse { Path.of(raw).toAbsolutePath().normalize().toString() }
    }

    override fun beforeMcpToolCall(mcpToolDescriptor: McpToolDescriptor, additionalData: McpCallInfo) {
        if (!mcpToolDescriptor.name.startsWith("agent_idea_project_")) barrier.enter("${additionalData.callId}:${mcpToolDescriptor.name}")
    }
    override fun afterMcpToolCall(mcpToolDescriptor: McpToolDescriptor, events: List<McpToolSideEffectEvent>, error: Throwable?, callInfo: McpCallInfo, result: McpToolCallResult?) {
        if (!mcpToolDescriptor.name.startsWith("agent_idea_project_")) barrier.leave("${callInfo.callId}:${mcpToolDescriptor.name}")
    }
    override fun beforeActionPerformed(action: AnAction, event: AnActionEvent) {
        normalizePath(event.project?.basePath)?.let { manual.add(it) }
    }
    override fun beforeEditorTyping(c: Char, context: DataContext) {
        normalizePath(CommonDataKeys.PROJECT.getData(context)?.basePath)?.let { manual.add(it) }
    }
    companion object {
        val barrier = CallBarrier()
        val manual = ConcurrentHashMap.newKeySet<String>()
    }
}
