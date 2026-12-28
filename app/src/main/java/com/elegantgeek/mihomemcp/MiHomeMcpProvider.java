package com.elegantgeek.mihomemcp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

import com.elegantgeek.egm.EgmToken;
import com.elegantgeek.mihomemcp.core.DeviceStore;
import com.elegantgeek.mihomemcp.core.KeepAliveSync;
import com.elegantgeek.mihomemcp.core.MiHomeRelay;
import com.elegantgeek.mihomemcp.core.log.EgLc;
import com.elegantgeek.mihomemcp.core.mcp.McpBackend;
import com.elegantgeek.mihomemcp.core.mcp.McpControlResult;
import com.elegantgeek.mihomemcp.core.mcp.McpDeviceView;
import com.elegantgeek.mihomemcp.core.mcp.McpJsonRpc;
import com.elegantgeek.mihomemcp.core.mcp.McpProviderBackend;
import com.elegantgeek.mihomemcp.core.mcp.McpRegistry;
import com.elegantgeek.mihomemcp.core.mcp.McpServerConfig;
import com.elegantgeek.mihomemcp.core.mcp.McpServerManager;
import com.elegantgeek.mihomemcp.core.mcp.McpStateView;
import com.elegantgeek.mihomemcp.core.mcp.MiniJson;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 本机 ContentProvider（导出 + uid 白名单）：
 *  - 供米家进程内的 Hook 取中继 token / 上报日志（仅米家 uid 与本模块 uid）
 *  - 供本机其它模块（如设备空间轨）或调试工具做本地调用：ping/list/state/control/mcp/status
 *  - 外部 AI 客户端请走 HTTP MCP 端点（McpServerManager），不依赖本 Provider
 */
public class MiHomeMcpProvider extends ContentProvider {

    public static final String AUTHORITY = "com.elegantgeek.mihomemcp.provider";
    private static final String PKG_MIHOME = "com.xiaomi.smarthome";

    @Override
    public boolean onCreate() {
        return true;
    }

    private Context ctx() {
        return getContext() == null ? null : getContext().getApplicationContext();
    }

    private int mihomeUid() {
        try {
            Context c = ctx();
            if (c == null) return -1;
            return c.getPackageManager().getPackageUid(PKG_MIHOME, 0);
        } catch (Throwable t) {
            return -1;
        }
    }

    private boolean isSelfOrMihome(int uid) {
        return uid == Process.myUid() || uid == mihomeUid();
    }

    private boolean callerAllowed() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid() || uid == 0 || uid == 1000) return true;
        int mh = mihomeUid();
        return mh > 0 && uid == mh;
    }

    private static Bundle okJson(JSONObject o) {
        Bundle b = new Bundle();
        b.putString("json", o == null ? "{}" : o.toString());
        return b;
    }

    private static JSONObject err(String msg) {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            o.put("error", msg == null ? "error" : msg);
            return o;
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        String m = method == null ? "" : method;
        Context c = ctx();
        try {
            if ("relay_token".equals(m)) {
                int uid = Binder.getCallingUid();
                if (!isSelfOrMihome(uid)) return okJson(err("caller not allowed"));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("token", MiHomeRelay.token(c));
                return okJson(o);
            }
            if ("log".equals(m)) {
                int uid = Binder.getCallingUid();
                if (!isSelfOrMihome(uid)) return okJson(err("caller not allowed"));
                String tag = extras == null ? "hook" : extras.getString("tag", "hook");
                String msg = extras == null ? "" : extras.getString("msg", "");
                EgLc.init(c);
                EgLc.diag(EgLc.INFO, tag == null ? "hook" : tag, msg == null ? "" : msg, "{\"source\":\"mihome\"}");
                Bundle b = new Bundle();
                b.putBoolean("ok", true);
                return b;
            }
            if (!callerAllowed()) return okJson(err("caller not allowed"));

            if ("ping".equals(m)) {
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("name", McpJsonRpc.SERVER_NAME);
                o.put("version", McpJsonRpc.SERVER_VERSION);
                o.put("ts", System.currentTimeMillis());
                return okJson(o);
            }
            if ("status".equals(m)) {
                return okJson(McpServerManager.status(c));
            }
            if ("config_get".equals(m)) {
                return okJson(buildConfig(c));
            }
            if ("config_apply".equals(m)) {
                boolean enabled = extras != null && extras.containsKey("enabled")
                        ? extras.getBoolean("enabled", McpServerConfig.isEnabled(c)) : McpServerConfig.isEnabled(c);
                int port = extras != null && extras.containsKey("port")
                        ? extras.getInt("port", McpServerConfig.port(c)) : McpServerConfig.port(c);
                String mode = McpServerConfig.parseModeExtra(extras, McpServerConfig.networkMode(c));
                List<String> rawIps = McpServerConfig.parseIpsExtra(extras);
                List<String> ips;
                try {
                    if (McpServerConfig.MODE_SELECTED.equals(mode)) {
                        ips = rawIps != null ? McpServerConfig.validateSelectedIps(rawIps)
                                : McpServerConfig.validSelectedIps(c);
                        if (ips.isEmpty()) {
                            throw new IllegalArgumentException("仅所选地址至少需要勾选一个 IPv4 地址（如 127.0.0.1），或改用全部网卡");
                        }
                    } else if (rawIps != null) {
                        ips = McpServerConfig.validateSelectedIps(rawIps);
                    } else {
                        ips = null;
                    }
                } catch (Throwable t) {
                    return okJson(err(t.getMessage() == null ? t.toString() : t.getMessage()));
                }
                port = Math.max(1024, Math.min(65535, port));
                McpServerConfig.setPort(c, port);
                McpServerConfig.setNetwork(c, mode, ips);
                McpServerConfig.setEnabled(c, enabled);
                KeepAliveSync.send(c, enabled);
                if (enabled) {
                    boolean was = McpServerManager.isRunning();
                    if (was) {
                        McpServerManager.updateConfigAndRestart(c, port);
                    } else if (!McpServerManager.start(c)) {
                        // 失败时再试一次 updateConfigAndRestart 口径保持一致
                        McpServerManager.updateConfigAndRestart(c, port);
                    }
                } else {
                    McpServerManager.stop(c);
                }
                return okJson(buildConfig(c));
            }
            if ("token_reset".equals(m)) {
                McpServerConfig.regenerateToken(c);
                if (McpServerManager.isRunning() || McpServerConfig.isEnabled(c)) {
                    McpServerManager.updateConfigAndRestart(c, McpServerConfig.port(c));
                }
                return okJson(buildConfig(c));
            }
            if ("ensure_mihome".equals(m)) {
                JSONObject p = MiHomeRelay.ping(c);
                JSONObject o = new JSONObject();
                o.put("ok", p != null && p.optBoolean("ok", false));
                return okJson(o);
            }
            if ("relay_ready".equals(m)) {
                return okJson(MiHomeRelay.ping(c));
            }
            if ("mcp".equals(m)) {
                String resp = McpJsonRpc.dispatch(arg == null ? "" : arg,
                        McpRegistry.defaultRegistry(), new McpProviderBackend(c));
                Bundle b = new Bundle();
                b.putString("json", resp == null ? "" : resp);
                return b;
            }
            McpProviderBackend backend = new McpProviderBackend(c);
            if ("list".equals(m)) {
                List<McpDeviceView> devices = backend.listDevices("all", arg == null ? "" : arg);
                JSONArray arr = new JSONArray();
                for (McpDeviceView d : devices) arr.put(new JSONObject(MiniJson.write(d.toMap())));
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("devices", arr);
                o.put("count", arr.length());
                return okJson(o);
            }
            if ("device".equals(m) || "state".equals(m)) {
                String id = arg == null ? "" : arg;
                McpStateView st = backend.getState(id);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("state", new JSONObject(MiniJson.write(st.toMap())));
                return okJson(o);
            }
            if ("control".equals(m)) {
                String id = arg == null ? "" : arg;
                String action = extras == null ? "" : extras.getString("action", "");
                Map<String, Object> args = new LinkedHashMap<>();
                if (extras != null) {
                    if (extras.containsKey("value")) args.put("value", extras.getDouble("value"));
                    if (extras.containsKey("delta")) args.put("delta", extras.getInt("delta"));
                    if (extras.containsKey("mode")) args.put("mode", extras.getInt("mode"));
                    if (extras.containsKey("siid")) args.put("siid", extras.getInt("siid"));
                    if (extras.containsKey("piid")) args.put("piid", extras.getInt("piid"));
                    if (extras.containsKey("aiid")) args.put("aiid", extras.getInt("aiid"));
                    if (extras.containsKey("args")) args.put("args", extras.getString("args"));
                }
                McpControlResult r = backend.control(id, action, args);
                return okJson(new JSONObject(MiniJson.write(r.toMap())));
            }
            return okJson(err("unknown method: " + m));
        } catch (Throwable t) {
            return okJson(err(t.getMessage() == null ? t.toString() : t.getMessage()));
        }
    }

    private JSONObject buildConfig(Context c) {
        JSONObject o = McpServerManager.status(c);
        try {
            o.put("ok", true);
            o.put("enabled", McpServerConfig.isEnabled(c));
            o.put("port", McpServerManager.isRunning() ? McpServerManager.runningPort() : McpServerConfig.port(c));
            o.put("bind_all", McpServerConfig.bindAll(c));
            o.put("network_mode", McpServerConfig.networkMode(c));
            o.put("effective_network_mode", McpServerManager.resolveEffectiveMode(c));
            o.put("network_degraded", McpServerManager.isNetworkDegraded(c));
            JSONArray sel = new JSONArray();
            for (String ip : McpServerConfig.validSelectedIps(c)) sel.put(ip);
            o.put("selected_ips", sel);
            o.put("network_interfaces", McpServerManager.networkInterfaces());
            String token = McpServerConfig.token(c);
            o.put("token", token);
            o.put("token_masked", EgmToken.mask(token));
            o.put("rust_version", "");
            o.put("egm_version", com.elegantgeek.mihomemcp.core.mcp.EgmHost.version());
            o.put("log_backend", "eglc");
            JSONArray ips = new JSONArray();
            for (String ip : McpServerManager.localIpv4()) ips.put(ip);
            o.put("ips", ips);
            JSONArray allUrls = new JSONArray();
            for (String u : McpServerManager.serverUrls(c)) allUrls.put(u);
            o.put("all_urls", allUrls);
            o.put("ai_config", McpServerManager.buildAiConfig(c));
            String logs = new DeviceStore(c).logs();
            if (logs != null && logs.length() > 1600) logs = logs.substring(logs.length() - 1600);
            o.put("log_tail", logs == null ? "" : logs);
        } catch (Throwable ignored) {
        }
        return o;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}