package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 控制/执行结果只读视图（纯 Java）。 */
public class McpControlResult {
    public boolean ok = false;
    public String reply = "";
    public boolean verified = false;
    public boolean dispatched = false;
    public boolean confirmed = false;
    public String status = "";
    public String skipped = "";
    public boolean busy = false;
    public boolean interrupted = false;
    public boolean unsupported = false;
    public String error = "";
    public String action = "";
    public String api = "";
    public McpStateView state = null;
    public Map<String, Object> readback = new LinkedHashMap<>();
    public Map<String, Object> extra = new LinkedHashMap<>();

    public Map<String, Object> toMap() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("ok", ok);
        o.put("reply", reply);
        o.put("verified", verified);
        o.put("dispatched", dispatched);
        o.put("confirmed", confirmed);
        o.put("status", status);
        o.put("skipped", skipped);
        o.put("busy", busy);
        o.put("interrupted", interrupted);
        o.put("unsupported", unsupported);
        o.put("error", error);
        o.put("action", action);
        o.put("api", api);
        if (state != null) o.put("state", state.toMap());
        o.put("readback", readback);
        o.put("extra", extra);
        return o;
    }
}
