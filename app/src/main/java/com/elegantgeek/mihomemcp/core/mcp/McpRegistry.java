package com.elegantgeek.mihomemcp.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** MCP 工具注册表（纯 Java，保序）。 */
public class McpRegistry {

    private final Set<String> names = new LinkedHashSet<>();
    private final List<McpTool> tools = new ArrayList<>();

    public synchronized void register(McpTool tool) {
        if (tool == null || tool.name() == null || tool.name().isEmpty()) return;
        if (names.add(tool.name())) tools.add(tool);
    }

    public synchronized McpTool find(String name) {
        if (name == null) return null;
        for (McpTool t : tools) if (t.name().equals(name)) return t;
        return null;
    }

    public synchronized List<McpTool> listTools() {
        return new ArrayList<>(tools);
    }

    /** 单个工具的 tools/list 定义结构。 */
    public static Map<String, Object> definition(McpTool t) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("name", t.name());
        o.put("description", t.description());
        o.put("inputSchema", t.inputSchema());
        return o;
    }

    /** 全部工具定义（tools/list 返回体）。 */
    public synchronized List<Map<String, Object>> definitions() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (McpTool t : tools) out.add(definition(t));
        return out;
    }

    /** 内置米家原生工具（11 个）；EGM 服务状态查询走宿主 EgmHost/HostApi，不作为 MCP 工具暴露。 */
    public static McpRegistry defaultRegistry() {
        McpRegistry r = new McpRegistry();
        r.register(new ListDevicesTool());
        r.register(new GetDeviceStateTool());
        r.register(new ControlDeviceTool());
        r.register(new ListRoomsTool());
        r.register(new ListScenesTool());
        r.register(new RunSceneTool());
        r.register(new RefreshDevicesTool());
        r.register(new ListSensorsTool());
        r.register(new GetDeviceCapabilitiesTool());
        r.register(new GetDevicePropertiesTool());
        r.register(new SpeakerControlTool());
        return r;
    }
}
