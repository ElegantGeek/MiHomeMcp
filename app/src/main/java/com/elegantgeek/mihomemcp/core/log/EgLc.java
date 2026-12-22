package com.elegantgeek.mihomemcp.core.log;

import android.content.Context;
import android.content.pm.PackageManager;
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
 * EGLC（Elegant Geek Log Core）Android 侧门面。
 *
 * <p>日志写入与查询全部交给纯 Rust 的 EGLC SDK（libmihome_eglc.so）：
 * event 审计流 + diag 诊断流，分段存储、游标分页与 JSONL 导出。
 * 进程内只开一个 Core；原生库不可用时退化为内存环形缓冲，保证宿主不崩。</p>
 */
public final class EgLc {
    private static final String TAG = "EgLc";
    private static final String APP_ID = "MiHomeMcp";
    private static final int MAX_FALLBACK = 400;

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
            String version = "1.2.0";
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

    /** 写入审计事件（event 流）。fieldsJson 必须是 JSON 对象字符串，可为空。 */
    public static void event(String action, String phase, String message, String fieldsJson) {
        if (!ensure()) {
            fallback("[" + action + "] " + message);
            return;
        }
        try {
            nativeEvent(nz(action), nz(phase), nz(message), nz(fieldsJson));
        } catch (Throwable t) {
            fallback("[" + action + "] " + message);
        }
    }

    /** 写入诊断日志（diag 流）。level 使用 TRACE..FATAL 常量。 */
    public static void diag(int level, String target, String message, String fieldsJson) {
        if (!ensure()) {
            fallback("[" + target + "] " + message);
            return;
        }
        try {
            nativeDiag(level, nz(target), nz(message), nz(fieldsJson));
        } catch (Throwable t) {
            fallback("[" + target + "] " + message);
        }
    }

    /** 把旧版整行日志写入 diag 流（目标固定 app）。 */
    public static void logLine(String tag, String line) {
        diag(INFO, tag == null || tag.isEmpty() ? "app" : tag, line == null ? "" : line, "{}");
    }

    /** 读取最近日志并格式化为面板用的多行文本。 */
    public static String recentText(int maxLines) {
        int limit = Math.max(1, Math.min(maxLines > 0 ? maxLines : 200, 1000));
        if (!ensure()) {
            synchronized (FALLBACK) {
                int skip = Math.max(0, FALLBACK.size() - limit);
                StringBuilder sb = new StringBuilder();
                int i = 0;
                for (String s : FALLBACK) {
                    if (i++ < skip) continue;
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(s);
                }
                return sb.toString();
            }
        }
        try {
            String raw = nativeQuery("", "", "", limit, 1);
            if (raw == null || raw.isEmpty()) return "";
            JSONObject page = new JSONObject(raw);
            JSONArray items = page.optJSONArray("items");
            if (items == null || items.length() == 0) return "";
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
        } catch (Throwable t) {
            return "";
        }
    }

    public static String statsJson() {
        if (!ensure()) return "{}";
        try {
            String s = nativeStats();
            return s == null ? "{}" : s;
        } catch (Throwable t) {
            return "{}";
        }
    }

    public static String exportDefault() {
        if (!ensure()) return "";
        try {
            String p = nativeExportDefault();
            return p == null ? "" : p;
        } catch (Throwable t) {
            return "";
        }
    }

    public static long clear() {
        synchronized (FALLBACK) { FALLBACK.clear(); }
        if (!ensure()) return 0;
        try {
            return nativeClear();
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String formatRecord(JSONObject r) {
        String ts = r.optString("ts", "");
        String t = ts;
        if (ts.length() >= 19 && ts.charAt(10) == 'T') {
            t = ts.substring(5, 10) + " " + ts.substring(11, 19);
        }
        String action = r.optString("action", "app");
        String phase = r.optString("phase", "");
        String level = r.optString("level", "info");
        String message = r.optString("message", "");
        String prefix = "";
        if ("fail".equalsIgnoreCase(phase) || "error".equalsIgnoreCase(level) || "fatal".equalsIgnoreCase(level)) {
            prefix = "[" + level.toUpperCase(Locale.ROOT) + "] ";
        } else if ("warn".equalsIgnoreCase(level)) {
            prefix = "[WARN] ";
        }
        return t + " [" + action + "] " + prefix + message;
    }

    private static boolean ensure() {
        if (!sLoaded) return false;
        if (sInitOk) return true;
        if (sInited) return false;
        // 没有 Context 时无法初始化：尝试从 ActivityThread 拿 Application
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getDeclaredMethod("currentApplication").invoke(null);
            if (app instanceof Context) return init((Context) app);
        } catch (Throwable ignored) {
        }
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
    private static native int nativeEvent(String action, String phase, String message, String fields);
    private static native int nativeDiag(int level, String target, String message, String fields);
    private static native String nativeQuery(String kind, String keyword, String cursor, int limit, int newest);
    private static native String nativeStats();
    private static native String nativeExportDefault();
    private static native long nativeClear();
}
