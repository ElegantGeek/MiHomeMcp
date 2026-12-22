package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 列出设备所在房间（去重）。 */
public class ListRoomsTool implements McpTool {

    @Override public String name() { return "list_rooms"; }

    @Override public String description() { return "列出当前米家设备涉及的房间名称。"; }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", new LinkedHashMap<>());
        return schema;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        List<String> rooms = backend.listRooms();
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("rooms", rooms);
        structured.put("count", rooms.size());
        String text = rooms.isEmpty() ? "暂无房间信息" : ("房间：" + String.join("、", rooms));
        return McpResult.ok(text, structured);
    }
}
