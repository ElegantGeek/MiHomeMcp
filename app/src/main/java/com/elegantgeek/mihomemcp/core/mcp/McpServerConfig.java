package com.elegantgeek.mihomemcp.core.mcp;

import android.content.Context;
import android.content.SharedPreferences;

import com.elegantgeek.egm.EgmNetworks;
import com.elegantgeek.egm.EgmToken;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/** MCP HTTP 服务配置（模块私有 prefs）。 */
public final class McpServerConfig {

    public static final String PREFS = "mcp_server";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_PORT = "port";
    /** 旧版布尔开关：仅用于旧配置迁移兼容，新逻辑以 KEY_NETWORK_MODE + KEY_SELECTED_IPS 为准。 */
    public static final String KEY_BIND_ALL = "bind_all";
    public static final String KEY_TOKEN = "token";
    public static final String KEY_NETWORK_MODE = "network_mode";
    public static final String KEY_SELECTED_IPS = "selected_ips";
    public static final int DEFAULT_PORT = 8766;

    /** EGM 0.4.0 网络三模式 wire 名称：仅回环 / 所选地址（叠加回环） / 全部网卡。 */
    public static final String MODE_LOOPBACK = "loopback";
    public static final String MODE_SELECTED = "selected";
    public static final String MODE_ALL = "all";

    private McpServerConfig() {}

    public static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, enabled).commit();
    }

    public static int port(Context ctx) {
        int p = prefs(ctx).getInt(KEY_PORT, DEFAULT_PORT);
        if (p < 1024 || p > 65535) p = DEFAULT_PORT;
        return p;
    }

    public static void setPort(Context ctx, int port) {
        int p = Math.max(1024, Math.min(65535, port));
        prefs(ctx).edit().putInt(KEY_PORT, p).commit();
    }

    /** 规范化模式名（小写）；非法/未知返回 null。 */
    public static String normalizeMode(String raw) {
        if (raw == null) return null;
        String m = raw.trim().toLowerCase(Locale.ROOT);
        if (MODE_LOOPBACK.equals(m) || MODE_SELECTED.equals(m) || MODE_ALL.equals(m)) return m;
        return null;
    }

    /** 读取配置的网络模式；旧版只有 bind_all 时自动迁移为 all / loopback。 */
    public static String networkMode(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        String mode = normalizeMode(sp.getString(KEY_NETWORK_MODE, ""));
        if (mode != null) return mode;
        return sp.getBoolean(KEY_BIND_ALL, false) ? MODE_ALL : MODE_LOOPBACK;
    }

    public static void setNetworkMode(Context ctx, String mode) {
        String m = normalizeMode(mode);
        if (m == null) m = MODE_LOOPBACK;
        prefs(ctx).edit()
                .putString(KEY_NETWORK_MODE, m)
                .putBoolean(KEY_BIND_ALL, MODE_ALL.equals(m))
                .commit();
    }

    /** 读取已保存的 selected 地址（原样，不校验；启动/展示用 {@link #validSelectedIps}）。 */
    public static List<String> selectedIps(Context ctx) {
        return parseIps(prefs(ctx).getString(KEY_SELECTED_IPS, "[]"));
    }

    public static void setSelectedIps(Context ctx, List<String> ips) {
        List<String> clean = new ArrayList<>();
        if (ips != null) {
            for (String s : ips) {
                if (s != null && !s.trim().isEmpty()) clean.add(s.trim());
            }
        }
        prefs(ctx).edit().putString(KEY_SELECTED_IPS, toJsonIps(clean)).commit();
    }

    /** 同时保存网络模式与勾选地址（ips 传 null 时保留原勾选地址）。 */
    public static void setNetwork(Context ctx, String mode, List<String> ips) {
        String m = normalizeMode(mode);
        if (m == null) m = MODE_LOOPBACK;
        SharedPreferences.Editor e = prefs(ctx).edit();
        e.putString(KEY_NETWORK_MODE, m);
        e.putBoolean(KEY_BIND_ALL, MODE_ALL.equals(m));
        if (ips != null) e.putString(KEY_SELECTED_IPS, toJsonIps(ips));
        e.commit();
    }

    /**
     * 严格校验并规范化 selected 地址列表：逐项经 EGM {@code EgmNetworks.validateIpLiteral()}，
     * 拒绝 IPv6 / 方括号 / 主机名 / 0.0.0.0 / 链路本地 / 组播 / 广播；非法值抛 {@link IllegalArgumentException}。
     */
    public static List<String> validateSelectedIps(List<String> raw) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (raw != null) {
            for (String s : raw) {
                if (s == null || s.trim().isEmpty()) continue;
                out.add(EgmNetworks.INSTANCE.validateIpLiteral(s));
            }
        }
        return new ArrayList<>(out);
    }

    /** 读取已保存的 selected 地址并过滤掉非法值（旧配置 / 网卡变化兜底，不抛异常）。 */
    public static List<String> validSelectedIps(Context ctx) {
        List<String> out = new ArrayList<>();
        for (String raw : selectedIps(ctx)) {
            try {
                out.add(EgmNetworks.INSTANCE.validateIpLiteral(raw));
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 从面板 extras 解析网络模式（network_mode 优先；其次旧 bind_all；都没有则保持 current）。 */
    public static String parseModeExtra(android.os.Bundle extras, String current) {
        if (extras == null) return current;
        if (extras.containsKey("network_mode")) {
            String m = normalizeMode(extras.getString("network_mode"));
            if (m != null) return m;
        }
        if (extras.containsKey("bind_all")) {
            return extras.getBoolean("bind_all", false) ? MODE_ALL : MODE_LOOPBACK;
        }
        return current;
    }

    /** 从面板 extras 解析勾选地址（selected_ips：ArrayList&lt;String&gt; 或 JSON 数组字符串）；未提供返回 null。 */
    public static List<String> parseIpsExtra(android.os.Bundle extras) {
        if (extras == null || !extras.containsKey("selected_ips")) return null;
        List<String> raw = new ArrayList<>();
        try {
            ArrayList<String> arr = extras.getStringArrayList("selected_ips");
            if (arr != null) {
                for (String s : arr) if (s != null && !s.trim().isEmpty()) raw.add(s.trim());
            } else {
                raw.addAll(parseIps(extras.getString("selected_ips", "")));
            }
        } catch (Throwable ignored) {
        }
        return raw;
    }

    /** 兼容旧调用：当前模式是否为 all。 */
    public static boolean bindAll(Context ctx) {
        return MODE_ALL.equals(networkMode(ctx));
    }

    /** 兼容旧调用：true → all，false → loopback。 */
    public static void setBindAll(Context ctx, boolean bindAll) {
        setNetworkMode(ctx, bindAll ? MODE_ALL : MODE_LOOPBACK);
    }

    /** 读取或生成 API token（0.4.0：egm_+base64url(32B)；历史 16 位十六进制 token 仍兼容读取）。 */
    public static synchronized String token(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        String t = sp.getString(KEY_TOKEN, "");
        if (t == null || t.length() < 16) {
            t = newToken();
            sp.edit().putString(KEY_TOKEN, t).commit();
        }
        return t;
    }

    public static synchronized void setToken(Context ctx, String token) {
        prefs(ctx).edit().putString(KEY_TOKEN, token == null ? "" : token).commit();
    }

    public static synchronized String regenerateToken(Context ctx) {
        String t = newToken();
        prefs(ctx).edit().putString(KEY_TOKEN, t).commit();
        return t;
    }

    private static String newToken() {
        return EgmToken.generate();
    }

    private static List<String> parseIps(String json) {
        List<String> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String toJsonIps(List<String> ips) {
        JSONArray arr = new JSONArray();
        if (ips != null) {
            LinkedHashSet<String> set = new LinkedHashSet<>();
            for (String s : ips) {
                if (s != null && !s.trim().isEmpty()) set.add(s.trim());
            }
            for (String s : set) arr.put(s);
        }
        return arr.toString();
    }
}