package com.elegantgeek.mihomemcp.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * v4.0.0 极简纯 Java JSON 解析/生成（无 Android、无 org.json 依赖），供 MCP 内核在 JVM 单测中使用。
 *
 * <p>只覆盖 MCP JSON-RPC 所需子集：object（LinkedHashMap 保序）、array（ArrayList）、
 * string、number（Double/Integer/Long）、boolean、null。不支持 NaN/Infinity、注释、尾逗号。</p>
 */
public final class MiniJson {

    public static class JsonException extends RuntimeException {
        public JsonException(String msg) { super(msg); }
        public JsonException(String msg, Throwable cause) { super(msg, cause); }
    }

    private final char[] s;
    private int i = 0;

    private MiniJson(String src) { this.s = src == null ? new char[0] : src.toCharArray(); }

    /** 解析 JSON 文本；非法结构抛 {@link JsonException}。 */
    public static Object parse(String src) {
        MiniJson p = new MiniJson(src);
        p.ws();
        Object v = p.value();
        p.ws();
        if (p.i < p.s.length) throw new JsonException("尾部多余字符 @ " + p.i);
        return v;
    }

    /** 序列化为 JSON 文本。 */
    public static String write(Object v) {
        StringBuilder sb = new StringBuilder(256);
        append(sb, v);
        return sb.toString();
    }

    // ---------------- 解析 ----------------

    private Object value() {
        ws();
        if (i >= s.length) throw new JsonException("值缺失 @ " + i);
        char c = s[i];
        switch (c) {
            case '{': return object();
            case '[': return array();
            case '"': return string();
            case 't': literal("true"); return Boolean.TRUE;
            case 'f': literal("false"); return Boolean.FALSE;
            case 'n': literal("null"); return null;
            default: return number();
        }
    }

    private Map<String, Object> object() {
        Map<String, Object> out = new LinkedHashMap<>();
        i++; // {
        ws();
        if (i < s.length && s[i] == '}') { i++; return out; }
        while (true) {
            ws();
            String k = string();
            ws();
            expect(':');
            Object v = value();
            out.put(k, v);
            ws();
            if (i < s.length && s[i] == ',') { i++; continue; }
            expect('}');
            return out;
        }
    }

    private List<Object> array() {
        List<Object> out = new ArrayList<>();
        i++; // [
        ws();
        if (i < s.length && s[i] == ']') { i++; return out; }
        while (true) {
            out.add(value());
            ws();
            if (i < s.length && s[i] == ',') { i++; continue; }
            expect(']');
            return out;
        }
    }

    private String string() {
        if (s[i] != '"') throw new JsonException("字符串起始引号缺失 @ " + i);
        i++;
        StringBuilder sb = new StringBuilder();
        while (i < s.length) {
            char c = s[i++];
            if (c == '"') return sb.toString();
            if (c == '\\') {
                if (i >= s.length) throw new JsonException("转义截断 @ " + i);
                char e = s[i++];
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 > s.length) throw new JsonException("\\u 截断 @ " + i);
                        sb.append((char) Integer.parseInt(new String(s, i, 4), 16));
                        i += 4;
                        break;
                    default: throw new JsonException("非法转义 \\" + e + " @ " + i);
                }
            } else {
                sb.append(c);
            }
        }
        throw new JsonException("字符串未闭合 @ " + (i - 1));
    }

    private Object number() {
        int start = i;
        while (i < s.length && "-+0123456789.eE".indexOf(s[i]) >= 0) i++;
        String num = new String(s, start, i - start);
        if (num.isEmpty()) throw new JsonException("非法数字 @ " + start);
        try {
            if (num.matches("-?\\d+")) {
                long l = Long.parseLong(num);
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return (int) l;
                return l;
            }
            return Double.parseDouble(num);
        } catch (NumberFormatException e) {
            throw new JsonException("非法数字 " + num, e);
        }
    }

    private void literal(String lit) {
        for (int k = 0; k < lit.length(); k++) {
            if (i >= s.length || s[i] != lit.charAt(k)) throw new JsonException("字面量错误 @ " + i);
            i++;
        }
    }

    private void expect(char c) {
        if (i >= s.length || s[i] != c) throw new JsonException("期望 '" + c + "' @ " + i);
        i++;
    }

    private void ws() {
        while (i < s.length && Character.isWhitespace(s[i])) i++;
    }

    // ---------------- 生成 ----------------

    private static void append(StringBuilder sb, Object v) {
        if (v == null) { sb.append("null"); return; }
        if (v instanceof String) { appendString(sb, (String) v); return; }
        if (v instanceof Boolean) { sb.append(((Boolean) v) ? "true" : "false"); return; }
        if (v instanceof Number) { appendNumber(sb, (Number) v); return; }
        if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) sb.append(',');
                first = false;
                appendString(sb, String.valueOf(e.getKey()));
                sb.append(':');
                append(sb, e.getValue());
            }
            sb.append('}');
            return;
        }
        if (v instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object o : (List<?>) v) {
                if (!first) sb.append(',');
                first = false;
                append(sb, o);
            }
            sb.append(']');
            return;
        }
        appendString(sb, String.valueOf(v));
    }

    private static void appendNumber(StringBuilder sb, Number n) {
        if (n instanceof Integer || n instanceof Long) { sb.append(n.longValue()); return; }
        double d = n.doubleValue();
        if (d == Math.rint(d) && !Double.isInfinite(d)) sb.append((long) d);
        else sb.append(Double.toString(d));
    }

    private static void appendString(StringBuilder sb, String v) {
        sb.append('"');
        for (int k = 0; k < v.length(); k++) {
            char c = v.charAt(k);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }

    // ---------------- 访问助手（纯 Java，避免各层重复判空） ----------------

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object v) { return v instanceof Map ? (Map<String, Object>) v : null; }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object v) { return v instanceof List ? (List<Object>) v : null; }

    public static Object get(Map<String, Object> m, String k) { return m == null ? null : m.get(k); }

    public static String asString(Object v, String def) {
        return v == null ? def : String.valueOf(v);
    }

    public static double asDouble(Object v, double def) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return def; }
    }

    public static int asInt(Object v, int def) {
        return (int) asDouble(v, def);
    }

    public static boolean asBoolean(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean) return (Boolean) v;
        String s = String.valueOf(v).trim().toLowerCase();
        return s.equals("true") || s.equals("on") || s.equals("1");
    }
}
