package com.elegantgeek.mihomemcp.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 读取设备在米家原生控制器里的能力树：可写属性、动作、枚举/范围。 */
public class GetDeviceCapabilitiesTool implements McpTool {

    @Override public String name() { return "get_device_capabilities"; }

    @Override public String description() {
        return "读取米家原生控制器（DeviceController）暴露的设备能力树：服务、属性（nameType/可读可写/单位/枚举/范围）、动作。"
                + "用于得知该设备能执行哪些 set_prop 属性名与 call_action 动作名。";
    }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", ListDevicesTool.schemaProp("string", "设备 id 或唯一设备名称（必填）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.Collections.singletonList("id"));
        return schema;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        String id = MiniJson.asString(MiniJson.get(args, "id"), "").trim();
        if (id.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少设备 id 或名称");
        Map<String, Object> caps = backend.capabilities(id);
        StringBuilder sb = new StringBuilder();
        boolean hasController = MiniJson.asBoolean(caps.get("hasController"), false);
        List<Object> props = MiniJson.asList(caps.get("properties"));
        List<Object> acts = MiniJson.asList(caps.get("actions"));
        if (props == null) props = new ArrayList<>();
        if (acts == null) acts = new ArrayList<>();
        sb.append(hasController ? "原生控制器可用" : "原生控制器为空");
        sb.append("，属性 ").append(props.size()).append(" 个，动作 ").append(acts.size()).append(" 个");
        if (!props.isEmpty()) {
            sb.append("。可写属性：");
            boolean first = true;
            for (Object o : props) {
                Map<String, Object> p = MiniJson.asMap(o);
                if (p == null) continue;
                Map<String, Object> ac = MiniJson.asMap(p.get("access"));
                boolean writable = ac != null && MiniJson.asBoolean(ac.get("writable"), false);
                if (!writable) continue;
                if (!first) sb.append("、");
                first = false;
                String nt = MiniJson.asString(p.get("nameType"), "");
                if (nt.isEmpty()) nt = MiniJson.asString(p.get("name"), "");
                sb.append(nt);
            }
            if (first) sb.append("无");
        }
        if (!acts.isEmpty()) {
            sb.append("。动作：");
            boolean first = true;
            for (Object o : acts) {
                Map<String, Object> a = MiniJson.asMap(o);
                if (a == null) continue;
                if (!first) sb.append("、");
                first = false;
                String nt = MiniJson.asString(a.get("nameType"), "");
                if (nt.isEmpty()) nt = MiniJson.asString(a.get("name"), "");
                sb.append(nt);
            }
        }
        return McpResult.ok(sb.toString(), caps);
    }
}