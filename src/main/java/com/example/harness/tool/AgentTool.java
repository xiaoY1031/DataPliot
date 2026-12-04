package com.example.harness.tool;

import com.example.harness.security.SecurityContext;

/** 统一的智能体工具契约，工具负责提供自身定义和执行逻辑。 */
public interface AgentTool {

    ToolDefinition definition();

    ToolResult execute(ToolInvocation invocation);

    /**
     * 可信安全上下文由 ToolExecutor 单独传递，不进入模型生成的工具参数。
     * 现有非数据库工具保持原执行契约，需使用上下文的工具按需覆盖。
     */
    default ToolResult execute(SecurityContext context, ToolInvocation invocation) {
        return execute(invocation);
    }
}
