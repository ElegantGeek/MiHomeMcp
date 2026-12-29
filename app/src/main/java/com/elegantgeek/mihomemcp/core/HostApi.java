package com.elegantgeek.mihomemcp.core;

import android.content.Context;
import android.os.Bundle;

import com.elegantgeek.egm.EgmToken;
import com.elegantgeek.mihomemcp.core.log.EgLc;
import com.elegantgeek.mihomemcp.core.mcp.EgmHost;
import com.elegantgeek.mihomemcp.core.mcp.McpDeviceView;
import com.elegantgeek.mihomemcp.core.mcp.McpJsonRpc;
import com.elegantgeek.mihomemcp.core.mcp.McpProviderBackend;
import com.elegantgeek.mihomemcp.core.mcp.McpServerConfig;
import com.elegantgeek.mihomemcp.core.mcp.McpServerManager;
import com.elegantgeek.mihomemcp.core.mcp.MiniJson;


import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/** 米家宿主进程内本地面板 API（不经过模块 App ContentProvider，避免更新后 Unknown authority）。 */
public final class HostApi {
    private HostApi() {}

    public static JSONObject call(Context ctx, String method, Bundle extras) {
        String m = method == null ? "" : method;
        Context app = ctx.getApplicationContext();
        NativeLib.setContext(app);
        try {
            EgLc.init(app);
            if ("ping".equals(m)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("name", McpJsonRpc.SERVER_NAME);
                o.put("version", McpJsonRpc.SERVER_VERSION);
                o.put("ts", System.currentTimeMillis());
                return o;
            }
            if ("status".equals(m)) return McpServerManager.status(app);
            if ("config_get".equals(m)) return buildConfig(app);
            if ("config_apply".equals(m)) {
                boolean enabled = extras != null && extras.containsKey("enabled")
                        ? extras.getBoolean("enabled", McpServerConfig.isEnabled(app)) : McpServerConfig.isEnabled(app);
                int port = extras != null && extras.containsKey("port")
                        ? extras.getInt("port", McpServerConfig.port(app)) : McpServerConfig.port(app);
                List<String> ips;
                try {
                    if (McpServerConfig.isConflictPort(port)) {
                        throw new IllegalArgumentException(McpServerConfig.PORT_CONFLICT_ERROR);
                    }
                    List<String> rawIps = McpServerConfig.parseBindAddressesExtra(extras);
                    if (rawIps != null) {
                        ips = McpServerConfig.validateBindAddresses(rawIps);
                        if (ips.isEmpty()) {
                            throw new IllegalArgumentException("至少需要勾选一个具体 IPv4 地址（如 127.0.0.1）");
                        }
                    } else {
                        ips = null;
                    }
                } catch (Throwable t) {
                    JSONObject err = new JSONObject();
                    err.put("ok", false);
                    err.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
                    return err;
                }
                port = Math.max(1024, Math.min(65535, port));
                McpServerConfig.setPort(app, port);
                if (ips != null) McpServerConfig.setBindAddresses(app, ips);
                McpServerConfig.setEnabled(app, enabled);
                if (enabled) {
                    boolean was = McpServerManager.isRunning();
                    if (was) {
                        McpServerManager.updateConfigAndRestart(app, port);
                    } else if (!McpServerManager.start(app)) {
                        McpServerManager.updateConfigAndRestart(app, port);
                    }
                } else {
                    McpServerManager.stop(app);
                }
                return buildConfig(app);
            }
            if ("token_reset".equals(m)) {
                McpServerConfig.regenerateToken(app);
                if (McpServerManager.isRunning() || McpServerConfig.isEnabled(app)) {
                    McpServerManager.updateConfigAndRestart(app, McpServerConfig.port(app));
                }
                return buildConfig(app);
            }
            if ("logs_query".equals(m)) {
                JSONObject filters = buildLogFilters(extras);
                JSONObject page = EgLc.query(filters);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("page", page);
                o.put("stats", EgLc.stats());
                return o;
            }
            if ("logs_stats".equals(m)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("stats", EgLc.stats());
                return o;
            }
            if ("logs_export".equals(m)) {
                JSONObject filters = buildLogFilters(extras);
                String path = EgLc.exportDefault(filters);
                JSONObject o = new JSONObject();
                o.put("ok", path != null && !path.isEmpty());
                o.put("path", path == null ? "" : path);
                if (path == null || path.isEmpty()) {
                    o.put("error", "日志导出失败或 EGLC 不可用：" + EgLc.loadError());
                }
                return o;
            }
            if ("logs_clear".equals(m)) {
                long beforeNs = extras == null ? 0L : extras.getLong("before_ns", 0L);
                long removed = EgLc.clearBefore(beforeNs);
                JSONObject o = new JSONObject();
                o.put("ok", removed >= 0);
                o.put("removed_segments", removed);
                if (removed < 0) {
                    o.put("error", "日志清理失败或 EGLC 不可用：" + EgLc.loadError());
                }
                return o;
            }
            if ("list".equals(m)) {
                McpProviderBackend backend = new McpProviderBackend(app);
                List<McpDeviceView> devices = backend.listDevices("all", "");
                JSONArray arr = new JSONArray();
                for (McpDeviceView d : devices) arr.put(new JSONObject(MiniJson.write(d.toMap())));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("devices", arr);
                o.put("count", arr.length());
                return o;
            }
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", "unknown method: " + m);
            return o;
        } catch (Throwable t) {
            try {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
                return o;
            } catch (Throwable ignored) { return new JSONObject(); }
        }
    }

    /** 从 Provider / 面板 extras 构造 EGLC 查询过滤条件。 */
    private static JSONObject buildLogFilters(Bundle extras) {
        JSONObject f = new JSONObject();
        if (extras == null) return f;
        try {
            String queryJson = extras.getString("query_json", "");
            if (queryJson != null && !queryJson.trim().isEmpty()) {
                JSONObject parsed = new JSONObject(queryJson);
                java.util.Iterator<String> it = parsed.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    f.put(k, parsed.opt(k));
                }
            }
            if (extras.containsKey("min_level")) f.put("min_level", extras.getInt("min_level", -1));
            if (extras.containsKey("max_level")) f.put("max_level", extras.getInt("max_level", -1));
            if (extras.containsKey("from_ns")) f.put("from_ns", extras.getLong("from_ns", 0L));
            if (extras.containsKey("to_ns")) f.put("to_ns", extras.getLong("to_ns", 0L));
            if (extras.containsKey("target_prefix")) f.put("target_prefix", extras.getString("target_prefix", ""));
            if (extras.containsKey("keyword")) f.put("keyword", extras.getString("keyword", ""));
            if (extras.containsKey("cursor")) f.put("cursor", extras.getString("cursor", ""));
            if (extras.containsKey("limit")) f.put("limit", extras.getInt("limit", 200));
            if (extras.containsKey("order")) f.put("order", extras.getString("order", "newest"));
        } catch (Throwable ignored) {}
        return f;
    }

    public static JSONObject buildConfig(Context c) {
        JSONObject o = McpServerManager.status(c);
        try {
            Context app = c.getApplicationContext();
            o.put("ok", true);
            o.put("enabled", McpServerConfig.isEnabled(app));
            o.put("port", McpServerManager.isRunning() ? McpServerManager.runningPort() : McpServerConfig.port(app));
            JSONArray bind = new JSONArray();
            List<String> activeAddrs = McpServerManager.isRunning()
                    ? EgmHost.bindAddresses() : McpServerConfig.validBindAddresses(app);
            for (String ip : activeAddrs) bind.put(ip);
            o.put("bind_addresses", bind);
            o.put("network", McpServerConfig.networkJson(activeAddrs));
            o.put("network_interfaces", McpServerManager.networkInterfaces());
            String token = McpServerConfig.token(app);
            o.put("token", token);
            o.put("token_masked", EgmToken.mask(token));
            o.put("egm_version", EgmHost.version());
            o.put("server_version", McpJsonRpc.SERVER_VERSION);
            o.put("log_backend", "eglc");
            JSONArray ips = new JSONArray();
            for (String ip : McpServerManager.localIpv4()) ips.put(ip);
            o.put("ips", ips);
            JSONArray allUrls = new JSONArray();
            for (String u : McpServerManager.serverUrls(app)) allUrls.put(u);
            o.put("all_urls", allUrls);
            o.put("ai_config", McpServerManager.buildAiConfig(app));
            // 面板“最近日志”直接来自 EGLC 查询，不再读取旧版内存日志文件。
            try { EgLc.init(app); } catch (Throwable ignored) {}
            String logs = EgLc.recentText(200);
            if (logs != null && logs.length() > 1600) logs = logs.substring(logs.length() - 1600);
            o.put("log_tail", logs == null ? "" : logs);
        } catch (Throwable ignored) {}
        return o;
    }
}
