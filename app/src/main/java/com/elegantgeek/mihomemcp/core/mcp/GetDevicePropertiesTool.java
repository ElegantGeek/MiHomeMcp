package com.elegantgeek.mihomemcp.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 通用实时属性读取：不依赖设备型号，直接读取原生 DeviceController 能力树里任意可读属性。 */
public class GetDevicePropertiesTool implements McpTool {

    @Override public String name() { return "get_device_properties"; }

    @Override public String description() {
        return "实时读取设备原生 DeviceController 能力树中的任意可读属性（返回 siid/piid/nameType/描述/单位/值）。"
                + "可用 names 按属性名筛选（逗号分隔，如 playing-state,volume），也可用 siid+piid 精确读取单个属性；"
                + "不按型号/品类写死，设备能力树新增的属性会自动出现。";
    }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", ListDevicesTool.schemaProp("string", "设备 id 或唯一设备名称（必填）"));
        props.put("names", ListDevicesTool.schemaProp("string", "属性 nameType 或 type，逗号分隔（可选，留空读取全部可读属性）"));
        props.put("siid", ListDevicesTool.schemaProp("integer", "MIoT 服务 id（可选，与 piid 成对）"));
        props.put("piid", ListDevicesTool.schemaProp("integer", "MIoT 属性 id（可选，与 siid 成对）"));
        props.put("includeSensitive", ListDevicesTool.schemaProp("boolean", "是否返回序列号/MAC/SSID 等敏感标识原值，默认 false 脱敏"));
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
        Map<String, Object> req = new LinkedHashMap<>();
        Object names = MiniJson.get(args, "names");
        if (names != null) {
            List<String> list = new ArrayList<>();
            if (names instanceof List) {
                for (Object o : (List<?>) names) {
                    String v = MiniJson.asString(o, "").trim();
                    if (!v.isEmpty()) list.add(v);
                }
            } else {
                String v = MiniJson.asString(names, "").trim();
                if (!v.isEmpty()) {
                    for (String part : v.split("[,，\\s]+")) {
                        if (!part.trim().isEmpty()) list.add(part.trim());
                    }
                }
            }
            if (!list.isEmpty()) req.put("names", list);
        }
        Object siidObj = MiniJson.get(args, "siid");
        Object piidObj = MiniJson.get(args, "piid");
        boolean hasSiid = siidObj != null;
        boolean hasPiid = piidObj != null;
        if (hasSiid != hasPiid) {
            throw new McpException(McpException.CODE_INVALID_PARAMS, "siid 和 piid 需要成对提供");
        }
        if (hasSiid) {
            int siid = MiniJson.asInt(siidObj, 0);
            int piid = MiniJson.asInt(piidObj, 0);
            if (siid <= 0 || piid <= 0) {
                throw new McpException(McpException.CODE_INVALID_PARAMS, "siid 和 piid 必须是正整数");
            }
            req.put("siid", siid);
            req.put("piid", piid);
        }
        if (MiniJson.asBoolean(MiniJson.get(args, "includeSensitive"), false)) req.put("includeSensitive", true);
        Map<String, Object> res = backend.properties(id, req);
        List<Object> items = MiniJson.asList(res.get("properties"));
        if (items == null) items = new ArrayList<>();
        Map<String, Integer> nameCounts = new LinkedHashMap<>();
        for (Object o : items) {
            Map<String, Object> p = MiniJson.asMap(o);
            if (p == null) continue;
            String nt = MiniJson.asString(p.get("nameType"), "");
            if (!nt.isEmpty()) nameCounts.put(nt, nameCounts.getOrDefault(nt, 0) + 1);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("读取到 ").append(items.size()).append(" 个属性");
        if (!items.isEmpty()) sb.append("：");
        int shown = 0;
        for (Object o : items) {
            Map<String, Object> p = MiniJson.asMap(o);
            if (p == null) continue;
            String nt = MiniJson.asString(p.get("nameType"), "");
            if (nt.isEmpty()) nt = MiniJson.asString(p.get("name"), "");
            String key = MiniJson.asString(p.get("key"), "");
            String label = nt.isEmpty() ? key : (nameCounts.getOrDefault(nt, 0) > 1 ? nt + "(" + key + ")" : nt);
            Object v = p.get("value");
            if (v == null && !p.containsKey("value")) continue;
            if (shown > 0) sb.append("；");
            sb.append(label).append("=").append(v == null ? "无读数" : String.valueOf(v));
            if (++shown >= 12) { sb.append("；…"); break; }
        }
        List<Object> missing = MiniJson.asList(res.get("missing"));
        if (missing != null && !missing.isEmpty()) sb.append("；未找到属性：").append(missing);
        return McpResult.ok(sb.toString(), res);
    }
}
