package com.elegantgeek.mihomemcp.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 列出米家本地场景/自动化。当前米家进程内场景入口尚未探测到，返回能力不支持错误。 */
public class ListScenesTool implements McpTool {

    @Override public String name() { return "list_scenes"; }

    @Override public String description() { return "列出米家场景/自动化（本地入口待真机探测）。"; }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", new LinkedHashMap<>());
        return schema;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        List<McpSceneView> scenes = backend.listScenes();
        List<Map<String, Object>> items = new ArrayList<>();
        for (McpSceneView s : scenes) items.add(s.toMap());
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("scenes", items);
        structured.put("count", items.size());
        String text = scenes.isEmpty() ? "暂未发现可用场景" : ("共 " + scenes.size() + " 个场景");
        return McpResult.ok(text, structured);
    }
}
