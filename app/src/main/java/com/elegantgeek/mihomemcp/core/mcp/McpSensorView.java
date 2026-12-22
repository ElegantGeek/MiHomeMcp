package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 传感器读数只读视图（纯 Java）。 */
public class McpSensorView {
    public String id = "";
    public String name = "";
    public String room = "";
    public boolean online = false;
    public double humidity = -1;
    public double temperature = -1;
    public int battery = -1;
    public String summary = "";

    public Map<String, Object> toMap() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", id);
        o.put("name", name);
        o.put("room", room);
        o.put("online", online);
        o.put("humidity", humidity);
        o.put("temperature", temperature);
        o.put("battery", battery);
        o.put("summary", summary);
        return o;
    }
}
