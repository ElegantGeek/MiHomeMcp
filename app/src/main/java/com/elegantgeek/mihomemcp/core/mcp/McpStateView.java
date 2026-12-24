package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 设备状态只读视图（纯 Java）。 */
public class McpStateView {
    public boolean online = false;
    public boolean onlineKnown = false;
    public boolean on = false;
    public boolean onKnown = false;
    public boolean stateKnown = false;
    public int brightness = -1;
    public int colorTemp = -1;
    public double targetTemp = -1;
    public int mode = -1;
    public int playingState = -1;
    public String playingStateName = "";
    public int volume = -1;
    public boolean mute = false;
    public boolean muteKnown = false;
    public Map<String, Object> extra = new LinkedHashMap<>();
    public String summary = "";
    public String error = "";
    public boolean stale = false;
    public String source = "";
    public long ts = 0;

    public Map<String, Object> toMap() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("online", online);
        o.put("onlineKnown", onlineKnown);
        o.put("on", on);
        o.put("onKnown", onKnown);
        o.put("stateKnown", stateKnown);
        o.put("brightness", brightness);
        o.put("colorTemp", colorTemp);
        o.put("targetTemp", targetTemp);
        o.put("mode", mode);
        o.put("playingState", playingState);
        o.put("playingStateName", playingStateName);
        o.put("volume", volume);
        o.put("mute", mute);
        o.put("muteKnown", muteKnown);
        o.put("extra", extra);
        o.put("summary", summary);
        o.put("error", error);
        o.put("stale", stale);
        o.put("source", source);
        o.put("ts", ts);
        return o;
    }
}
