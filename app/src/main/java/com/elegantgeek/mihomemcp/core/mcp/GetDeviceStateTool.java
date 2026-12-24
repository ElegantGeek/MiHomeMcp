package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 查询单台设备状态。 */
public class GetDeviceStateTool implements McpTool {

    @Override public String name() { return "get_device_state"; }

    @Override public String description() { return "按设备 id 查询在线/开关、亮度、色温、温度、模式等状态。"; }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", ListDevicesTool.schemaProp("string", "设备 id（必填）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.Collections.singletonList("id"));
        return schema;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        String id = MiniJson.asString(MiniJson.get(args, "id"), "").trim();
        if (id.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少设备 id");
        McpStateView st = backend.getState(id);
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("state", st.toMap());
        structured.put("ok", st.online && !st.stale && (st.error == null || st.error.isEmpty()));
        String text = st.summary == null || st.summary.isEmpty()
                ? (st.online ? (st.on ? "已开启" : "已关闭") : "离线")
                : st.summary;
        if (!st.error.isEmpty()) text = text + "（" + st.error + "）";
        return McpResult.ok(text, structured);
    }
}
