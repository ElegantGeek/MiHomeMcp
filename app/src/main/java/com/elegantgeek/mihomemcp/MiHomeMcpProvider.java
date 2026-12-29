package com.elegantgeek.mihomemcp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

import com.elegantgeek.mihomemcp.core.HostApi;
import com.elegantgeek.mihomemcp.core.MiHomeRelay;
import com.elegantgeek.mihomemcp.core.log.EgLc;
import com.elegantgeek.mihomemcp.core.mcp.McpBackend;
import com.elegantgeek.mihomemcp.core.mcp.McpControlResult;
import com.elegantgeek.mihomemcp.core.mcp.McpDeviceView;
import com.elegantgeek.mihomemcp.core.mcp.McpJsonRpc;
import com.elegantgeek.mihomemcp.core.mcp.McpProviderBackend;
import com.elegantgeek.mihomemcp.core.mcp.McpRegistry;
import com.elegantgeek.mihomemcp.core.mcp.McpStateView;
import com.elegantgeek.mihomemcp.core.mcp.MiniJson;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.List;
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

            if ("ping".equals(m) || "status".equals(m) || "config_get".equals(m)
                    || "config_apply".equals(m) || "token_reset".equals(m)
                    || "logs_query".equals(m) || "logs_stats".equals(m)
                    || "logs_export".equals(m) || "logs_clear".equals(m)) {
                // 与米家进程内设置面板共用同一套 HostApi 逻辑（EGM 0.7.0 配置/状态 + EGLC 日志能力），避免双口径。
                return okJson(HostApi.call(c, m, extras));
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