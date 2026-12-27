package com.elegantgeek.mihomemcp.core.mcp;

import android.content.Context;
import android.content.SharedPreferences;

import com.elegantgeek.egm.EgmToken;

/** MCP HTTP 服务配置（模块私有 prefs）。 */
public final class McpServerConfig {

    public static final String PREFS = "mcp_server";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_PORT = "port";
    public static final String KEY_BIND_ALL = "bind_all";
    public static final String KEY_TOKEN = "token";
    public static final int DEFAULT_PORT = 8766;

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

    public static boolean bindAll(Context ctx) {
        return prefs(ctx).getBoolean(KEY_BIND_ALL, false);
    }

    public static void setBindAll(Context ctx, boolean bindAll) {
        prefs(ctx).edit().putBoolean(KEY_BIND_ALL, bindAll).commit();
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
}
