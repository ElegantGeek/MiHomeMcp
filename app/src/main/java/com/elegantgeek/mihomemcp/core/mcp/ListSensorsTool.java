package com.elegantgeek.mihomemcp.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 列出传感器读数（湿度/温度/电量等），可按房间过滤。 */
public class ListSensorsTool implements McpTool {

    @Override public String name() { return "list_sensors"; }

    @Override public String description() { return "列出传感器设备及其湿度、温度、电量读数；可按房间过滤。"; }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("room", ListDevicesTool.schemaProp("string", "按房间名过滤（可选）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        return schema;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        String room = MiniJson.asString(MiniJson.get(args, "room"), "").trim();
        List<McpSensorView> sensors = backend.listSensors(room);
        List<Map<String, Object>> items = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (McpSensorView s : sensors) {
            items.add(s.toMap());
            if (sb.length() > 0) sb.append("；");
            sb.append(s.name);
            if (!s.summary.isEmpty()) sb.append("（").append(s.summary).append("）");
        }
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("sensors", items);
        structured.put("count", sensors.size());
        String text = sensors.isEmpty() ? "暂无传感器读数" : ("共 " + sensors.size() + " 个传感器：" + sb);
        return McpResult.ok(text, structured);
    }
}
