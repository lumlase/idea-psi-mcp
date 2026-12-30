package com.intellij.mcpserver
class McpToolDescriptor(val name: String)
class McpCallInfo(val callId: Int)
class McpToolSideEffectEvent
class McpToolCallResult
interface ToolCallListener {
 fun beforeMcpToolCall(mcpToolDescriptor: McpToolDescriptor, additionalData: McpCallInfo) {}
 fun afterMcpToolCall(mcpToolDescriptor: McpToolDescriptor, events: List<McpToolSideEffectEvent>, error: Throwable?, callInfo: McpCallInfo, result: McpToolCallResult?) {}
}
