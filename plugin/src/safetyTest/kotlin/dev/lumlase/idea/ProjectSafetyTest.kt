package dev.lumlase.idea
import com.intellij.mcpserver.*
fun main() {
 val listener: ToolCallListener = ProjectSafety()
 val file = McpToolDescriptor("read_file")
 fun idle() = ProjectSafety.barrier.ifIdle {}
 check(idle())
 val normal = McpCallInfo(101)
 listener.beforeMcpToolCall(file, normal); check(!idle())
 listener.afterMcpToolCall(file, emptyList(), null, normal, McpToolCallResult()); check(idle())
 val failed = McpCallInfo(102)
 listener.beforeMcpToolCall(file, failed); check(!idle())
 listener.afterMcpToolCall(file, emptyList(), IllegalStateException("failed"), failed, null); check(idle())
 val a = McpCallInfo(103); val b = McpCallInfo(104)
 listener.beforeMcpToolCall(file, a); listener.beforeMcpToolCall(file, b)
 listener.afterMcpToolCall(file, emptyList(), null, a, null); check(!idle())
 listener.afterMcpToolCall(file, emptyList(), null, b, null); check(idle())
 val own = McpToolDescriptor("agent_idea_project_status"); val info = McpCallInfo(105)
 listener.beforeMcpToolCall(own, info); check(idle())
 listener.afterMcpToolCall(own, emptyList(), null, info, null); check(idle())
 listener.afterMcpToolCall(file, emptyList(), null, normal, null); check(idle())
 println("PROJECT_SAFETY_263_TEST_PASS: success, error, overlapping calls, lease exclusion, duplicate completion")
}
