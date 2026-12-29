package com.elegantgeek.mihomemcp.core.mcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import com.elegantgeek.egm.EgmNetworks;
import com.elegantgeek.egm.EgmToken;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * MCP HTTP 服务配置（模块私有 prefs）。
 *
 * <p>EGM 0.7.0 唯一网络模型：绑定具体 IPv4 地址列表（{@code bind_addresses}），
 * 默认 {@code ["127.0.0.1"]}；不再有网络模式 / {@code 0.0.0.0} 通配。旧版
 * {@code network_mode} / {@code selected_ips} / {@code bind_all} 只读迁移。</p>
 */
public final class McpServerConfig {

    public static final String PREFS = "mcp_server";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_PORT = "port";
    public static final String KEY_BIND_ADDRESSES = "bind_addresses";
    public static final String KEY_TOKEN = "token";

    /** 旧版配置键：仅用于从 v1.6.x 迁移读取，新写入不再使用。 */
    public static final String KEY_BIND_ALL = "bind_all";
    public static final String KEY_NETWORK_MODE = "network_mode";
    public static final String KEY_SELECTED_IPS = "selected_ips";

    /** 新默认端口：8766 在 EGM 端口档案中已被 MiHomeBridge（真机运行）占用，改用 18988。 */
    public static final int DEFAULT_PORT = 18988;
    /** 历史默认端口（与 MiHomeBridge 冲突）：仅用于旧配置迁移。 */
    public static final int LEGACY_DEFAULT_PORT = 8766;
    public static final String PORT_CONFLICT_ERROR =
            "端口 8766 与 EGM 端口档案中的 MiHomeBridge 冲突，请改用其他端口（默认 18988）";

    /** 默认绑定地址（普通选项，不自动叠加回环）。 */
    public static final String DEFAULT_BIND_ADDRESS = "127.0.0.1";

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

    /** 端口 8766 已被端口档案中其它项目占用，不允许配置。 */
    public static boolean isConflictPort(int port) {
        return port == LEGACY_DEFAULT_PORT;
    }

    /** 读取端口；历史默认 8766 自动迁移到新默认 18988，越界回退默认。 */
    public static int port(Context ctx) {
        int p = prefs(ctx).getInt(KEY_PORT, DEFAULT_PORT);
        if (p == LEGACY_DEFAULT_PORT || p < 1024 || p > 65535) p = DEFAULT_PORT;
        return p;
    }

    public static void setPort(Context ctx, int port) {
        int p = Math.max(1024, Math.min(65535, port));
        prefs(ctx).edit().putInt(KEY_PORT, p).commit();
    }

    /**
     * 读取已保存的绑定地址列表；旧配置迁移规则：
     * loopback / all / bind_all → 默认 ["127.0.0.1"]（0.6.0 起不再允许 0.0.0.0，all 无等价配置）；
     * selected → 沿用旧 selected_ips（为空回退 127.0.0.1）；缺省 → ["127.0.0.1"]。
     */
    public static List<String> bindAddresses(Context ctx) {
        SharedPreferences sp = prefs(ctx);
        List<String> ips = new ArrayList<>();
        if (sp.contains(KEY_BIND_ADDRESSES)) {
            ips.addAll(parseIps(sp.getString(KEY_BIND_ADDRESSES, "")));
            if (ips.isEmpty()) ips.add(DEFAULT_BIND_ADDRESS);
        } else {
            ips.addAll(migrateLegacyAddresses(
                    sp.getString(KEY_NETWORK_MODE, ""),
                    parseIps(sp.getString(KEY_SELECTED_IPS, "")),
                    sp.getBoolean(KEY_BIND_ALL, false)));
        }
        return ips;
    }

    /**
     * 旧配置迁移（0.6.0 起）：loopback / all / bind_all → 默认 ["127.0.0.1"]
     * （0.6.0 已移除 0.0.0.0 通配）；selected → 沿用旧 selected_ips（为空回退 127.0.0.1）；
     * 缺省 → 沿用旧 selected_ips 或默认 127.0.0.1。
     */
    static List<String> migrateLegacyAddresses(String rawMode, List<String> legacySelectedIps, boolean legacyBindAll) {
        List<String> ips = new ArrayList<>();
        String mode = rawMode == null ? "" : rawMode.trim().toLowerCase(Locale.ROOT);
        if ("loopback".equals(mode) || "all".equals(mode)) {
            // fall through to default 127.0.0.1
        } else if ("selected".equals(mode)) {
            if (legacySelectedIps != null) ips.addAll(legacySelectedIps);
        } else if (mode.isEmpty() && legacyBindAll) {
            // historical 0.0.0.0 → default 127.0.0.1
        } else if (legacySelectedIps != null) {
            ips.addAll(legacySelectedIps);
        }
        if (ips.isEmpty()) ips.add(DEFAULT_BIND_ADDRESS);
        return ips;
    }

    public static void setBindAddresses(Context ctx, List<String> ips) {
        prefs(ctx).edit()
                .putString(KEY_BIND_ADDRESSES, toJsonIps(ips))
                .remove(KEY_NETWORK_MODE)
                .remove(KEY_SELECTED_IPS)
                .remove(KEY_BIND_ALL)
                .commit();
    }

    /**
     * 严格校验并规范化绑定地址：逐项经 EGM {@code EgmNetworks.validateIpLiteral()}，
     * 拒绝 IPv6 / 方括号 / 主机名 / 0.0.0.0 / 链路本地 / 组播 / 广播；非法值抛 {@link IllegalArgumentException}。
     * 返回去重保序列表，可能为空（空列表由调用方按 SDK 规则阻止/报错）。
     */
    public static List<String> validateBindAddresses(List<String> raw) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (raw != null) {
            for (String s : raw) {
                if (s == null || s.trim().isEmpty()) continue;
                out.add(EgmNetworks.INSTANCE.validateIpLiteral(s));
            }
        }
        return new ArrayList<>(out);
    }

    /** 读取已保存的绑定地址并过滤掉非法值（旧配置 / 网卡变化兜底，不抛异常）；为空回退默认 127.0.0.1。 */
    public static List<String> validBindAddresses(Context ctx) {
        List<String> out = new ArrayList<>();
        for (String raw : bindAddresses(ctx)) {
            try {
                String ip = EgmNetworks.INSTANCE.validateIpLiteral(raw);
                if (!out.contains(ip)) out.add(ip);
            } catch (Throwable ignored) {
            }
        }
        if (out.isEmpty()) out.add(DEFAULT_BIND_ADDRESS);
        return out;
    }

    /**
     * 解析 EGM 0.7.0 唯一网络配置 JSON：{@code {"addresses":["127.0.0.1",...]}}。
     * 拒绝旧口径（{@code network.mode=all} / {@code selectedIps} / {@code bind.address=0.0.0.0}），
     * 要求至少一个具体 IPv4 地址并由调用方继续做 {@link #validateBindAddresses(List)} 校验。
     *
     * @return 地址列表；空字符串返回 null
     */
    public static List<String> parseNetworkAddressesJson(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        JSONObject root;
        try {
            root = new JSONObject(json.trim());
        } catch (Throwable t) {
            throw new IllegalArgumentException("network 配置不是合法 JSON: " + t.getMessage());
        }
        if (root.has("mode")) {
            throw new IllegalArgumentException(
                    "EGM 0.6.0 起已移除 network.mode，请只使用 network.addresses 列出具体 IPv4 地址（如 127.0.0.1）");
        }
        if (root.has("selectedIps") || root.has("selected_ips")) {
            throw new IllegalArgumentException(
                    "EGM 0.6.0 起已移除 network.selectedIps，请改用 network.addresses 列出具体 IPv4 地址");
        }
        JSONObject bind = root.optJSONObject("bind");
        if (bind != null && bind.has("address")) {
            String addr = bind.optString("address", "").trim();
            if (!addr.isEmpty()) {
                throw new IllegalArgumentException(
                        "EGM 0.6.0 起已移除 bind.address，请改用 network.addresses 列出具体 IPv4 地址（如 127.0.0.1）");
            }
        }
        if (root.has("bind_addresses")) {
            return parseAddressArray(root.optJSONArray("bind_addresses"), "bind_addresses");
        }
        return parseAddressArray(root.optJSONArray("addresses"), "network.addresses");
    }

    private static List<String> parseAddressArray(JSONArray arr, String field) {
        if (arr == null) {
            throw new IllegalArgumentException(field + " 必须是 IPv4 地址数组");
        }
        List<String> raw = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "").trim();
            if (!s.isEmpty()) raw.add(s);
        }
        if (raw.isEmpty()) {
            throw new IllegalArgumentException(field + " 不能为空：至少需要一个具体 IPv4 地址（如 127.0.0.1）");
        }
        return raw;
    }

    /**
     * 从面板 / Provider extras 解析绑定地址（返回 null 表示未提供）：
     * 新键 {@code bind_addresses} 或 EGM JSON 键 {@code network}（network.addresses）优先；
     * 旧键 {@code selected_ips} 仅作 selected 迁移兼容；出现旧
     * {@code network_mode=all} / {@code bind_all=true} / {@code network.mode=all} /
     * {@code bind.address=0.0.0.0} 报 0.6.0 迁移错误。
     */
    public static List<String> parseBindAddressesExtra(Bundle extras) {
        if (extras == null) return null;
        if (extras.containsKey("network_mode")) {
            String rawMode = extras.getString("network_mode");
            if (rawMode != null && "all".equals(rawMode.trim().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                        "EGM 0.6.0 起已移除 All / 0.0.0.0 网络模式，请改用 network.addresses / bind_addresses 列出具体 IPv4 地址（如 127.0.0.1）");
            }
        }
        if (extras.containsKey("bind_all") && extras.getBoolean("bind_all", false)) {
            throw new IllegalArgumentException(
                    "EGM 0.6.0 起已移除 All / 0.0.0.0 网络模式，请改用 network.addresses / bind_addresses 列出具体 IPv4 地址（如 127.0.0.1）");
        }
        for (String key : new String[]{"network", "network_json", "network_addresses"}) {
            if (!extras.containsKey(key)) continue;
            Object value = extras.get(key);
            if (value instanceof Bundle) {
                // 兼容嵌套 Bundle 形态（少见）；按地址数组解析。
                Bundle nb = (Bundle) value;
                ArrayList<String> arr = nb.getStringArrayList("addresses");
                if (arr != null) return new ArrayList<>(arr);
            } else if (value != null) {
                String text = String.valueOf(value).trim();
                if (!text.isEmpty()) {
                    if (text.startsWith("[")) {
                        try {
                            return parseAddressArray(new JSONArray(text), key);
                        } catch (Throwable t) {
                            throw new IllegalArgumentException(key + " 不是合法地址数组: " + t.getMessage());
                        }
                    }
                    return parseNetworkAddressesJson(text);
                }
            }
        }
        if (extras.containsKey("network.addresses")) {
            ArrayList<String> arr = extras.getStringArrayList("network.addresses");
            if (arr != null) {
                List<String> raw = new ArrayList<>();
                for (String s : arr) if (s != null && !s.trim().isEmpty()) raw.add(s.trim());
                if (!raw.isEmpty()) return raw;
            }
        }
        boolean hasNew = extras.containsKey("bind_addresses");
        boolean hasOld = extras.containsKey("selected_ips");
        if (!hasNew && !hasOld) return null;
        String key = hasNew ? "bind_addresses" : "selected_ips";
        List<String> raw = new ArrayList<>();
        try {
            ArrayList<String> arr = extras.getStringArrayList(key);
            if (arr != null) {
                for (String s : arr) if (s != null && !s.trim().isEmpty()) raw.add(s.trim());
            } else {
                String text = extras.getString(key, "");
                if (text != null && text.trim().startsWith("{")) {
                    raw.addAll(parseNetworkAddressesJson(text));
                } else {
                    raw.addAll(parseIps(text));
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Throwable ignored) {
        }
        return raw;
    }

    /** 生成 EGM 0.6.0 规范网络配置对象：{@code {"addresses":[...]}}。 */
    public static JSONObject networkJson(List<String> addresses) {
        JSONObject network = new JSONObject();
        try {
            network.put("addresses", new JSONArray(toJsonIps(addresses)));
        } catch (Throwable ignored) {
        }
        return network;
    }

    /** 读取或生成 API token（egm_+base64url(32B)；历史 16 位十六进制 token 仍兼容读取）。 */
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