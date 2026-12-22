package com.elegantgeek.mihomemcp.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 列出米家设备（本地缓存/中继状态，不访问云）。 */
public class ListDevicesTool implements McpTool {

    @Override public String name() { return "list_devices"; }

    @Override public String description() { return "列出米家设备：名称、房间、品类、在线/开关状态与摘要；可按房间过滤。"; }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("scope", schemaProp("string", "all=全部设备，默认 imported 仅已导入设备"));
        props.put("room", schemaProp("string", "按房间名过滤（可选）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        return schema;
    }

    static Map<String, Object> schemaProp(String type, String desc) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("description", desc);
        return p;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        String scope = MiniJson.asString(MiniJson.get(args, "scope"), "imported");
        String room = MiniJson.asString(MiniJson.get(args, "room"), "");
        List<McpDeviceView> devices = backend.listDevices(scope, room == null ? "" : room.trim());
        List<Map<String, Object>> items = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (McpDeviceView d : devices) {
            items.add(d.toMap());
            if (sb.length() > 0) sb.append("；");
            sb.append(d.name);
            String sm = d.summary == null ? "" : d.summary;
            if (!sm.isEmpty()) sb.append("（").append(sm).append("）");
            else sb.append(d.online ? "（在线）" : "（离线）");
        }
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("devices", items);
        structured.put("count", devices.size());
        String text = devices.isEmpty() ? "当前没有米家设备" : ("共 " + devices.size() + " 台：" + sb);
        return McpResult.ok(text, structured);
    }
}
