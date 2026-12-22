package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 场景只读视图（纯 Java）。当前米家本地场景入口尚未探测到，工具层默认返回空列表。 */
public class McpSceneView {
    public String id = "";
    public String name = "";

    public Map<String, Object> toMap() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", id);
        o.put("name", name);
        return o;
    }
}
