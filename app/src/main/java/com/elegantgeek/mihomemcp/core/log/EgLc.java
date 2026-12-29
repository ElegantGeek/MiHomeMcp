package com.elegantgeek.mihomemcp.core.log;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/**
 * EGLC（Elegant Geek Log Core）0.17.0 Android 侧门面（对齐 eglc skill V0.18.2 非 Rust 宿主边界）。
 *
 * <p>日志写入与查询全部交给纯 Rust 的 EGLC SDK（libmihome_eglc.so）：
 * 单一结构化记录流（级别 / target / message / fields / 源位置 / 线程），
 * 分段存储、完整过滤、游标分页（has_more / next_cursor）、JSONL 导出、统计与清理。
 * 进程内只开一个 Core（JNI 侧由 OnceLock + Mutex<Option<Core>> 管理，支持幂等 init /
 * 幂等 close / 关闭后重开）；原生库不可用时退化为内存环形缓冲，保证宿主不崩。</p>
 */
public final class EgLc {
    private static final String TAG = "EgLc";
    private static final String APP_ID = "MiHomeMcp";
    private static final int MAX_FALLBACK = 400;
    private static final int DEFAULT_LIMIT = 200;
    private static final int MAX_LIMIT = 10000;

    public static final int TRACE = 0;
    public static final int DEBUG = 1;
    public static final int INFO = 2;
    public static final int WARN = 3;
    public static final int ERROR = 4;
    public static final int FATAL = 5;

    private static volatile boolean sLoaded;
    private static volatile boolean sInited;
    private static volatile boolean sInitOk;
    private static volatile String sLoadError = "";
    private static volatile Context sAppContext;
    private static final ArrayDeque<String> FALLBACK = new ArrayDeque<>();

    private EgLc() {}

    public static synchronized boolean init(Context ctx) {
        if (sInited) return sInitOk;
        sInited = true;
        if (ctx == null) {
            sInitOk = false;
            return false;
        }
        try {
            Context app = ctx.getApplicationContext();
            sAppContext = app;
            if (!sLoaded) {
                try {
                    com.elegantgeek.mihomemcp.core.NativeLib.setContext(app);
                    com.elegantgeek.mihomemcp.core.NativeLib.ensureLoaded("mihome_eglc");
                    sLoaded = true;
                    sLoadError = "";
                } catch (Throwable t) {
                    sLoaded = false;
                    sLoadError = t.getClass().getSimpleName() + ": " + t.getMessage();
                }
            }
            if (!sLoaded) { sInitOk = false; return false; }
            String version = "1.9.0";
            try {
                version = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName;
            } catch (Throwable ignored) {
            }
            File dir = new File(app.getFilesDir(), "eglc");
            int rc = nativeInit(dir.getAbsolutePath(), APP_ID, version);
            sInitOk = rc == 0;
            if (!sInitOk) sLoadError = nativeLastError();
        } catch (Throwable t) {
            sInitOk = false;
            sLoadError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return sInitOk;
    }

    /**
     * 显式关闭并释放原生 Core 句柄（幂等；关闭后下次写入/查询会自动重新打开）。
     * 一般由进程退出或显式资源释放调用，面板正常运行期间不需要调用。
     */
    public static synchronized void close() {
        if (sLoaded) {
            try { nativeClose(); } catch (Throwable ignored) {}
        }
        sInitOk = false;
        sInited = false;
    }

    public static boolean isAvailable() {
        return sLoaded && sInitOk;
    }

    public static String loadError() {
        if (!sLoaded) return sLoadError;
        if (!sInitOk) {
            try { return nativeLastError(); } catch (Throwable ignored) {}
        }
        return sLoadError;
    }

    /**
     * 写入审计事件。统一映射到结构化日志：target=action；phase 为 fail 记 Error，
     * 含 warn 记 Warn，其余 Info；phase 合并进 fields，非法 JSON 保留在 _raw。
     */
    public static void event(String action, String phase, String message, String fieldsJson) {
        if (!ensure()) {
            fallback("[" + action + "] " + message);
            return;
        }
        try {
            String p = phase == null ? "" : phase.trim();
            int level = levelForPhase(p);
            String merged = mergeFields(fieldsJson, p);
            nativeDiag(level, nz(action), nz(message), merged);
        } catch (Throwable t) {
            fallback("[" + action + "] " + message);
        }
    }

    /** 写入诊断日志。level 使用 TRACE..FATAL 常量。 */
    public static void diag(int level, String target, String message, String fieldsJson) {
        if (!ensure()) {
            fallback("[" + target + "] " + message);
            return;
        }
        try {
            String fields = normalizeFields(fieldsJson);
            nativeDiag(level, nz(target), nz(message), fields);
        } catch (Throwable t) {
            fallback("[" + target + "] " + message);
        }
    }

    /** 把旧版整行日志写入（目标固定 app，级别 Info）。 */
    public static void logLine(String tag, String line) {
        diag(INFO, tag == null || tag.isEmpty() ? "app" : tag, line == null ? "" : line, "{}");
    }

    /**
     * 完整过滤查询（返回 Page JSON：items / has_more / next_cursor / count）。
     * 过滤键：min_level / max_level（0..5 或级别名）、from_ns / to_ns、
     * target_prefix、keyword、cursor、limit、order（oldest/newest）。
     */
    public static JSONObject query(JSONObject filters) {
        JSONObject q = buildQuery(filters);
        if (!ensure()) return fallbackPage(q);
        try {
            String raw = nativeQuery(q.toString());
            if (raw == null || raw.isEmpty()) return fallbackPage(q);
            JSONObject page = new JSONObject(raw);
            if (!page.has("items")) page.put("items", new JSONArray());
            if (!page.has("has_more")) page.put("has_more", false);
            if (!page.has("next_cursor")) page.put("next_cursor", JSONObject.NULL);
            if (!page.has("count")) page.put("count", page.optJSONArray("items").length());
            return page;
        } catch (Throwable t) {
            return fallbackPage(q);
        }
    }

    /** 读取最近日志并格式化为面板用的多行文本（旧→新展示）。 */
    public static String recentText(int maxLines) {
        int limit = Math.max(1, Math.min(maxLines > 0 ? maxLines : 200, 1000));
        JSONObject filters = new JSONObject();
        try {
            filters.put("limit", limit);
            filters.put("order", "newest");
        } catch (Throwable ignored) {}
        JSONObject page = query(filters);
        JSONArray items = page.optJSONArray("items");
        if (items == null || items.length() == 0) return "";
        // NewestFirst 分页结果为新→旧，展示时反转为旧→新。
        ArrayList<String> lines = new ArrayList<>();
        for (int i = items.length() - 1; i >= 0; i--) {
            JSONObject r = items.optJSONObject(i);
            if (r == null) continue;
            lines.add(formatRecord(r));
        }
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(l);
        }
        return sb.toString();
    }

    /** 结构化统计（records / bytes / segments / dropped / oldest_ns / newest_ns）。 */
    public static JSONObject stats() {
        if (!ensure()) return fallbackStats();
        try {
            String s = nativeStats();
            if (s == null || s.trim().isEmpty() || "{}".equals(s.trim())) return fallbackStats();
            return new JSONObject(s);
        } catch (Throwable t) {
            return fallbackStats();
        }
    }

    public static String statsJson() {
        return stats().toString();
    }

    /** 导出全部记录到宿主指定的 app 私有目录文件；失败返回空串。 */
    public static String exportDefault() {
        return exportDefault(null);
    }

    /** 按过滤条件导出 JSONL（忽略 cursor/limit，按 order 写出全部匹配项）；失败返回空串。 */
    public static String exportDefault(JSONObject filters) {
        if (!ensure()) return "";
        File out;
        try {
            Context ctx = appContext();
            if (ctx == null) return "";
            File base = ctx.getExternalFilesDir(null);
            if (base == null) base = ctx.getFilesDir();
            File dir = new File(base, "exports");
            if (!dir.exists() && !dir.mkdirs()) return "";
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date());
            out = new File(dir, "MiHomeMcp-" + stamp + ".jsonl");
        } catch (Throwable t) {
            return "";
        }
        try {
            JSONObject q = buildQuery(filters);
            // 导出忽略 cursor/limit，保留过滤与原顺序。
            q.remove("cursor");
            String p = nativeExport(q.toString(), out.getAbsolutePath());
            return p == null || p.isEmpty() ? "" : p;
        } catch (Throwable t) {
            return "";
        }
    }

    public static long clear() {
        return clearBefore(0);
    }

    /**
     * 清理早于 beforeNs 的整段；0 清空全部（含活跃段）。返回删除分段数，失败 -1。
     */
    public static long clearBefore(long beforeNs) {
        synchronized (FALLBACK) { FALLBACK.clear(); }
        if (!ensure()) return -1;
        try {
            return nativeClear(Math.max(0L, beforeNs));
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 构造传给 JNI 的查询 JSON；未提供的项保持默认。 */
    public static JSONObject buildQuery(JSONObject filters) {
        JSONObject q = new JSONObject();
        try {
            if (filters == null) {
                q.put("limit", DEFAULT_LIMIT);
                q.put("order", "newest");
                return q;
            }
            int min = levelFilter(filters, "min_level");
            if (min >= 0) q.put("min_level", min);
            int max = levelFilter(filters, "max_level");
            if (max >= 0) q.put("max_level", max);
            long fromNs = filters.optLong("from_ns", 0L);
            long toNs = filters.optLong("to_ns", 0L);
            if (fromNs > 0) q.put("from_ns", fromNs);
            if (toNs > 0) q.put("to_ns", toNs);
            String targetPrefix = filters.optString("target_prefix", "");
            if (targetPrefix != null && !targetPrefix.isEmpty()) q.put("target_prefix", targetPrefix);
            String keyword = filters.optString("keyword", "");
            if (keyword != null && !keyword.isEmpty()) q.put("keyword", keyword);
            String cursor = filters.optString("cursor", "");
            if (cursor != null && !cursor.trim().isEmpty()) q.put("cursor", cursor.trim());
            int limit = filters.optInt("limit", DEFAULT_LIMIT);
            q.put("limit", Math.max(1, Math.min(limit, MAX_LIMIT)));
            String order = filters.optString("order", "newest");
            q.put("order", normalizeOrder(order));
        } catch (Throwable ignored) {}
        return q;
    }

    private static int levelFilter(JSONObject filters, String key) {
        if (filters == null || !filters.has(key) || filters.isNull(key)) return -1;
        Object raw = filters.opt(key);
        if (raw instanceof Number) {
            int v = ((Number) raw).intValue();
            return v >= 0 && v <= 5 ? v : -1;
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim().toLowerCase(Locale.ROOT);
            if (s.isEmpty()) return -1;
            try {
                int v = Integer.parseInt(s);
                return v >= 0 && v <= 5 ? v : -1;
            } catch (Throwable ignored) {}
            switch (s) {
                case "trace": return TRACE;
                case "debug": return DEBUG;
                case "info": return INFO;
                case "warn": case "warning": return WARN;
                case "error": return ERROR;
                case "fatal": return FATAL;
                default: return -1;
            }
        }
        return -1;
    }

    private static String normalizeOrder(String order) {
        String s = order == null ? "" : order.trim().toLowerCase(Locale.ROOT);
        if ("oldest".equals(s) || "oldest_first".equals(s) || "asc".equals(s)) return "oldest";
        return "newest";
    }

    private static int levelForPhase(String phase) {
        String p = phase.toLowerCase(Locale.ROOT);
        if (p.equals("fail") || p.equals("error") || p.equals("fatal")) return ERROR;
        if (p.contains("warn")) return WARN;
        return INFO;
    }

    /** 原样交给 SDK：合法 JSON 对象会压成单行，非法 JSON 由 SDK 包装为 {"_raw":...}。 */
    private static String normalizeFields(String fieldsJson) {
        if (fieldsJson == null || fieldsJson.trim().isEmpty()) return "{}";
        return fieldsJson;
    }

    private static String mergeFields(String fieldsJson, String phase) {
        JSONObject obj = new JSONObject();
        String raw = fieldsJson == null ? "" : fieldsJson.trim();
        if (!raw.isEmpty()) {
            try {
                obj = new JSONObject(raw);
            } catch (Throwable t) {
                try {
                    obj = new JSONObject();
                    obj.put("_raw", raw);
                } catch (Throwable ignored) {}
            }
        }
        if (phase != null && !phase.isEmpty()) {
            try { obj.put("phase", phase); } catch (Throwable ignored) {}
        }
        return obj.toString();
    }

    private static JSONObject fallbackPage(JSONObject q) {
        JSONArray items = new JSONArray();
        ArrayList<String> lines = new ArrayList<>();
        synchronized (FALLBACK) {
            for (String s : FALLBACK) lines.add(s);
        }
        String keyword = q.optString("keyword", "").toLowerCase(Locale.ROOT);
        String targetPrefix = q.optString("target_prefix", "");
        int limit = Math.max(1, Math.min(q.optInt("limit", DEFAULT_LIMIT), MAX_LIMIT));
        String order = q.optString("order", "newest");
        if (!"oldest".equals(order)) java.util.Collections.reverse(lines);
        int count = 0;
        for (String line : lines) {
            if (count >= limit) break;
            if (targetPrefix != null && !targetPrefix.isEmpty() && !"fallback".startsWith(targetPrefix)) continue;
            if (keyword != null && !keyword.isEmpty() && !line.toLowerCase(Locale.ROOT).contains(keyword)) continue;
            try {
                JSONObject item = new JSONObject();
                item.put("ts", "");
                item.put("level", "info");
                item.put("target", "fallback");
                item.put("message", line);
                item.put("fields", new JSONObject());
                items.put(item);
                count++;
            } catch (Throwable ignored) {}
        }
        JSONObject page = new JSONObject();
        try {
            page.put("items", items);
            page.put("has_more", false);
            page.put("next_cursor", JSONObject.NULL);
            page.put("count", count);
        } catch (Throwable ignored) {}
        return page;
    }

    private static JSONObject fallbackStats() {
        JSONObject o = new JSONObject();
        try {
            o.put("records", FALLBACK.size());
            o.put("bytes", 0);
            o.put("segments", 0);
            o.put("dropped", 0);
            o.put("oldest_ns", 0);
            o.put("newest_ns", 0);
        } catch (Throwable ignored) {}
        return o;
    }

    private static String formatRecord(JSONObject r) {
        String ts = r.optString("ts", "");
        String t = ts;
        if (ts.length() >= 19 && ts.charAt(10) == 'T') {
            t = ts.substring(5, 10) + " " + ts.substring(11, 19);
        }
        String target = r.optString("target", "app");
        String level = r.optString("level", "info");
        String message = r.optString("message", "");
        String label;
        switch (level == null ? "" : level.toLowerCase(Locale.ROOT)) {
            case "trace": label = "[TRACE] "; break;
            case "debug": label = "[DEBUG] "; break;
            case "warn": label = "[WARN] "; break;
            case "error": label = "[ERROR] "; break;
            case "fatal": label = "[FATAL] "; break;
            case "info": label = "[INFO] "; break;
            default: label = "[" + level.toUpperCase(Locale.ROOT) + "] ";
        }
        return t + " [" + target + "] " + label + message;
    }

    private static Context appContext() {
        if (sAppContext != null) return sAppContext;
        // 没有 Context 时尝试从 ActivityThread 拿 Application。
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getDeclaredMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                sAppContext = (Context) app;
                return sAppContext;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean ensure() {
        if (!sLoaded) return false;
        if (sInitOk) return true;
        if (sInited) return false;
        Context app = appContext();
        if (app != null) return init(app);
        return false;
    }

    private static void fallback(String line) {
        Log.i(TAG, line);
        synchronized (FALLBACK) {
            FALLBACK.addLast(line);
            while (FALLBACK.size() > MAX_FALLBACK) FALLBACK.pollFirst();
        }
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static native int nativeInit(String dir, String appId, String appVersion);
    private static native int nativeIsOpen();
    private static native String nativeLastError();
    private static native int nativeDiag(int level, String target, String message, String fields);
    private static native String nativeQuery(String queryJson);
    private static native String nativeStats();
    private static native String nativeExport(String queryJson, String outPath);
    private static native long nativeClear(long beforeNs);
    private static native int nativeClose();
}
