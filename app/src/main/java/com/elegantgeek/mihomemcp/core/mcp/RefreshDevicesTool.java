package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 触发设备列表/状态刷新（走既有中继刷新链路）。 */
public class RefreshDevicesTool implements McpTool {

    @Override public String name() { return "refresh_devices"; }

    @Override public String description() { return "刷新米家设备列表与状态缓存。"; }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", new LinkedHashMap<>());
        return schema;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        McpControlResult r = backend.refreshDevices();
        Map<String, Object> structured = new LinkedHashMap<>(r.toMap());
        if (!r.ok) {
            return McpResult.error(McpException.CODE_BACKEND_FAILED, r.error.isEmpty() ? "刷新失败" : r.error);
        }
        return McpResult.ok(r.reply.isEmpty() ? "已刷新设备列表" : r.reply, structured);
    }
}
