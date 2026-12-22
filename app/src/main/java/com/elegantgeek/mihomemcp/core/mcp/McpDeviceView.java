package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 设备只读视图（纯 Java，跨进程传给 MCP 工具层）。 */
public class McpDeviceView {
    public String id = "";
    public String name = "";
    public String room = "";
    public String model = "";
    public String kind = "unknown";
    public boolean online = false;
    public boolean on = false;
    public boolean stateKnown = false;
    public String summary = "";
    public int brightness = -1;
    public int colorTemp = -1;
    public double targetTemp = -1;
    public int mode = -1;
    public boolean favorite = false;
    public boolean imported = true;
    public boolean isSensor = false;

    public Map<String, Object> toMap() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", id);
        o.put("name", name);
        o.put("room", room);
        o.put("model", model);
        o.put("kind", kind);
        o.put("online", online);
        o.put("on", on);
        o.put("stateKnown", stateKnown);
        o.put("summary", summary);
        o.put("brightness", brightness);
        o.put("colorTemp", colorTemp);
        o.put("targetTemp", targetTemp);
        o.put("mode", mode);
        o.put("favorite", favorite);
        o.put("imported", imported);
        o.put("isSensor", isSensor);
        return o;
    }
}
