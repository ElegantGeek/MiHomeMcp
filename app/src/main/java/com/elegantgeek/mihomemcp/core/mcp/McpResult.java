package com.elegantgeek.mihomemcp.core.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 工具调用结果载体（纯 Java）。content 为 MCP 风格文本内容，structuredContent 为结构化数据。 */
public class McpResult {
    public boolean isError = false;
    public int code = 0;
    public String message = "";
    public String contentText = "";
    public Map<String, Object> structured = new LinkedHashMap<>();

    public static McpResult ok(String text, Map<String, Object> structured) {
        McpResult r = new McpResult();
        r.contentText = text == null ? "" : text;
        if (structured != null) r.structured.putAll(structured);
        return r;
    }

    public static McpResult error(int code, String message) {
        McpResult r = new McpResult();
        r.isError = true;
        r.code = code;
        r.message = message == null ? "" : message;
        r.structured.put("ok", false);
        r.structured.put("code", code);
        r.structured.put("error", r.message);
        return r;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> textItem = new LinkedHashMap<>();
        textItem.put("type", "text");
        textItem.put("text", contentText);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("content", Collections.singletonList(textItem));
        o.put("structuredContent", structured);
        o.put("isError", isError);
        if (isError) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", code);
            err.put("message", message);
            o.put("error", err);
        }
        return o;
    }
}
