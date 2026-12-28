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
import com.elegantgeek.mihomemcp.hooks.EgkBridge;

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
                String mode = McpServerConfig.parseModeExtra(extras, McpServerConfig.networkMode(app));
                List<String> rawIps = McpServerConfig.parseIpsExtra(extras);
                List<String> ips;
                try {
                    if (McpServerConfig.MODE_SELECTED.equals(mode)) {
                        ips = rawIps != null ? McpServerConfig.validateSelectedIps(rawIps)
                                : McpServerConfig.validSelectedIps(app);
                        if (ips.isEmpty()) {
                            throw new IllegalArgumentException("仅所选地址至少需要勾选一个 IPv4 地址（如 127.0.0.1），或改用全部网卡");
                        }
                    } else if (rawIps != null) {
                        ips = McpServerConfig.validateSelectedIps(rawIps);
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
                McpServerConfig.setNetwork(app, mode, ips);
                McpServerConfig.setEnabled(app, enabled);
                try { EgkBridge.setEnabled(enabled); } catch (Throwable ignored) {}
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

    public static JSONObject buildConfig(Context c) {
        JSONObject o = McpServerManager.status(c);
        try {
            Context app = c.getApplicationContext();
            o.put("ok", true);
            o.put("enabled", McpServerConfig.isEnabled(app));
            o.put("port", McpServerManager.isRunning() ? McpServerManager.runningPort() : McpServerConfig.port(app));
            o.put("bind_all", McpServerConfig.bindAll(app));
            o.put("network_mode", McpServerConfig.networkMode(app));
            o.put("effective_network_mode", McpServerManager.resolveEffectiveMode(app));
            o.put("network_degraded", McpServerManager.isNetworkDegraded(app));
            JSONArray sel = new JSONArray();
            for (String ip : McpServerConfig.validSelectedIps(app)) sel.put(ip);
            o.put("selected_ips", sel);
            o.put("network_interfaces", McpServerManager.networkInterfaces());
            String token = McpServerConfig.token(app);
            o.put("token", token);
            o.put("token_masked", EgmToken.mask(token));
            o.put("rust_version", "");
            o.put("egm_version", EgmHost.version());
            o.put("log_backend", "eglc");
            JSONArray ips = new JSONArray();
            for (String ip : McpServerManager.localIpv4()) ips.put(ip);
            o.put("ips", ips);
            JSONArray allUrls = new JSONArray();
            for (String u : McpServerManager.serverUrls(app)) allUrls.put(u);
            o.put("all_urls", allUrls);
            o.put("ai_config", McpServerManager.buildAiConfig(app));
            String logs = new DeviceStore(app).logs();
            if (logs != null && logs.length() > 1600) logs = logs.substring(logs.length() - 1600);
            o.put("log_tail", logs == null ? "" : logs);
        } catch (Throwable ignored) {}
        return o;
    }
}
