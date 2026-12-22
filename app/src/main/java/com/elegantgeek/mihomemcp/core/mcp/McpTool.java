package com.elegantgeek.mihomemcp.core.mcp;

import java.util.Map;

/** MCP 工具接口（纯 Java）。inputSchema 为 JSON Schema 对象。 */
public interface McpTool {

    /** 工具名（snake_case，如 list_devices）。 */
    String name();

    /** 工具中文可读描述。 */
    String description();

    /** 入参 JSON Schema（properties/required/type）。 */
    Map<String, Object> inputSchema();

    /** 执行工具；参数由注册表/路由层校验后传入。 */
    McpResult call(McpBackend backend, Map<String, Object> args) throws McpException;
}
