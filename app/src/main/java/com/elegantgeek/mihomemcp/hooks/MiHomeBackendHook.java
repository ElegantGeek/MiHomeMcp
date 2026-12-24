package com.elegantgeek.mihomemcp.hooks;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.ResultReceiver;
import android.util.Log;

import com.elegantgeek.mihomemcp.XposedEntry;
import com.elegantgeek.mihomemcp.core.MiHomeRelay;
import com.elegantgeek.mihomemcp.core.RelayExecLock;
import com.elegantgeek.mihomemcp.core.ControlVerdict;
import com.elegantgeek.mihomemcp.core.OnOffPolicy;
import com.elegantgeek.mihomemcp.core.PowerCapabilityResolver;
import com.elegantgeek.mihomemcp.core.ReadbackCheck;
import com.elegantgeek.mihomemcp.core.ReadbackPoller;
import com.elegantgeek.mihomemcp.core.RelayOrderGuard;
import com.elegantgeek.mihomemcp.core.DeviceSeqStore;
import com.elegantgeek.mihomemcp.core.KeepAliveSync;
import com.elegantgeek.mihomemcp.core.NativeLib;
import com.elegantgeek.mihomemcp.core.mcp.McpServerConfig;
import com.elegantgeek.mihomemcp.core.mcp.McpServerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.libxposed.api.XposedModule;

/**
 * v3.0.0 米家后端适配层。
 *
 * 运行在米家 App 进程内，只做一件事：收到模块中继广播后，调用米家公开的
 * XmPluginHostApi / DeviceController 执行设备列表读取与控制，
 * 真正的局域网/蓝牙/网关/云端链路完全由米家自己决定。
 */
public class MiHomeBackendHook {
    private static final String TAG = "EgMiBridge-Relay";
    private static volatile boolean sReceiverRegistered = false;

    private final XposedModule module;
    private final ClassLoader cl;
    private final String pkg;
    private final ApplicationInfo ai;
    private final boolean mainProc;

    public MiHomeBackendHook(XposedModule module, ClassLoader cl, String pkg, ApplicationInfo ai, boolean mainProc) {
        this.module = module;
        this.cl = cl;
        this.pkg = pkg;
        this.ai = ai;
        this.mainProc = mainProc;
    }

    public void install() {
        try {
            Method onCreate = Application.class.getDeclaredMethod("onCreate");
            module.hook(onCreate).intercept(chain -> {
                Object r = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof Application) {
                        registerRelay((Application) self);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "registerRelay: " + t);
                }
                return r;
            });
            // 兜底：部分 ROM/应用会绕过 Application.onCreate 调用顺序，attach 时也尝试注册。
            try {
                Method attach = Application.class.getDeclaredMethod("attach", Context.class);
                module.hook(attach).intercept(chain -> {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof Application) registerRelay((Application) self);
                    } catch (Throwable t) {
                        Log.w(TAG, "attach registerRelay: " + t);
                    }
                    return r;
                });
            } catch (Throwable ignored) {
            }
            try {
                new MiHomeSettingsEntry(module, cl).install();
            } catch (Throwable t) {
                Log.w(TAG, "settings entry install: " + t);
            }
            Log.i(TAG, "installed in " + pkg);
        } catch (Throwable t) {
            Log.w(TAG, "install failed: " + t);
        }
    }

    private void registerRelay(Application app) {
        NativeLib.setContext(app);
        if (sReceiverRegistered) return;
        synchronized (MiHomeBackendHook.class) {
            if (sReceiverRegistered) return;
            IntentFilter filter = new IntentFilter(MiHomeRelay.ACTION_RELAY);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    final PendingResult pending = goAsync();
                    final Context appCtx = context.getApplicationContext();
                    Thread t = new Thread(() -> {
                        JSONObject resp = null;
                        try {
                            resp = handle(appCtx, intent);
                        } catch (Throwable e) {
                            resp = new JSONObject();
                            try {
                                resp.put("ok", false);
                                resp.put("channel", "mihome");
                                resp.put("process", currentProcessName());
                                resp.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                            } catch (Throwable ignored) {
                            }
                        }
                        try {
                            // resp==null 表示当前米家子进程没有初始化 XmPluginHostApi，直接静默丢弃，
                            // 由真正持有 API 的进程回复，避免多进程广播里空壳进程抢先返回错误。
                            ResultReceiver reply = intent.getParcelableExtra("reply");
                            if (resp != null && reply != null) {
                                Bundle b = new Bundle();
                                b.putString("json", resp.toString());
                                reply.send(0, b);
                            }
                        } catch (Throwable ignored) {
                        }
                        try {
                            pending.finish();
                        } catch (Throwable ignored) {
                        }
                    }, "EgMiHomeRelay");
                    t.setDaemon(true);
                    t.start();
                }
            };
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    app.registerReceiver(receiver, filter);
                }
                sReceiverRegistered = true;
                Log.i(TAG, "relay receiver registered");
                try { Bridge.log(app, "relay", "米家后端 Hook 已注册中继接收器"); } catch (Throwable ignored) {}
                if (EgkBridge.isInstalled()) {
                    try {
                        BroadcastReceiver sync = new BroadcastReceiver() {
                            @Override
                            public void onReceive(Context c, Intent i) {
                                EgkBridge.handleSyncIntent(i);
                            }
                        };
                        IntentFilter sf = new IntentFilter(KeepAliveSync.ACTION_SYNC);
                        if (Build.VERSION.SDK_INT >= 33) {
                            app.registerReceiver(sync, sf, Context.RECEIVER_EXPORTED);
                        } else {
                            app.registerReceiver(sync, sf);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "egk sync receiver failed: " + t);
                    }
                }
                if (mainProc) {
                    Thread syncThread = new Thread(() -> EgkBridge.syncFromProvider(app), "EgkSyncInit");
                    syncThread.setDaemon(true);
                    syncThread.start();
                    Thread bootThread = new Thread(() -> {
                        try {
                            if (McpServerConfig.isEnabled(app)) McpServerManager.ensureStarted(app);
                        } catch (Throwable t) {
                            Log.w(TAG, "mcp host boot failed: " + t);
                        }
                    }, "EgMcpHostBoot");
                    bootThread.setDaemon(true);
                    bootThread.start();
                }
            } catch (Throwable t) {
                Log.w(TAG, "registerReceiver failed: " + t);
            }
        }
    }

    private static String currentProcessName() {
        try {
            byte[] b = java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("/proc/self/cmdline"));
            String s = new String(b, java.nio.charset.StandardCharsets.UTF_8);
            int z = s.indexOf('\0');
            if (z >= 0) s = s.substring(0, z);
            return s.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private JSONObject handle(Context ctx, Intent intent) throws Exception {
        JSONObject out = new JSONObject();
        String raw = intent == null ? null : intent.getStringExtra("request");
        if (raw == null) throw new Exception("missing request");
        JSONObject req = new JSONObject(raw);
        // 关键：米家每个子进程都会加载本 Hook，但大多数子进程没有初始化 XmPluginHostApi。
        // 没有 API 的进程直接静默不回复，让真正可用的进程回复。
        Object api = null;
        try {
            api = hostApi();
        } catch (Throwable ignored) {
        }
        if (api == null) {
            return null;
        }
        // 宿主进程（HTTP MCP 服务）与 Hook 共享米家 files/relay_token；外部模块 Provider 路径也兼容。
        String got = req.optString("token", "");
        if (!MiHomeRelay.isTrustedToken(ctx, got)) {
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("process", currentProcessName());
            out.put("error", "relay token 校验失败");
            try { Bridge.log(ctx, "relay", "米家后端 token 校验失败"); } catch (Throwable ignored) {}
            return out;
        }
        String method = req.optString("method", "");
        JSONObject args = req.optJSONObject("args");
        if (args == null) args = new JSONObject();

        // TTL 过期判定：广播可能排队到米家进程冷启动后才投递，收到时已超有效窗口则丢弃，
        // 不执行、不抢锁、不回成功包。抢锁前后各查一次，避免排队等锁期间过期。
        long ts = req.optLong("ts", 0);
        long ttlMs = req.optLong("ttlMs", 0);
        String action = args.optString("action", "");
        if (RelayOrderGuard.isExpired(ts, ttlMs, System.currentTimeMillis())) {
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("process", currentProcessName());
            out.put("expired", true);
            out.put("error", "relay 请求已过期");
            try {
                Bridge.log(ctx, "relay", "[relay] 丢弃过期请求 method=" + method + " action=" + action
                        + " age=" + RelayOrderGuard.ageMs(ts, System.currentTimeMillis()) + "ms ttl=" + ttlMs
                        + "ms [" + currentProcessName() + "]");
            } catch (Throwable ignored) {}
            return out;
        }

        // 跨进程单执行锁：按 requestId 抢独占锁。米家多个进程都会收到同一条广播，
        // 只有抢到锁的进程执行并回包；抢不到的进程静默返回 null，不回包、不记日志。
        // 对所有 method（control / list / state / refresh / ping）生效。
        String requestId = req.optString("requestId", "");
        RelayExecLock.Handle execLock = null;
        if (!requestId.isEmpty()) {
            File lockDir = new File(ctx.getFilesDir(), "relay_locks");
            execLock = RelayExecLock.tryAcquire(lockDir, requestId);
            if (execLock == null) {
                return null;
            }
        }
        try {
            // 抢锁后二次 TTL 检查：排队等锁期间若已过期，同样丢弃。
            if (RelayOrderGuard.isExpired(ts, ttlMs, System.currentTimeMillis())) {
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("process", currentProcessName());
                out.put("expired", true);
                out.put("error", "relay 请求已过期");
                try {
                    Bridge.log(ctx, "relay", "[relay] 丢弃过期请求 method=" + method + " action=" + action
                            + " age=" + RelayOrderGuard.ageMs(ts, System.currentTimeMillis()) + "ms ttl=" + ttlMs
                            + "ms [" + currentProcessName() + "]");
                } catch (Throwable ignored) {}
                return out;
            }
            if ("ping".equals(method)) {
                out.put("ok", true);
                out.put("channel", "mihome");
                out.put("process", currentProcessName());
                return out;
            }
            if ("list".equals(method)) {
                JSONObject r = listDevices();
                r.put("process", currentProcessName());
                try { Bridge.log(ctx, "relay", "米家后端 list -> " + r.optInt("count", -1) + " 台 [" + currentProcessName() + "]"); } catch (Throwable ignored) {}
                return r;
            }
            if ("rooms".equals(method)) {
                JSONObject r = rooms();
                r.put("process", currentProcessName());
                return r;
            }
            if ("caps".equals(method)) {
                JSONObject r = capabilities(args);
                r.put("process", currentProcessName());
                return r;
            }
            if ("props".equals(method)) {
                JSONObject r = properties(ctx, args);
                r.put("process", currentProcessName());
                return r;
            }
            if ("speaker".equals(method)) {
                JSONObject r = speaker(ctx, args);
                r.put("process", currentProcessName());
                return r;
            }
            if ("state".equals(method)) {
                JSONObject r = state(ctx, args);
                r.put("process", currentProcessName());
                return r;
            }
            if ("control".equals(method)) {
                JSONObject dev = args.optJSONObject("device");
                String did = dev == null ? ""
                        : (dev.optString("id", "").isEmpty() ? String.valueOf(dev.optLong("did", 0)) : dev.optString("id", ""));
                long reqSeq = args.optLong("seq", 0);
                DeviceSeqStore.Handle devLock = null;
                try {
                    if (!did.isEmpty()) {
                        devLock = DeviceSeqStore.tryAcquire(new File(ctx.getFilesDir(), "relay_seq"), did);
                        long latest = devLock != null ? devLock.readLatest() : readLatestBestEffort(ctx, did);
                        // 旧指令被更新指令取代：seq < latest → 丢弃，不再下发。
                        if (reqSeq > 0 && RelayOrderGuard.isStaleSeq(reqSeq, latest)) {
                            out.put("ok", false);
                            out.put("channel", "mihome");
                            out.put("process", currentProcessName());
                            out.put("stale", true);
                            out.put("error", "旧指令已被更新指令取代");
                            String model = dev == null ? "" : dev.optString("model", "");
                            try {
                                Bridge.log(ctx, "relay", "[relay] 丢弃过期请求(被更新指令取代) model=" + model
                                        + " seq=" + reqSeq + " latest=" + latest + " [" + currentProcessName() + "]");
                            } catch (Throwable ignored) {}
                            return out;
                        }
                        if (devLock != null && reqSeq > 0) devLock.commitSeq(reqSeq);
                    }
                    JSONObject r = control(ctx, args);
                    r.put("process", currentProcessName());
                    try {
                        String model = dev == null ? "" : dev.optString("model", "");
                        String specUrn = dev == null ? "" : dev.optString("specUrn", "");
                        JSONObject rb = r.optJSONObject("readback");
                        String rbText = rb == null ? "" : " expect=" + rb.optString("expect") + " readback=" + rb.optString("actual") + " raw=" + rb.optString("raw", "");
                        Bridge.log(ctx, "relay", "米家后端 control " + args.optString("action", "")
                                + " model=" + model + " specUrn=" + specUrn
                                + " seq=" + reqSeq
                                + " siid=" + r.optInt("siid", -1)
                                + " piid=" + r.optInt("piid", -1) + rbText
                                + " -> " + (r.optBoolean("ok") ? "OK" : r.optString("error"))
                                + " [" + currentProcessName() + "]");
                    } catch (Throwable ignored) {}
                    return r;
                } finally {
                    if (devLock != null) devLock.close();
                }
            }
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("process", currentProcessName());
            out.put("error", "unknown relay method: " + method);
            return out;
        } finally {
            if (execLock != null) execLock.close();
        }
    }

    /** 未抢到设备锁时的只读最新序号（best effort，仅用于序号比对，不写）。 */
    private static long readLatestBestEffort(Context ctx, String did) {
        try {
            File f = new File(new File(ctx.getFilesDir(), "relay_seq"), "seq_" + DeviceSeqStore.sanitize(did) + ".txt");
            if (!f.exists()) return 0;
            String line = new String(java.nio.file.Files.readAllBytes(f.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return line.isEmpty() ? 0 : Long.parseLong(line);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private Object hostApi() throws Exception {
        Class<?> apiClass = Class.forName("com.xiaomi.smarthome.device.api.XmPluginHostApi", false, cl);
        return apiClass.getMethod("instance").invoke(null);
    }

    private Class<?> apiClass() throws Exception {
        return Class.forName("com.xiaomi.smarthome.device.api.XmPluginHostApi", false, cl);
    }

    private JSONObject listDevices() throws Exception {
        JSONObject out = new JSONObject();
        Object api = hostApi();
        if (api == null) throw new Exception("XmPluginHostApi 尚未初始化");
        Object listObj = apiClass().getMethod("getDeviceList").invoke(api);
        Map<String, String> roomMap = roomMapFromApi(api);
        JSONArray arr = new JSONArray();
        int online = 0;
        if (listObj instanceof List) {
            for (Object d : (List<?>) listObj) {
                if (d == null) continue;
                String did = strField(d, "did");
                String name = strField(d, "name");
                String model = strField(d, "model");
                boolean isOnline = boolField(d, "isOnline");
                if (isOnline) online++;
                JSONObject o = new JSONObject();
                o.put("id", did);
                o.put("did", parseLong(did));
                o.put("name", name.isEmpty() ? (model.isEmpty() ? "米家设备" : model) : name);
                o.put("model", model);
                String room = roomMap.get(did);
                if (room == null || room.isEmpty()) room = firstStr(d, "roomName", "room", "locationName", "homeName", "location");
                o.put("room", room == null ? "" : room);
                o.put("online", isOnline);
                o.put("isOnline", isOnline);
                o.put("mac", strField(d, "mac"));
                o.put("specUrn", strField(d, "specUrn"));
                o.put("parentId", strField(d, "parentId"));
                o.put("parentModel", strField(d, "parentModel"));
                try {
                    Object pid = field(d, "pid");
                    if (pid != null) o.put("pid", String.valueOf(pid));
                } catch (Throwable ignored) {
                }
                arr.put(o);
            }
        }
        out.put("ok", true);
        out.put("channel", "mihome");
        out.put("devices", arr);
        out.put("count", arr.length());
        out.put("online", online);
        out.put("api", "XmPluginHostApi.getDeviceList");
        return out;
    }

    /** 米家原生房间列表：XmPluginHostApi.getRoomAll() → RoomStat{id,name,dids}。 */
    private JSONObject rooms() throws Exception {
        JSONObject out = new JSONObject();
        Object api = hostApi();
        if (api == null) throw new Exception("XmPluginHostApi 尚未初始化");
        JSONArray arr = new JSONArray();
        Object listObj = apiClass().getMethod("getRoomAll").invoke(api);
        if (listObj instanceof List) {
            for (Object r : (List<?>) listObj) {
                if (r == null) continue;
                JSONObject o = new JSONObject();
                o.put("id", firstStr(r, "id", "f983id"));
                o.put("name", strField(r, "name"));
                JSONArray da = new JSONArray();
                Object dids = field(r, "dids");
                if (dids instanceof List) {
                    for (Object d : (List<?>) dids) if (d != null) da.put(String.valueOf(d));
                }
                o.put("dids", da);
                arr.put(o);
            }
        }
        out.put("ok", true);
        out.put("channel", "mihome");
        out.put("rooms", arr);
        out.put("count", arr.length());
        out.put("api", "XmPluginHostApi.getRoomAll");
        return out;
    }

    /** 米家原生设备控制器能力树：DeviceController.getServices() → 属性/动作（nameType、access、范围/枚举）。 */
    private JSONObject capabilities(JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        String did = didFromArgs(args);
        Object api = hostApi();
        if (api == null) throw new Exception("XmPluginHostApi 尚未初始化");
        Object controller = null;
        try { controller = apiClass().getMethod("getSpecDeviceController", String.class).invoke(api, did); } catch (Throwable ignored) {}
        JSONArray servicesArr = new JSONArray();
        JSONArray propsArr = new JSONArray();
        JSONArray actsArr = new JSONArray();
        if (controller != null) {
            Iterable<?> services = asIterable(invokeNoArg(controller, "getServices"));
            if (services != null) {
                for (Object svc : services) {
                    if (svc == null) continue;
                    int siid = asInt(invokeNoArg(svc, "getIid"), -1);
                    if (siid < 0) continue;
                    JSONObject so = new JSONObject();
                    so.put("siid", siid);
                    so.put("type", strOf(invokeNoArg(svc, "getType")));
                    so.put("name", strOf(invokeNoArg(svc, "getName")));
                    so.put("description", strOf(invokeNoArg(svc, "getDescription")));
                    JSONArray ps = new JSONArray();
                    Iterable<?> props = asIterable(invokeNoArg(svc, "getProperties"));
                    if (props != null) {
                        for (Object prop : props) {
                            JSONObject po = propJson(prop, siid);
                            if (po == null) continue;
                            ps.put(po);
                            propsArr.put(po);
                        }
                    }
                    so.put("properties", ps);
                    JSONArray as = new JSONArray();
                    Iterable<?> acts = asIterable(invokeNoArg(svc, "getActions"));
                    if (acts != null) {
                        for (Object act : acts) {
                            if (act == null) continue;
                            JSONObject ao = new JSONObject();
                            ao.put("siid", siid);
                            ao.put("aiid", asInt(invokeNoArg(act, "getIid"), -1));
                            ao.put("type", strOf(invokeNoArg(act, "getType")));
                            ao.put("nameType", strOf(invokeNoArg(act, "getTypeName")));
                            ao.put("name", strOf(invokeNoArg(act, "getName")));
                            ao.put("description", strOf(invokeNoArg(act, "getDescription")));
                            Object in = invokeNoArg(act, "getInJSONArray");
                            if (in != null) ao.put("in", String.valueOf(in));
                            as.put(ao);
                            actsArr.put(ao);
                        }
                    }
                    so.put("actions", as);
                    servicesArr.put(so);
                }
            }
        }
        out.put("ok", true);
        out.put("channel", "mihome");
        out.put("did", did);
        out.put("hasController", controller != null);
        out.put("services", servicesArr);
        out.put("properties", propsArr);
        out.put("actions", actsArr);
        out.put("api", "DeviceController.getServices");
        return out;
    }

    private JSONObject propJson(Object prop, int siid) throws Exception {
        if (prop == null) return null;
        int piid = asInt(invokeNoArg(prop, "getIid"), -1);
        if (piid < 0) return null;
        JSONObject po = new JSONObject();
        po.put("siid", siid);
        po.put("piid", piid);
        po.put("type", strOf(invokeNoArg(prop, "getType")));
        po.put("nameType", strOf(invokeNoArg(prop, "getTypeName")));
        po.put("name", strOf(invokeNoArg(prop, "getName")));
        po.put("description", strOf(invokeNoArg(prop, "getDescription")));
        po.put("unit", strOf(invokeNoArg(prop, "getUnit")));
        po.put("format", strOf(invokeNoArg(prop, "getFormatString")));
        try {
            Object ac = prop.getClass().getMethod("access").invoke(prop);
            if (ac != null) {
                JSONObject ao = new JSONObject();
                ao.put("readable", truthy(invokeNoArg(ac, "isReadable")));
                ao.put("writable", truthy(invokeNoArg(ac, "isWritable")));
                ao.put("notifiable", truthy(invokeNoArg(ac, "isNotifiable")));
                po.put("access", ao);
            }
        } catch (Throwable ignored) {}
        try {
            Object cv = invokeNoArg(prop, "getConstraintValue");
            if (cv != null) {
                Object vals = invokeNoArg(cv, "values");
                if (vals instanceof Iterable) {
                    JSONArray ja = new JSONArray();
                    for (Object vd : (Iterable<?>) vals) {
                        if (vd == null) continue;
                        JSONObject vo = new JSONObject();
                        Object vv = invokeNoArg(vd, "valueObject");
                        vo.put("value", vv == null ? "" : vv);
                        vo.put("description", strOf(invokeNoArg(vd, "description")));
                        ja.put(vo);
                    }
                    po.put("enum", ja);
                } else {
                    Object min = invokeNoArg(cv, "getMin");
                    Object max = invokeNoArg(cv, "getMax");
                    Object step = invokeNoArg(cv, "getStep");
                    if (min != null || max != null) {
                        JSONObject ro = new JSONObject();
                        ro.put("min", min == null ? JSONObject.NULL : min);
                        ro.put("max", max == null ? JSONObject.NULL : max);
                        ro.put("step", step == null ? JSONObject.NULL : step);
                        po.put("range", ro);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return po;
    }

    private String didFromArgs(JSONObject args) throws Exception {
        if (args == null) throw new Exception("missing args");
        JSONObject device = args.optJSONObject("device");
        String did = device != null ? didOf(device) : args.optString("did", "");
        if (did.isEmpty()) throw new Exception("missing device id");
        return did;
    }

    /** 设备真实在线状态以米家设备列表的 isOnline 为准；状态属性必须走异步 getSpecProperties 实时读取。 */
    private JSONObject state(Context ctx, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        JSONObject device = args.optJSONObject("device");
        if (device == null) throw new Exception("missing device");
        String did = didOf(device);
        Object api = hostApi();
        boolean online = device.optBoolean("online", device.optBoolean("cloudOnline", false));
        boolean onlineKnown = device.has("online") || device.has("cloudOnline");
        try {
            Object ds = apiClass().getMethod("getDeviceByDid", String.class).invoke(api, did);
            if (ds != null) { online = boolField(ds, "isOnline"); onlineKnown = true; }
        } catch (Throwable ignored) {}
        Object controller = null;
        try {
            controller = apiClass().getMethod("getSpecDeviceController", String.class).invoke(api, did);
        } catch (Throwable ignored) {
        }

        JSONObject st = new JSONObject();
        st.put("online", online);
        st.put("onlineKnown", onlineKnown);
        st.put("on", false);
        st.put("onKnown", false);
        st.put("stateKnown", false);
        st.put("brightness", -1);
        st.put("colorTemp", -1);
        st.put("targetTemp", -1);
        st.put("mode", -1);
        st.put("playingState", -1);
        st.put("volume", -1);
        st.put("mute", false);
        st.put("muteKnown", false);
        st.put("error", "");
        st.put("ts", System.currentTimeMillis());
        st.put("source", "device_list");
        st.put("extra", new JSONObject());

        if (!online) {
            String summary = "离线";
            st.put("summary", summary);
            out.put("ok", true);
            out.put("channel", "mihome");
            out.put("source", "device_list");
            out.put("online", online);
            out.put("onlineKnown", onlineKnown);
            out.put("onKnown", false);
            out.put("stateKnown", false);
            out.put("summary", summary);
            out.put("state", st);
            return out;
        }
        if (controller == null) {
            String summary = "在线 · 不支持状态读取";
            st.put("summary", summary);
            out.put("ok", true);
            out.put("channel", "mihome");
            out.put("source", "device_list");
            out.put("online", online);
            out.put("onlineKnown", onlineKnown);
            out.put("onKnown", false);
            out.put("stateKnown", false);
            out.put("summary", summary);
            out.put("state", st);
            return out;
        }

        // 统一走米家原生 DeviceController 能力树，按设备自身能力解析标准语义属性，不按品类/型号分支。
        // 开关属性必须使用同服务配对解析，绝不把其他服务的 is-on 当作电源状态。
        Map<String, PropRef> roles = new LinkedHashMap<>();
        PropRef powerProp = findPowerProp(controller);
        if (powerProp != null) roles.put("switch", powerProp);
        for (String role : new String[]{"brightness", "colorTemp", "targetTemp", "mode", "temperature", "humidity", "battery",
                "playing-state", "volume", "mute"}) {
            PropRef pr = findPropByNames(controller, role);
            if (pr != null) roles.put(role, pr);
        }
        if (roles.isEmpty()) {
            String summary = "在线 · 不支持状态读取";
            st.put("summary", summary);
            out.put("ok", true);
            out.put("channel", "mihome");
            out.put("source", "device_list");
            out.put("online", online);
            out.put("onlineKnown", onlineKnown);
            out.put("onKnown", false);
            out.put("stateKnown", false);
            out.put("summary", summary);
            out.put("state", st);
            return out;
        }

        LiveRead lr = liveRead(ctx, controller, roles, 4000);
        boolean cachedFallback = false;
        if (!lr.ok || lr.values.isEmpty()) {
            Map<String, Object> cached = readDevicePropCache(api, did, roles);
            if (!cached.isEmpty()) {
                lr.ok = true;
                lr.values.putAll(cached);
                cachedFallback = true;
            }
        }
        try { Log.d(TAG, "state did=" + maskId(did) + " roles=" + roles.size() + " ok=" + lr.ok + " cached=" + cachedFallback); } catch (Throwable ignored) {}
        if (!lr.ok) {
            String err = "米家属性读取失败: " + (lr.error == null ? "未知错误" : lr.error);
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("online", online);
            out.put("onlineKnown", onlineKnown);
            out.put("error", err);
            out.put("state", st);
            try {
                Bridge.log(ctx, "relay", "state 失败 did=" + maskId(did) + " roles=" + roles.keySet() + " err=" + err);
            } catch (Throwable ignored) {}
            return out;
        }

        boolean onKnown = false;
        boolean on = false;
        int brightness = -1;
        int colorTemp = -1;
        double targetTemp = -1;
        int mode = -1;
        int playingState = -1;
        int volume = -1;
        boolean mute = false;
        boolean muteKnown = false;
        JSONObject extra = new JSONObject();
        boolean any = false;

        if (lr.values.containsKey("switch")) {
            Object v = lr.values.get("switch");
            if (v != null) { on = truthy(v); onKnown = true; any = true; }
        }
        if (lr.values.containsKey("brightness")) {
            Object v = lr.values.get("brightness");
            if (v != null) {
                int iv = asInt(v, -1);
                if (iv >= 0 && iv <= 100) { brightness = iv; any = true; }
            }
        }
        if (lr.values.containsKey("colorTemp")) {
            Object v = lr.values.get("colorTemp");
            if (v != null) {
                int iv = asInt(v, -1);
                if (iv > 0) { colorTemp = iv; any = true; }
            }
        }
        if (lr.values.containsKey("targetTemp")) {
            Object v = lr.values.get("targetTemp");
            if (v != null) {
                double dv = asDouble(v, -1);
                if (dv > 0) { targetTemp = dv; any = true; }
            }
        }
        if (lr.values.containsKey("mode")) {
            Object v = lr.values.get("mode");
            if (v != null) {
                int iv = asInt(v, -1);
                if (iv >= 0) { mode = iv; any = true; }
            }
        }
        if (lr.values.containsKey("playing-state")) {
            Object v = lr.values.get("playing-state");
            if (v != null) {
                int iv = asInt(v, -1);
                if (iv >= 0 && iv <= 2) { playingState = iv; any = true; }
            }
        }
        if (lr.values.containsKey("volume")) {
            Object v = lr.values.get("volume");
            if (v != null) {
                int iv = asInt(v, -1);
                if (iv >= 0) { volume = iv; any = true; }
            }
        }
        if (lr.values.containsKey("mute")) {
            Object v = lr.values.get("mute");
            if (v != null) { mute = truthy(v); muteKnown = true; any = true; }
        }
        try {
            if (lr.values.containsKey("temperature") && lr.values.get("temperature") != null) {
                double dv = asDouble(lr.values.get("temperature"), Double.NaN);
                if (!Double.isNaN(dv)) { extra.put("temperature", dv); any = true; }
            }
            if (lr.values.containsKey("humidity") && lr.values.get("humidity") != null) {
                double dv = asDouble(lr.values.get("humidity"), Double.NaN);
                if (!Double.isNaN(dv)) { extra.put("humidity", dv); any = true; }
            }
            if (lr.values.containsKey("battery") && lr.values.get("battery") != null) {
                int iv = asInt(lr.values.get("battery"), -1);
                if (iv >= 0) { extra.put("battery", iv); any = true; }
            }
        } catch (Throwable ignored) {}

        String summary;
        if (!any) {
            summary = "在线 · 状态未获取";
        } else {
            String ps = playingStateText(playingState);
            StringBuilder sb = new StringBuilder();
            if (onKnown) sb.append(on ? "已开启" : "已关闭");
            else if (!ps.isEmpty()) sb.append(ps);
            else sb.append("在线");
            if (onKnown && !ps.isEmpty()) sb.append(" · ").append(ps);
            if (volume >= 0) sb.append(" · 音量 ").append(volume).append("%");
            if (muteKnown) sb.append(mute ? " · 已静音" : " · 未静音");
            if (brightness > 0) sb.append(" · 亮度 ").append(brightness).append("%");
            if (targetTemp > 0) sb.append(" · 目标 ").append(fmtTemp(targetTemp)).append("℃");
            if (colorTemp > 0) sb.append(" · 色温 ").append(colorTemp);
            if (extra.has("temperature")) sb.append(" · ").append(targetTemp > 0 ? "当前 " : "").append(extra.optDouble("temperature")).append("℃");
            if (extra.has("humidity")) sb.append(" · 湿度 ").append(extra.optDouble("humidity")).append("%");
            if (extra.has("battery")) sb.append(" · 电量 ").append(extra.optInt("battery")).append("%");
            summary = sb.toString();
        }

        st.put("on", on);
        st.put("onKnown", onKnown);
        st.put("stateKnown", any);
        st.put("brightness", brightness);
        st.put("colorTemp", colorTemp);
        st.put("targetTemp", targetTemp);
        st.put("mode", mode);
        st.put("playingState", playingState);
        st.put("volume", volume);
        st.put("mute", mute);
        st.put("muteKnown", muteKnown);
        st.put("extra", extra);
        st.put("summary", summary);
        st.put("source", cachedFallback ? "shadow" : "live");
        st.put("stale", cachedFallback);
        st.put("ts", System.currentTimeMillis());

        out.put("ok", true);
        out.put("channel", "mihome");
        out.put("source", cachedFallback ? "shadow" : "live");
        out.put("stale", cachedFallback);
        out.put("online", online);
        out.put("onlineKnown", onlineKnown);
        out.put("on", on);
        out.put("onKnown", onKnown);
        out.put("stateKnown", any);
        out.put("summary", summary);
        out.put("state", st);
        return out;
    }

    private static String maskId(String id) {
        if (id == null || id.isEmpty()) return "";
        if (id.length() <= 4) return "***";
        return id.substring(0, 2) + "***" + id.substring(id.length() - 2);
    }

    private static boolean isSensitiveProp(String nameType, String type) {
        String s = ((nameType == null ? "" : nameType) + " " + (type == null ? "" : type)).toLowerCase(Locale.ROOT);
        return s.contains("serial") || s.contains("mac") || s.contains("ssid") || s.contains("uuid")
                || s.contains("token") || s.contains("account") || s.contains("latitude") || s.contains("longitude");
    }

    private static String playingStateText(int ps) {
        if (ps == 1) return "正在播放";
        if (ps == 2) return "已暂停";
        if (ps == 0) return "已停止";
        return "";
    }

    /**
     * 通用属性实时读取：枚举 DeviceController 能力树的任意属性（按 nameType/type/名称或 siid+piid 筛选），
     * 通过 getSpecProperties 实时读取；不按设备型号/品类写死。蓝牙/弱网失败时允许本地属性缓存兜底并标明 stale。
     */
    private JSONObject properties(Context ctx, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        out.put("channel", "mihome");
        String did = didFromArgs(args);
        Object api = hostApi();
        if (api == null) throw new Exception("XmPluginHostApi 尚未初始化");
        Object controller = getSpecController(api, did);
        if (controller == null) {
            out.put("ok", false);
            out.put("did", did);
            out.put("error", "米家原生 DeviceController 不可用（控制器未就绪）");
            return out;
        }
        List<String> wanted = new ArrayList<>();
        Object namesObj = args.opt("names");
        if (namesObj instanceof JSONArray) {
            JSONArray ja = (JSONArray) namesObj;
            for (int i = 0; i < ja.length(); i++) {
                String w = ja.optString(i, "").trim();
                if (!w.isEmpty()) wanted.add(w);
            }
        } else if (namesObj != null) {
            String ns = String.valueOf(namesObj).trim();
            if (!ns.isEmpty()) {
                for (String part : ns.split("[,，\\s]+")) {
                    if (!part.trim().isEmpty()) wanted.add(part.trim());
                }
            }
        }
        int filterSiid = args.optInt("siid", -1);
        int filterPiid = args.optInt("piid", -1);
        boolean includeSensitive = args.optBoolean("includeSensitive", false);
        boolean exactPair = filterSiid > 0 && filterPiid > 0;
        Map<String, String> wantedLower = new LinkedHashMap<>();
        for (String w : wanted) wantedLower.put(w.toLowerCase(Locale.ROOT), w);
        java.util.Set<String> foundWanted = new java.util.LinkedHashSet<>();

        Map<String, PropRef> roles = new LinkedHashMap<>();
        Map<String, JSONObject> metaByKey = new LinkedHashMap<>();
        try {
            Iterable<?> services = asIterable(invokeNoArg(controller, "getServices"));
            if (services != null) {
                for (Object svc : services) {
                    if (svc == null) continue;
                    int siid = asInt(invokeNoArg(svc, "getIid"), -1);
                    if (siid <= 0) continue;
                    if (exactPair && siid != filterSiid) continue;
                    Iterable<?> props = asIterable(invokeNoArg(svc, "getProperties"));
                    if (props == null) continue;
                    for (Object prop : props) {
                        if (prop == null) continue;
                        int piid = asInt(invokeNoArg(prop, "getIid"), -1);
                        if (piid <= 0) continue;
                        if (exactPair && piid != filterPiid) continue;
                        JSONObject pj = propJson(prop, siid);
                        if (pj == null) continue;
                        String nt = pj.optString("nameType", "");
                        String typ = pj.optString("type", "");
                        String nm = pj.optString("name", "");
                        String desc = pj.optString("description", "");
                        JSONObject access = pj.optJSONObject("access");
                        boolean readable = access == null || access.optBoolean("readable", true);
                        String key = siid + ":" + piid;
                        if (!wantedLower.isEmpty()) {
                            boolean match = false;
                            String[] cand = new String[]{nt, typ, nm, desc, key};
                            for (String w : wantedLower.keySet()) {
                                for (String c : cand) {
                                    if (c != null && !c.isEmpty() && w.equalsIgnoreCase(c)) {
                                        match = true;
                                        foundWanted.add(w);
                                        break;
                                    }
                                }
                                if (match) break;
                            }
                            if (!match) continue;
                        } else if (!readable) {
                            continue;
                        }
                        pj.put("readable", readable);
                        pj.put("key", key);
                        if (!readable) {
                            pj.put("value", JSONObject.NULL);
                            pj.put("available", false);
                            pj.put("note", "属性不可读");
                        }
                        metaByKey.put(key, pj);
                        if (readable) {
                            PropRef pr = new PropRef();
                            pr.siid = siid;
                            pr.piid = piid;
                            roles.put(key, pr);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            out.put("ok", false);
            out.put("did", did);
            out.put("error", "枚举设备属性失败: " + (t.getMessage() == null ? t.toString() : t.getMessage()));
            return out;
        }
        if (exactPair && metaByKey.isEmpty()) {
            out.put("ok", false);
            out.put("did", did);
            out.put("error", "设备能力树中没有属性 " + filterSiid + "/" + filterPiid);
            return out;
        }
        List<String> missing = new ArrayList<>();
        for (Map.Entry<String, String> e : wantedLower.entrySet()) {
            if (!foundWanted.contains(e.getKey())) missing.add(e.getValue());
        }

        LiveRead lr = new LiveRead();
        boolean cachedFallback = false;
        if (!roles.isEmpty()) {
            lr = liveRead(ctx, controller, roles, wanted.isEmpty() ? 6500 : 4500);
            if ((!lr.ok || lr.values.isEmpty())) {
                Map<String, Object> cached = readDevicePropCache(api, did, roles);
                if (!cached.isEmpty()) {
                    lr.ok = true;
                    lr.values.putAll(cached);
                    cachedFallback = true;
                }
            }
            if (!lr.ok) {
                out.put("ok", false);
                out.put("did", did);
                out.put("error", "属性读取失败: " + (lr.error == null ? "未知错误" : lr.error));
                out.put("count", metaByKey.size());
                return out;
            }
        }

        JSONArray items = new JSONArray();
        int valueCount = 0;
        int redactedCount = 0;
        for (Map.Entry<String, JSONObject> e : metaByKey.entrySet()) {
            JSONObject pj = e.getValue();
            if (roles.containsKey(e.getKey())) {
                Object v = lr.values.get(e.getKey());
                boolean has = v != null;
                if (has) {
                    if (!includeSensitive && isSensitiveProp(pj.optString("nameType", ""), pj.optString("type", ""))) {
                        pj.put("value", "[redacted]");
                        pj.put("redacted", true);
                        redactedCount++;
                    } else {
                        pj.put("value", v);
                    }
                    pj.put("available", true);
                    valueCount++;
                } else {
                    pj.put("value", JSONObject.NULL);
                    pj.put("available", false);
                }
            }
            items.put(pj);
        }
        out.put("ok", true);
        out.put("did", did);
        out.put("api", "DeviceController.getSpecProperties");
        out.put("source", cachedFallback ? "shadow" : "live");
        out.put("stale", cachedFallback);
        out.put("count", items.length());
        out.put("valueCount", valueCount);
        out.put("redactedCount", redactedCount);
        out.put("properties", items);
        out.put("missing", new JSONArray(missing));
        if (items.length() > 0 && valueCount == 0) {
            out.put("note", "已枚举到属性，但本次实时读取未返回值");
        }
        return out;
    }

private static String normalizeAction(String a) {
        String s = a == null ? "" : a.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "": return "toggle";
            case "开": case "打开": case "开启": return "on";
            case "关": case "关闭": case "关上": return "off";
            case "切换": return "toggle";
            case "亮度": return "brightness";
            case "brightness_delta": case "调亮": case "调暗": return "brightness_delta";
            case "色温": return "colorTemp";
            case "colortemp": case "color_temp": case "color-temperature": return "colorTemp";
            case "目标温度": case "设定温度": case "温度": return "targetTemp";
            case "targettemp": case "target_temp": case "target-temperature": return "targetTemp";
            case "模式": return "mode";
            case "设置属性": return "set_prop";
            case "执行动作": return "call_action";
            default: return s;
        }
    }

    private Object getSpecController(Object api, String did) {
        try {
            return apiClass().getMethod("getSpecDeviceController", String.class).invoke(api, did);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 统一控制入口：所有动作都交给米家原生控制器 DeviceController
     * （getPropertyIid/getActionIid → newPropertyParam/newActionParam → setSpecProperty/doAction），
     * 由米家按设备自身能力树路由到局域网/蓝牙/网关/云端；本层不按设备型号/品类做任何分支。
     */
    private JSONObject control(Context ctx, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        out.put("channel", "mihome");
        JSONObject device = args.optJSONObject("device");
        if (device == null) throw new Exception("missing device");
        String did = didOf(device);
        if (did.isEmpty()) throw new Exception("missing device id");
        String action = normalizeAction(args.optString("action", ""));
        Object api = hostApi();
        if (api == null) throw new Exception("XmPluginHostApi 尚未初始化");
        if ("refresh".equals(action)) {
            JSONObject st = state(ctx, args);
            out.put("ok", st.optBoolean("ok", false));
            out.put("state", st.optJSONObject("state"));
            return out;
        }
        Object controller = getSpecController(api, did);
        if (controller == null) {
            out.put("ok", false);
            out.put("error", "米家原生 DeviceController 不可用（控制器未就绪）");
            out.put("api", "DeviceController");
            return out;
        }

        if ("on".equals(action) || "off".equals(action)) {
            boolean target = "on".equals(action);
            return controlOnOff(ctx, out, controller, action, target);
        }

        if ("toggle".equals(action)) {
            // toggle 必须使用与 state()/on/off 相同的同服务配对解析，不能读全局 is-on 猜目标。
            PropRef on = findPowerProp(controller);
            if (on == null) {
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("action", action);
                out.put("dispatched", false);
                out.put("confirmed", false);
                out.put("verified", false);
                out.put("status", "failed");
                out.put("error", "设备能力树未提供同服务的可靠开关属性，无法判断 toggle 目标");
                out.put("api", "DeviceController.getServices");
                return out;
            }
            Object cur = readValue(ctx, controller, on);
            if (cur == null) {
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("action", action);
                out.put("dispatched", false);
                out.put("confirmed", false);
                out.put("verified", false);
                out.put("status", "failed");
                out.put("error", "无法读取当前开关状态，未执行 toggle");
                out.put("api", "DeviceController.getSpecProperties");
                return out;
            }
            boolean wantOn = !truthy(cur);
            JSONObject r = controlOnOff(ctx, out, controller, wantOn ? "on" : "off", wantOn);
            r.put("action", action);
            r.put("toggleTarget", wantOn ? "on" : "off");
            return r;
        }

        if ("brightness".equals(action) || "brightness_delta".equals(action) || "colorTemp".equals(action)
                || "targetTemp".equals(action) || "mode".equals(action)) {
            PropRef pr = findPropByNames(controller, action);
            if (pr == null) {
                out.put("ok", false);
                out.put("error", "设备能力树未提供属性: " + action);
                out.put("api", "DeviceController.getPropertyIid");
                return out;
            }
            Object value;
            if ("brightness_delta".equals(action)) {
                double delta = args.optDouble("value", args.optDouble("delta", Double.NaN));
                if (Double.isNaN(delta)) throw new Exception("brightness_delta 缺少 delta");
                Object cur = readValue(ctx, controller, pr);
                double base = asDouble(cur, 0);
                double next = base + delta;
                if (!Double.isNaN(pr.min)) next = Math.max(pr.min, next);
                if (!Double.isNaN(pr.max)) next = Math.min(pr.max, next);
                value = Math.round(next);
            } else {
                Object v = args.opt("value");
                if (v == null) v = args.opt("mode");
                if (v == null) throw new Exception(action + " 缺少 value");
                value = coerceValue(pr, v);
            }
            CallResult cr = setProp(ctx, controller, pr.siid, pr.piid, value);
            return finishWithReadback(ctx, out, cr, action, value, controller, pr, 0);
        }

        if ("set_prop".equals(action)) {
            String nameType = args.optString("name", args.optString("nameType", "")).trim();
            if (nameType.isEmpty()) throw new Exception("set_prop 缺少属性 name(nameType)");
            PropRef pr = findPropByNameType(controller, nameType);
            if (pr == null) {
                out.put("ok", false);
                out.put("error", "设备能力树未提供属性: " + nameType);
                return out;
            }
            Object v = args.opt("value");
            if (v == null) throw new Exception("set_prop 缺少 value");
            v = coerceValue(pr, v);
            CallResult cr = setProp(ctx, controller, pr.siid, pr.piid, v);
            return finishWithReadback(ctx, out, cr, action, v, controller, pr, 0);
        }

        if ("call_action".equals(action)) {
            String nameType = args.optString("name", args.optString("nameType", "")).trim();
            if (nameType.isEmpty()) throw new Exception("call_action 缺少动作 name(nameType)");
            ActionRef ar = findActionByNameType(controller, nameType);
            if (ar == null) {
                out.put("ok", false);
                out.put("error", "设备能力树未提供动作: " + nameType);
                return out;
            }
            List<Object> list = parseActionArgs(args);
            CallResult cr = doAction(ctx, controller, ar.siid, ar.aiid, list);
            out.put("siid", ar.siid);
            out.put("aiid", ar.aiid);
            out.put("nameType", nameType);
            return finishAction(ctx, out, cr, action, null, controller, null);
        }

        if ("action".equals(action) || "raw".equals(action)) {
            int siid = args.optInt("siid", -1);
            int piid = args.optInt("piid", -1);
            int aiid = args.optInt("aiid", -1);
            if (siid >= 0 && aiid >= 0) {
                CallResult cr = doAction(ctx, controller, siid, aiid, parseActionArgs(args));
                return result(out, cr, action, null);
            }
            if (siid >= 0 && piid >= 0 && args.has("value")) {
                PropRef pr = new PropRef();
                pr.siid = siid;
                pr.piid = piid;
                enrichProp(controller, pr);
                Object v = coerceValue(pr, args.opt("value"));
                CallResult cr = setProp(ctx, controller, siid, piid, v);
                return finishWithReadback(ctx, out, cr, action, v, controller, pr, 0);
            }
            out.put("ok", false);
            out.put("error", "raw 需要 siid+aiid(动作) 或 siid+piid+value(属性)");
            return out;
        }

        out.put("ok", false);
        out.put("channel", "mihome");
        out.put("error", "不支持的 action: " + action);
        return out;
    }

    /** on/off 回读长轮询总预算：14s（10-15s 区间内完成首轮+回退动作确认），命中立即提前返回。 */
    private static final long ONOFF_CONFIRM_BUDGET_MS = 14000;
    /** on/off 首轮（动作/属性）回读切片：5s 内未确认则进入回退；无回退路径时可用满总预算。 */
    private static final long ONOFF_FIRST_SLICE_MS = 5000;
    /** 其他属性写入的回读上限。 */
    private static final long READBACK_TIMEOUT_MS = 5000;
    private static final long READBACK_POLL_INTERVAL_MS = 300;

    /** 在总预算内计算本次回读切片：不小于 minMs，且不超过 maxMs。 */
    private static long sliceTimeout(long deadlineMs, long maxMs, long minMs) {
        long remain = deadlineMs - System.currentTimeMillis();
        if (remain < minMs) remain = minMs;
        return Math.min(maxMs, remain);
    }

    /**
     * on/off 统一原生控制（无型号/品类分支，只按 DeviceController 能力树路由）：
     * 1) 优先执行 turn-on / turn-off 原生动作；2) 无动作时才写 switch/on 属性；
     * 3) 属性写入返回成功但回读不符（或读不到）时，必须回退到原生 turn-on / turn-off 动作；
     * 4) 回读为 12s 长轮询，提前命中即返回；结果区分 dispatched（已下发）与 confirmed（已确认）。
     */
    private JSONObject controlOnOff(Context ctx, JSONObject out, Object controller, String action, boolean target) throws Exception {
        final long confirmDeadline = System.currentTimeMillis() + ONOFF_CONFIRM_BUDGET_MS;
        List<PowerCapabilityResolver.Service> services = readPowerServices(controller);
        PowerCapabilityResolver.PowerTarget pt = PowerCapabilityResolver.resolveTarget(services, target);
        ActionRef ar = toActionRef(pt.action);
        PropRef sw = toPropRef(controller, pt.property);
        String actionNameType = "on".equals(action) ? "turn-on" : "turn-off";
        out.put("pairing", pt.reason);
        if (ar == null && sw == null) {
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("action", action);
            out.put("dispatched", false);
            out.put("confirmed", false);
            out.put("verified", false);
            out.put("status", "failed");
            out.put("error", "设备能力树未提供同服务的开关动作或可靠开关属性");
            out.put("api", "DeviceController.getServices");
            return out;
        }
        if (ar != null) {
            out.put("actionSiid", ar.siid);
            out.put("actionAiid", ar.aiid);
            out.put("nameType", actionNameType);
        }
        if (sw != null) {
            out.put("siid", sw.siid);
            out.put("piid", sw.piid);
        }
        CallResult actionCr = null;
        if (ar != null) {
            actionCr = doAction(ctx, controller, ar.siid, ar.aiid, new ArrayList<>());
            if (actionCr.interrupted) return result(out, actionCr, action, target);
            if (actionCr.ok) {
                if (sw == null || !sw.readable) {
                    // 同服务无可读可靠电源属性：只确认“已下发”，绝不跨服务回退写其他属性。
                    return buildVerdictResult(out, action, target, false,
                            ControlVerdict.dispatchedOnly(true), null,
                            "DeviceController.doAction", ONOFF_CONFIRM_BUDGET_MS);
                }
                long t1 = sliceTimeout(confirmDeadline, ONOFF_FIRST_SLICE_MS, 3000);
                ReadbackPoller.Outcome rb = readback(ctx, controller, sw.siid, sw.piid, target, 0, t1);
                if (rb.verified()) {
                    return buildVerdictResult(out, action, target, true,
                            ControlVerdict.withReadback(true, rb.readable, rb.matched), rb,
                            "DeviceController.doAction", t1);
                }
                // 动作已下发但回读未确认：仅允许用同一服务的可靠属性补发同一目标。
                if (sw.writable) {
                    CallResult propCr = setSwitchProp(ctx, controller, sw.siid, sw.piid, target);
                    if (propCr.ok) {
                        long t2 = sliceTimeout(confirmDeadline, ONOFF_CONFIRM_BUDGET_MS, 4000);
                        ReadbackPoller.Outcome rb2 = readback(ctx, controller, sw.siid, sw.piid, target, 0, t2);
                        out.put("fallback", "property");
                        return buildVerdictResult(out, action, target, true,
                                ControlVerdict.withReadback(true, rb2.readable, rb2.matched), rb2,
                                "DeviceController.setSpecProperty", t2);
                    }
                    JSONObject res = buildVerdictResult(out, action, target, true,
                            ControlVerdict.withReadback(true, rb.readable, rb.matched), rb,
                            "DeviceController.doAction", t1);
                    res.put("fallback", "property-failed");
                    res.put("fallbackError", propCr.error == null ? "" : propCr.error);
                    return res;
                }
                return buildVerdictResult(out, action, target, true,
                        ControlVerdict.withReadback(true, rb.readable, rb.matched), rb,
                        "DeviceController.doAction", t1);
            }
            // 动作调用失败：仅当同一服务存在可靠可写属性时继续属性路径。
        }
        if (sw != null && sw.writable) {
            CallResult propCr = setSwitchProp(ctx, controller, sw.siid, sw.piid, target);
            if (!propCr.ok) {
                out.put("siid", sw.siid);
                out.put("piid", sw.piid);
                if (actionCr != null && actionCr.error != null && !actionCr.error.isEmpty()) {
                    propCr.error = "动作失败(" + actionCr.error + ")；属性写入失败(" + propCr.error + ")";
                }
                return result(out, propCr, action, target);
            }
            long tp1 = (ar != null)
                    ? sliceTimeout(confirmDeadline, ONOFF_FIRST_SLICE_MS, 3000)
                    : sliceTimeout(confirmDeadline, ONOFF_CONFIRM_BUDGET_MS, 4000);
            ReadbackPoller.Outcome rb = readback(ctx, controller, sw.siid, sw.piid, target, 0, tp1);
            if (rb.verified()) {
                return buildVerdictResult(out, action, target, true,
                        ControlVerdict.withReadback(true, rb.readable, rb.matched), rb,
                        "DeviceController.setSpecProperty", tp1);
            }
            // 属性写入返回成功但回读不符/读不到：同一服务的原生 turn-on / turn-off 动作回退。
            if (ar != null && OnOffPolicy.fallbackToAction(true, rb.readable, rb.matched, true)) {
                CallResult ac2 = doAction(ctx, controller, ar.siid, ar.aiid, new ArrayList<>());
                if (ac2.ok) {
                    long tp2 = sliceTimeout(confirmDeadline, ONOFF_CONFIRM_BUDGET_MS, 4000);
                    ReadbackPoller.Outcome rb2 = readback(ctx, controller, sw.siid, sw.piid, target, 0, tp2);
                    out.put("fallback", "action");
                    return buildVerdictResult(out, action, target, true,
                            ControlVerdict.withReadback(true, rb2.readable, rb2.matched), rb2,
                            "DeviceController.doAction", tp2);
                }
            }
            return buildVerdictResult(out, action, target, true,
                    ControlVerdict.withReadback(true, rb.readable, rb.matched), rb,
                    "DeviceController.setSpecProperty", tp1);
        }
        return result(out, actionCr == null ? new CallResult() : actionCr, action, target);
    }

    /** 按 ControlVerdict 组装回包：ok/verified/confirmed/dispatched/status 语义严格区分。 */
    private JSONObject buildVerdictResult(JSONObject out, String action, Object expected, boolean hasReadback,
                                          ControlVerdict v, ReadbackPoller.Outcome rb, String apiUsed,
                                          long timeoutMs) throws Exception {
        out.put("ok", v.ok);
        out.put("channel", "mihome");
        out.put("action", action);
        if (expected != null) out.put("value", expected);
        out.put("dispatched", v.dispatched);
        out.put("confirmed", v.confirmed);
        out.put("verified", v.verified);
        out.put("status", v.status);
        if (apiUsed != null && !apiUsed.isEmpty()) out.put("api", apiUsed);
        if (hasReadback && rb != null) {
            JSONObject rbj = new JSONObject();
            rbj.put("expect", rb.expectedText);
            rbj.put("actual", rb.actualText);
            rbj.put("readable", rb.readable);
            rbj.put("matched", rb.matched);
            rbj.put("verified", rb.readable && rb.matched);
            rbj.put("elapsed_ms", rb.elapsedMs);
            rbj.put("attempts", rb.attempts);
            rbj.put("raw", rb.raw);
            out.put("readback", rbj);
        }
        if (!v.ok) {
            if (hasReadback && rb != null && !rb.readable) {
                out.put("error", "已下发但未能在 " + timeoutMs + "ms 内回读确认: "
                        + (rb.error == null || rb.error.isEmpty() ? "回读失败" : rb.error));
            } else if (hasReadback && rb != null && !rb.matched) {
                out.put("error", "已下发但回读状态不符(期望 " + rb.expectedText + "，实际 " + rb.actualText + ")");
            } else if (!v.dispatched) {
                out.put("error", "米家执行失败");
            }
        }
        return out;
    }

    private JSONObject finishAction(Context ctx, JSONObject out, CallResult cr, String action, Object expected,
                                    Object controller, PropRef pr) throws Exception {
        if (!cr.ok) return result(out, cr, action, expected);
        if (pr == null) {
            // 无回读属性的纯动作：只标记已下发；verified 恒为 false（没有读到/匹配任何属性）。
            return buildVerdictResult(out, action, expected, false, ControlVerdict.dispatchedOnly(true),
                    null, out.optString("api", "DeviceController.doAction"), READBACK_TIMEOUT_MS);
        }
        return finishWithReadback(ctx, out, cr, action, expected, controller, pr, 0);
    }

    private Object readValue(Context ctx, Object controller, PropRef pr) {
        Map<String, PropRef> one = new LinkedHashMap<>();
        one.put("v", pr);
        LiveRead lr = liveRead(ctx, controller, one, 1200);
        return lr.ok ? lr.values.get("v") : null;
    }

    private static String[] nameTypesForRole(String role) {
        switch (role) {
            case "switch": return new String[]{"on", "switch", "power"};
            case "brightness": return new String[]{"brightness", "bright-level"};
            case "colorTemp": return new String[]{"color-temperature", "color-temp"};
            case "targetTemp": return new String[]{"target-temperature"};
            case "mode": return new String[]{"mode"};
            case "temperature": return new String[]{"temperature"};
            case "humidity": return new String[]{"relative-humidity"};
            case "battery": return new String[]{"battery-level"};
            default: return new String[]{role};
        }
    }

    private PropRef findPropByNames(Object controller, String role) {
        for (String nt : nameTypesForRole(role)) {
            PropRef pr = findPropByNameType(controller, nt);
            if (pr != null) return pr;
        }
        return null;
    }

    /** 走米家原生 DeviceController.getPropertyIid(nameType)；同控制器能力树兜底。 */
    private PropRef findPropByNameType(Object controller, String nameType) {
        if (controller == null || nameType == null || nameType.trim().isEmpty()) return null;
        String nt = nameType.trim();
        int[] pair = pairToInts(getIidPair(controller, "getPropertyIid", nt));
        if (pair != null) {
            PropRef pr = new PropRef();
            pr.siid = pair[0];
            pr.piid = pair[1];
            return enrichProp(controller, pr);
        }
        String tail = nt;
        if (nt.startsWith("urn:")) {
            String[] parts = nt.split(":");
            if (parts.length >= 4) {
                tail = parts[3];
                pair = pairToInts(getIidPair(controller, "getPropertyIid", tail));
                if (pair != null) {
                    PropRef pr = new PropRef();
                    pr.siid = pair[0];
                    pr.piid = pair[1];
                    return enrichProp(controller, pr);
                }
            }
        }
        try {
            Iterable<?> services = asIterable(invokeNoArg(controller, "getServices"));
            if (services == null) return null;
            String want = tail.toLowerCase(Locale.ROOT);
            for (Object svc : services) {
                if (svc == null) continue;
                int siid = asInt(invokeNoArg(svc, "getIid"), -1);
                Iterable<?> props = asIterable(invokeNoArg(svc, "getProperties"));
                if (siid <= 0 || props == null) continue;
                for (Object prop : props) {
                    if (prop == null) continue;
                    String type = strOf(invokeNoArg(prop, "getType"));
                    String tn = strOf(invokeNoArg(prop, "getTypeName"));
                    String lower = type.toLowerCase(Locale.ROOT);
                    if (want.equalsIgnoreCase(tn) || want.equalsIgnoreCase(type)
                            || want.equalsIgnoreCase(strOf(invokeNoArg(prop, "getName")))
                            || lower.contains(":property:" + want + ":") || lower.endsWith(":property:" + want)) {
                        int piid = asInt(invokeNoArg(prop, "getIid"), -1);
                        if (piid > 0) {
                            PropRef pr = new PropRef();
                            pr.siid = siid;
                            pr.piid = piid;
                            return fillPropMeta(pr, prop);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private ActionRef findActionByNameType(Object controller, String nameType) {
        if (controller == null || nameType == null || nameType.trim().isEmpty()) return null;
        String nt = nameType.trim();
        int[] pair = pairToInts(getIidPair(controller, "getActionIid", nt));
        if (pair != null) {
            ActionRef ar = new ActionRef();
            ar.siid = pair[0];
            ar.aiid = pair[1];
            return ar;
        }
        String tail = nt;
        if (nt.startsWith("urn:")) {
            String[] parts = nt.split(":");
            if (parts.length >= 4) {
                tail = parts[3];
                pair = pairToInts(getIidPair(controller, "getActionIid", tail));
                if (pair != null) {
                    ActionRef ar = new ActionRef();
                    ar.siid = pair[0];
                    ar.aiid = pair[1];
                    return ar;
                }
            }
        }
        try {
            Iterable<?> services = asIterable(invokeNoArg(controller, "getServices"));
            if (services == null) return null;
            String want = tail.toLowerCase(Locale.ROOT);
            for (Object svc : services) {
                if (svc == null) continue;
                int siid = asInt(invokeNoArg(svc, "getIid"), -1);
                Iterable<?> acts = asIterable(invokeNoArg(svc, "getActions"));
                if (siid <= 0 || acts == null) continue;
                for (Object act : acts) {
                    if (act == null) continue;
                    String type = strOf(invokeNoArg(act, "getType")).toLowerCase(Locale.ROOT);
                    String tn = strOf(invokeNoArg(act, "getTypeName")).toLowerCase(Locale.ROOT);
                    if (want.equals(tn) || want.equals(type)
                            || type.contains(":action:" + want + ":") || type.endsWith(":action:" + want)) {
                        int aiid = asInt(invokeNoArg(act, "getIid"), -1);
                        if (aiid > 0) {
                            ActionRef ar = new ActionRef();
                            ar.siid = siid;
                            ar.aiid = aiid;
                            return ar;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private Object getIidPair(Object controller, String methodName, String nameType) {
        try {
            Method m = controller.getClass().getMethod(methodName, String.class);
            m.setAccessible(true);
            return m.invoke(controller, nameType);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private int[] pairToInts(Object pair) {
        if (pair == null) return null;
        Object f = field(pair, "first");
        Object s = field(pair, "second");
        if (f == null && s == null) {
            f = invokeNoArg(pair, "getFirst");
            s = invokeNoArg(pair, "getSecond");
        }
        if (f == null || s == null) return null;
        if (f instanceof Number && s instanceof Number) {
            return new int[]{((Number) f).intValue(), ((Number) s).intValue()};
        }
        int a = asInt(invokeNoArg(f, "getIid"), -1);
        int b = asInt(invokeNoArg(s, "getIid"), -1);
        if (a > 0 && b > 0) return new int[]{a, b};
        return null;
    }

    /** 用同一 DeviceController 的能力树补齐属性元数据（type/枚举/范围/可写），用于值类型转换与范围约束。 */
    private PropRef enrichProp(Object controller, PropRef pr) {
        if (controller == null || pr == null || !pr.enumValues.isEmpty()) return pr;
        try {
            Iterable<?> services = asIterable(invokeNoArg(controller, "getServices"));
            if (services == null) return pr;
            for (Object svc : services) {
                if (svc == null) continue;
                int siid = asInt(invokeNoArg(svc, "getIid"), -1);
                if (siid != pr.siid) continue;
                Iterable<?> props = asIterable(invokeNoArg(svc, "getProperties"));
                if (props == null) continue;
                for (Object prop : props) {
                    if (prop == null) continue;
                    int piid = asInt(invokeNoArg(prop, "getIid"), -1);
                    if (piid == pr.piid) return fillPropMeta(pr, prop);
                }
            }
        } catch (Throwable ignored) {}
        return pr;
    }

    private PropRef fillPropMeta(PropRef p, Object prop) {
        p.type = strOf(invokeNoArg(prop, "getType"));
        p.nameType = strOf(invokeNoArg(prop, "getTypeName"));
        p.name = strOf(invokeNoArg(prop, "getName"));
        p.desc = strOf(invokeNoArg(prop, "getDescription"));
        try {
            Object ac = prop.getClass().getMethod("access").invoke(prop);
            if (ac != null) {
                p.writable = truthy(invokeNoArg(ac, "isWritable"));
                p.readable = truthy(invokeNoArg(ac, "isReadable"));
            }
        } catch (Throwable ignored) {}
        try {
            Object cv = invokeNoArg(prop, "getConstraintValue");
            if (cv != null) {
                Object vals = invokeNoArg(cv, "values");
                if (vals instanceof Iterable) {
                    for (Object vd : (Iterable<?>) vals) {
                        if (vd == null) continue;
                        p.enumValues.add(invokeNoArg(vd, "valueObject"));
                        p.enumDescs.add(strOf(invokeNoArg(vd, "description")));
                    }
                } else {
                    p.min = asDouble(invokeNoArg(cv, "getMin"), Double.NaN);
                    p.max = asDouble(invokeNoArg(cv, "getMax"), Double.NaN);
                }
            }
        } catch (Throwable ignored) {}
        return p;
    }

    /** 按设备能力树声明把用户输入转换成属性值类型（bool/整数/浮点/枚举描述），不做任何型号判断。 */
    private Object coerceValue(PropRef pr, Object v) {
        if (pr == null || v == null) return v;
        String t = pr.type == null ? "" : pr.type.toLowerCase(Locale.ROOT);
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (!pr.enumValues.isEmpty()) {
                for (int i = 0; i < pr.enumValues.size(); i++) {
                    Object ev = pr.enumValues.get(i);
                    String desc = i < pr.enumDescs.size() ? pr.enumDescs.get(i) : "";
                    if (ev != null && (s.equals(String.valueOf(ev)) || s.equalsIgnoreCase(desc)
                            || (!desc.isEmpty() && (desc.contains(s) || s.contains(desc))))) {
                        return ev;
                    }
                }
            }
            String l = s.toLowerCase(Locale.ROOT);
            boolean boolType = t.endsWith(":bool") || t.contains(":bool:");
            if (boolType || "true".equals(l) || "false".equals(l) || "on".equals(l) || "off".equals(l)
                    || "开".equals(l) || "关".equals(l) || "打开".equals(l) || "关闭".equals(l)) {
                if ("on".equals(l) || "true".equals(l) || "1".equals(l) || "开".equals(l) || "打开".equals(l) || "开启".equals(l)) {
                    if (boolType || !t.contains("int") && !t.contains("float") && !t.contains("double")) return Boolean.TRUE;
                } else if ("off".equals(l) || "false".equals(l) || "0".equals(l) || "关".equals(l) || "关闭".equals(l)) {
                    if (boolType || !t.contains("int") && !t.contains("float") && !t.contains("double")) return Boolean.FALSE;
                }
            }
            if (t.contains("float") || t.contains("double")) {
                try { return Double.parseDouble(s); } catch (Throwable ignored) {}
            }
            boolean intType = t.contains("int") || t.contains("uint");
            if (intType || s.matches("-?\\d+(\\.0+)?")) {
                try { return (int) Math.round(Double.parseDouble(s)); } catch (Throwable ignored) {}
            }
        } else if (v instanceof Number) {
            int iv = ((Number) v).intValue();
            for (Object ev : pr.enumValues) {
                if (ev instanceof Number && ((Number) ev).intValue() == iv) return ev;
            }
            double d = ((Number) v).doubleValue();
            boolean floatType = t.contains("float") || t.contains("double");
            if (!floatType && Math.abs(d - Math.rint(d)) < 1e-6) return (int) Math.rint(d);
        }
        return v;
    }

    private List<Object> parseActionArgs(JSONObject args) throws Exception {
        List<Object> list = new ArrayList<>();
        Object raw = args.opt("args");
        if (raw == null) raw = args.opt("actionArgs");
        if (raw instanceof JSONArray) {
            JSONArray ja = (JSONArray) raw;
            for (int i = 0; i < ja.length(); i++) list.add(ja.get(i));
        } else if (raw instanceof String && !((String) raw).trim().isEmpty()) {
            String s = ((String) raw).trim();
            try {
                JSONArray ja = new JSONArray(s);
                for (int i = 0; i < ja.length(); i++) list.add(ja.get(i));
            } catch (Throwable ignored) {
                for (String part : s.split(",")) {
                    String x = part.trim();
                    if (x.isEmpty()) continue;
                    if (x.matches("-?\\d+")) list.add(Integer.parseInt(x));
                    else if (x.matches("-?\\d+\\.\\d+")) list.add(Double.parseDouble(x));
                    else if ("true".equalsIgnoreCase(x) || "false".equalsIgnoreCase(x)) list.add(Boolean.parseBoolean(x));
                    else list.add(x);
                }
            }
        }
        return list;
    }

    private JSONObject result(JSONObject out, CallResult cr, String action, Object value) throws Exception {
        out.put("ok", cr.ok);
        out.put("channel", "mihome");
        out.put("action", action);
        if (value != null) out.put("value", value);
        out.put("dispatched", cr.ok);
        out.put("confirmed", false);
        out.put("verified", false);
        out.put("status", cr.ok ? "dispatched" : "failed");
        if (!cr.ok) out.put("error", cr.error == null ? "米家执行失败" : cr.error);
        else out.put("api", "mihome");
        return out;
    }

    /** 属性 siid/piid 解析结果。 */
    private static final class PropRef {
        int siid;
        int piid;
        String type = "";
        String nameType = "";
        String name = "";
        String desc = "";
        boolean readable = true;
        boolean writable = true;
        double min = Double.NaN;
        double max = Double.NaN;
        final List<Object> enumValues = new ArrayList<>();
        final List<String> enumDescs = new ArrayList<>();
    }

    /** 回读结果（内部传递）。 */
    private static final class ReadbackResult {
        boolean match;
        boolean readable;
        int attempts;
        long elapsedMs;
        String expectedText = "";
        String actualText = "";
        String raw = "";
        String reason = "";
        String error = "";
    }

    /**
     * 按 MIoT Spec 属性 type 解析 siid/piid：显式参数 → 设备映射 → 遍历 controller.getServices()/getProperties()。
     * 不再猜默认 2/1；找不到就返回 null，由调用方明确报“不支持”，避免把不支持当成关闭。
     */
    private PropRef resolveProp(Object controller, JSONObject device, JSONObject args, String role,
                                int defSiid, int defPiid) {
        String siidKey;
        String piidKey;
        switch (role) {
            case "brightness": siidKey = "siidBrightness"; piidKey = "piidBrightness"; break;
            case "colorTemp": siidKey = "siidColorTemp"; piidKey = "piidColorTemp"; break;
            case "targetTemp": siidKey = "siidTargetTemp"; piidKey = "piidTargetTemp"; break;
            case "mode": siidKey = "siidMode"; piidKey = "piidMode"; break;
            case "switch":
            default: siidKey = "siidSwitch"; piidKey = "piidSwitch"; break;
        }
        if (args != null) {
            int aSiid = intArg(args, "siid", -1);
            int aPiid = intArg(args, "piid", -1);
            if (aSiid > 0 && aPiid > 0) {
                PropRef pr = new PropRef(); pr.siid = aSiid; pr.piid = aPiid; return pr;
            }
        }
        // 注意：旧版 MiDevice 对非灯/非空调也会自动写入默认映射（如 targetTemp=2/2、mode=2/3），
        // 不能作为权威来源；有 controller 时只按 MIoT Spec type 精确解析。
        return findSpecProp(controller, role);
    }

    /** 遍历 DeviceController → ServiceController → PropertyController 的 MIoT Spec 定义。 */
    private PropRef findSpecProp(Object controller, String role) {
        if (controller == null) return null;
        try {
            Object servicesObj = invokeNoArg(controller, "getServices");
            Iterable<?> services = asIterable(servicesObj);
            if (services == null) return null;
            PropRef nameFallback = null;
            for (Object svc : services) {
                if (svc == null) continue;
                int siid = asInt(invokeNoArg(svc, "getIid"), -1);
                if (siid <= 0) continue;
                Object propsObj = invokeNoArg(svc, "getProperties");
                Iterable<?> props = asIterable(propsObj);
                if (props == null) continue;
                for (Object prop : props) {
                    if (prop == null) continue;
                    int piid = asInt(invokeNoArg(prop, "getIid"), -1);
                    if (piid <= 0) continue;
                    String type = strOf(invokeNoArg(prop, "getType")).toLowerCase(Locale.ROOT);
                    String name = strOf(invokeNoArg(prop, "getName"));
                    String desc = strOf(invokeNoArg(prop, "getDescription"));
                    if (typeMatches(role, type)) {
                        PropRef pr = new PropRef();
                        pr.siid = siid; pr.piid = piid;
                        return pr;
                    }
                    if (nameFallback == null && nameMatches(role, name, desc)) {
                        PropRef pr = new PropRef();
                        pr.siid = siid; pr.piid = piid;
                        nameFallback = pr;
                    }
                }
            }
            return nameFallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Iterable<?> asIterable(Object o) {
        if (o == null) return null;
        if (o instanceof Map) return ((Map<?, ?>) o).values();
        if (o instanceof Iterable) return (Iterable<?>) o;
        if (o.getClass().isArray()) {
            int n = java.lang.reflect.Array.getLength(o);
            List<Object> list = new ArrayList<>(n);
            for (int i = 0; i < n; i++) list.add(java.lang.reflect.Array.get(o, i));
            return list;
        }
        return null;
    }

    private static String strOf(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private Object invokeNoArg(Object target, String name) {
        try {
            Method m = target.getClass().getMethod(name);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 从 DeviceController.getServices() 读取完整能力树，供纯 Java 同服务电源配对解析。 */
    private List<PowerCapabilityResolver.Service> readPowerServices(Object controller) {
        List<PowerCapabilityResolver.Service> out = new ArrayList<>();
        if (controller == null) return out;
        try {
            Iterable<?> services = asIterable(invokeNoArg(controller, "getServices"));
            if (services == null) return out;
            for (Object svc : services) {
                if (svc == null) continue;
                PowerCapabilityResolver.Service ps = new PowerCapabilityResolver.Service();
                ps.siid = asInt(invokeNoArg(svc, "getIid"), -1);
                ps.type = strOf(invokeNoArg(svc, "getType"));
                ps.name = strOf(invokeNoArg(svc, "getName"));
                ps.description = strOf(invokeNoArg(svc, "getDescription"));
                Iterable<?> props = asIterable(invokeNoArg(svc, "getProperties"));
                if (props != null) {
                    for (Object prop : props) {
                        if (prop == null) continue;
                        int piid = asInt(invokeNoArg(prop, "getIid"), -1);
                        if (piid <= 0) continue;
                        PowerCapabilityResolver.Property pp = new PowerCapabilityResolver.Property();
                        pp.siid = ps.siid;
                        pp.piid = piid;
                        pp.type = strOf(invokeNoArg(prop, "getType"));
                        pp.nameType = strOf(invokeNoArg(prop, "getTypeName"));
                        pp.name = strOf(invokeNoArg(prop, "getName"));
                        pp.description = strOf(invokeNoArg(prop, "getDescription"));
                        boolean readable = true;
                        boolean writable = true;
                        try {
                            Object ac = prop.getClass().getMethod("access").invoke(prop);
                            if (ac != null) {
                                readable = truthy(invokeNoArg(ac, "isReadable"));
                                writable = truthy(invokeNoArg(ac, "isWritable"));
                            }
                        } catch (Throwable ignored) {}
                        pp.readable = readable;
                        pp.writable = writable;
                        ps.properties.add(pp);
                    }
                }
                Iterable<?> acts = asIterable(invokeNoArg(svc, "getActions"));
                if (acts != null) {
                    for (Object act : acts) {
                        if (act == null) continue;
                        int aiid = asInt(invokeNoArg(act, "getIid"), -1);
                        if (aiid <= 0) continue;
                        PowerCapabilityResolver.Action pa = new PowerCapabilityResolver.Action();
                        pa.siid = ps.siid;
                        pa.aiid = aiid;
                        pa.type = strOf(invokeNoArg(act, "getType"));
                        pa.nameType = strOf(invokeNoArg(act, "getTypeName"));
                        pa.name = strOf(invokeNoArg(act, "getName"));
                        pa.description = strOf(invokeNoArg(act, "getDescription"));
                        ps.actions.add(pa);
                    }
                }
                out.add(ps);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private PropRef findPowerProp(Object controller) {
        List<PowerCapabilityResolver.Service> services = readPowerServices(controller);
        PowerCapabilityResolver.Property p = PowerCapabilityResolver.resolveStateProperty(services);
        return toPropRef(controller, p);
    }

    private PropRef toPropRef(Object controller, PowerCapabilityResolver.Property p) {
        if (p == null) return null;
        PropRef pr = new PropRef();
        pr.siid = p.siid;
        pr.piid = p.piid;
        pr.type = p.type == null ? "" : p.type;
        pr.nameType = p.nameType == null ? "" : p.nameType;
        pr.name = p.name == null ? "" : p.name;
        pr.desc = p.description == null ? "" : p.description;
        pr.readable = p.readable;
        pr.writable = p.writable;
        try { return enrichProp(controller, pr); } catch (Throwable ignored) { return pr; }
    }

    private ActionRef toActionRef(PowerCapabilityResolver.Action a) {
        if (a == null) return null;
        ActionRef ar = new ActionRef();
        ar.siid = a.siid;
        ar.aiid = a.aiid;
        return ar;
    }

    /** 遍历 DeviceController.getServices() → Service.getActions() 查找 turn-on / turn-off 动作。 */
    private ActionRef findSpecAction(Object controller, String role) {
        if (controller == null) return null;
        try {
            Object servicesObj = invokeNoArg(controller, "getServices");
            Iterable<?> services = asIterable(servicesObj);
            if (services == null) return null;
            String want = "on".equals(role) ? ":action:turn-on" : ":action:turn-off";
            for (Object svc : services) {
                if (svc == null) continue;
                int siid = asInt(invokeNoArg(svc, "getIid"), -1);
                if (siid <= 0) continue;
                Object actsObj = invokeNoArg(svc, "getActions");
                Iterable<?> acts = asIterable(actsObj);
                if (acts == null) continue;
                for (Object act : acts) {
                    if (act == null) continue;
                    String type = strOf(invokeNoArg(act, "getType")).toLowerCase(Locale.ROOT);
                    if (type.contains(want) || type.endsWith(want)) {
                        int aiid = asInt(invokeNoArg(act, "getIid"), -1);
                        if (aiid > 0) {
                            ActionRef ar = new ActionRef();
                            ar.siid = siid; ar.aiid = aiid;
                            return ar;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final class ActionRef {
        int siid;
        int aiid;
    }

    private boolean typeMatches(String role, String type) {
        if (type == null || type.isEmpty()) return false;
        String[] names;
        switch (role) {
            case "switch": names = new String[]{"on", "switch", "power"}; break;
            case "brightness": names = new String[]{"brightness", "bright-level"}; break;
            case "colorTemp": names = new String[]{"color-temperature", "color-temp"}; break;
            case "targetTemp": names = new String[]{"target-temperature"}; break;
            case "mode": names = new String[]{"mode"}; break;
            case "temperature": names = new String[]{"temperature"}; break;
            case "humidity": names = new String[]{"relative-humidity"}; break;
            case "battery": names = new String[]{"battery-level"}; break;
            default: return false;
        }
        for (String n : names) {
            if (type.contains(":property:" + n + ":") || type.endsWith(":property:" + n)) return true;
        }
        return false;
    }

    private boolean nameMatches(String role, String name, String desc) {
        String s = ((name == null ? "" : name) + " " + (desc == null ? "" : desc)).toLowerCase(Locale.ROOT);
        if (s.trim().isEmpty()) return false;
        switch (role) {
            case "switch": return s.contains("开关") || s.contains("switch") || s.contains("power");
            case "brightness": return s.contains("亮度") || s.contains("brightness");
            case "colorTemp": return s.contains("色温") || s.contains("color temp") || s.contains("color-temperature");
            case "targetTemp": return s.contains("目标温度") || s.contains("target temp") || s.contains("target-temp");
            case "mode": return s.contains("模式") || s.equals("mode");
            case "temperature": {
                boolean wrong = s.contains("target") || s.contains("目标") || s.contains("color") || s.contains("色温");
                return !wrong && (s.contains("温度") || s.contains("temperature"));
            }
            case "humidity": return s.contains("湿度") || s.contains("humidity");
            case "battery": return s.contains("电量") || s.contains("battery");
            default: return false;
        }
    }

    /** 蓝牙/弱网设备实时查询可能返回超时码；优先用米家本地属性缓存 getDeviceProp(did) 兜底。 */
    private Map<String, Object> readDevicePropCache(Object api, String did, Map<String, PropRef> roles) {
        Map<String, Object> out = new HashMap<>();
        try {
            Object res = apiClass().getMethod("getDeviceProp", String.class).invoke(api, did);
            JSONArray arr = null;
            if (res instanceof JSONArray) arr = (JSONArray) res;
            else if (res instanceof String) {
                String s = ((String) res).trim();
                if (s.startsWith("[")) arr = new JSONArray(s);
            }
            if (arr == null || arr.length() == 0) return out;
            JSONObject o = arr.optJSONObject(0);
            if (o == null) return out;
            Map<String, String> roleByKey = new HashMap<>();
            for (Map.Entry<String, PropRef> e : roles.entrySet()) {
                PropRef pr = e.getValue();
                if (pr != null) roleByKey.put(pr.siid + ":" + pr.piid, e.getKey());
            }
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next(); // prop.<siid>.<piid>
                if (k == null || !k.startsWith("prop.")) continue;
                String[] parts = k.split("\\.");
                if (parts.length < 3) continue;
                String role = roleByKey.get(parts[1] + ":" + parts[2]);
                if (role != null && !o.isNull(k)) {
                    out.put(role, o.opt(k));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static class LiveRead {
        boolean ok;
        String error = "";
        Map<String, Object> values = new HashMap<>();
    }

    /**
     * 通过 DeviceController.getSpecProperties → XmPluginHostApi.getPropertyValues 异步实时读取。
     * 关键：getPropertyValue() 只读 controller 内存缓存；每次 getSpecDeviceController() 都是新对象，
     * 同步 getPropertyValue() 永远是 null（旧实现因此把 null 当 false/-1 并标 live）。
     */
    private LiveRead liveRead(Context ctx, Object controller, Map<String, PropRef> roles, long timeoutMs) {
        LiveRead out = new LiveRead();
        if (controller == null || roles == null || roles.isEmpty()) {
            out.ok = true;
            return out;
        }
        try {
            Method newProp = null;
            for (Method m : controller.getClass().getMethods()) {
                if ("newPropertyParam".equals(m.getName()) && m.getParameterTypes().length == 2) {
                    newProp = m; break;
                }
            }
            if (newProp == null) { out.error = "DeviceController 缺少 newPropertyParam"; return out; }
            List<Object> params = new ArrayList<>();
            Map<String, String> roleByKey = new HashMap<>();
            for (Map.Entry<String, PropRef> e : roles.entrySet()) {
                PropRef pr = e.getValue();
                if (pr == null) continue;
                Object p = newProp.invoke(controller, pr.siid, pr.piid);
                params.add(p);
                roleByKey.put(pr.siid + ":" + pr.piid, e.getKey());
            }
            if (params.isEmpty()) { out.ok = true; return out; }
            CallbackHandle cb = callback(cl);
            Method getter = null;
            for (Method m : controller.getClass().getMethods()) {
                if (!"getSpecProperties".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 3 && pt[0] == Context.class && pt[2] == cb.cbClass) {
                    getter = m; break;
                }
            }
            if (getter == null) { out.error = "DeviceController 缺少 getSpecProperties"; return out; }
            getter.invoke(controller, ctx, params, cb.proxy);
            CallResult cr = await(cb, timeoutMs);
            if (cr.interrupted) { out.error = "查询被中断"; return out; }
            if (!cr.ok) { out.error = cr.error == null ? "getSpecProperties onFailure" : cr.error; return out; }
            Object val = cr.value;
            Iterable<?> list = asIterable(val);
            if (list == null) { out.error = "getSpecProperties 返回空"; return out; }
            for (Object item : list) {
                if (item == null) continue;
                int siid = asInt(invokeNoArg(item, "getSiid"), -1);
                int piid = asInt(invokeNoArg(item, "getPiid"), -1);
                int code = asInt(invokeNoArg(item, "getResultCode"), 0);
                String role = roleByKey.get(siid + ":" + piid);
                if (role == null) continue;
                if (code != 0) continue;
                Object v = invokeNoArg(item, "getValue");
                if (v != null) out.values.put(role, v);
            }
            out.ok = true;
            return out;
        } catch (Throwable t) {
            out.error = t.getMessage() == null ? t.toString() : t.getMessage();
            return out;
        }
    }

    /**
     * 写入/动作成功后在超时内长轮询回读（ReadbackPoller）：可读且匹配立即返回；
     * 不再用固定 2 次短重试，也不使用 controller 本地私有缓存。
     */
    private ReadbackPoller.Outcome readback(Context ctx, Object controller, final int siid, final int piid,
                                            Object expected, double tolerance, long timeoutMs) {
        final PropRef target = new PropRef();
        target.siid = siid;
        target.piid = piid;
        ReadbackPoller.Probe probe = new ReadbackPoller.Probe() {
            @Override public ReadbackPoller.ProbeSample read() {
                Map<String, PropRef> one = new LinkedHashMap<>();
                one.put("target", target);
                LiveRead lr = liveRead(ctx, controller, one, 1200);
                if (!lr.ok) {
                    return ReadbackPoller.ProbeSample.unreadable(
                            lr.error == null || lr.error.isEmpty() ? "回读失败" : lr.error);
                }
                Object v = lr.values.get("target");
                if (v == null) return ReadbackPoller.ProbeSample.unreadable("回读值为空");
                return ReadbackPoller.ProbeSample.readable(v);
            }
        };
        return ReadbackPoller.poll(probe, expected, tolerance, timeoutMs, READBACK_POLL_INTERVAL_MS,
                ReadbackPoller.SYSTEM_CLOCK, ReadbackPoller.SYSTEM_SLEEPER);
    }

    /** set 成功后做实时回读校验并组装回包：verified=readable&&matched；ok 仅在回读确认后为 true。 */
    private JSONObject finishWithReadback(Context ctx, JSONObject out, CallResult cr, String action, Object expected,
                                         Object controller, PropRef pr, double tolerance) throws Exception {
        if (!cr.ok) return result(out, cr, action, expected);
        long timeoutMs = ("on".equals(action) || "off".equals(action) || "toggle".equals(action))
                ? ONOFF_CONFIRM_BUDGET_MS : READBACK_TIMEOUT_MS;
        ReadbackPoller.Outcome rb = readback(ctx, controller, pr.siid, pr.piid, expected, tolerance, timeoutMs);
        out.put("siid", pr.siid);
        out.put("piid", pr.piid);
        ControlVerdict v = ControlVerdict.withReadback(true, rb.readable, rb.matched);
        String apiUsed = "DeviceController.setSpecProperty";
        if ("call_action".equals(action) || "action".equals(action) || "raw".equals(action)) {
            apiUsed = "DeviceController.doAction";
        }
        return buildVerdictResult(out, action, expected, true, v, rb, apiUsed, timeoutMs);
    }

    /** legacy callMethod 兜底成功后：controller 可用则尝试 spec 实时回读；读不到不报假成功。 */
    private JSONObject legacyWithReadback(Context ctx, JSONObject lr, Object controller, PropRef pr, Object expected, double tolerance) throws Exception {
        try {
            ReadbackPoller.Outcome rb = readback(ctx, controller, pr.siid, pr.piid, expected, tolerance, READBACK_TIMEOUT_MS);
            boolean verified = rb.readable && rb.matched;
            lr.put("verified", verified);
            lr.put("confirmed", verified);
            lr.put("dispatched", lr.optBoolean("ok", false));
            lr.put("status", verified ? "confirmed" : (lr.optBoolean("ok", false) ? "dispatched" : "failed"));
            JSONObject rbj = new JSONObject();
            rbj.put("expect", rb.expectedText);
            rbj.put("actual", rb.actualText);
            rbj.put("readable", rb.readable);
            rbj.put("matched", rb.matched);
            rbj.put("verified", verified);
            rbj.put("elapsed_ms", rb.elapsedMs);
            rbj.put("attempts", rb.attempts);
            rbj.put("raw", rb.raw);
            lr.put("readback", rbj);
            if (verified) {
                lr.put("ok", true);
            } else {
                lr.put("ok", false);
                lr.put("error", rb.readable
                        ? "米家未回读到目标状态(期望 " + rb.expectedText + "，实际 " + rb.actualText + ")"
                        : "米家回读失败: " + rb.error);
            }
        } catch (Throwable t) {
            lr.put("verified", false);
            lr.put("confirmed", false);
            lr.put("warning", "回读异常: " + (t.getMessage() == null ? t.toString() : t.getMessage()));
        }
        return lr;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private JSONObject legacyControl(Object api, JSONObject device, String action, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        String did = didOf(device);
        String method;
        JSONArray params = new JSONArray();
        if ("on".equals(action)) {
            method = device.optString("legacyPowerSetMethod", "set_power");
            params.put("on");
        } else if ("off".equals(action)) {
            method = device.optString("legacyPowerSetMethod", "set_power");
            params.put("off");
        } else if ("toggle".equals(action)) {
            method = device.optString("legacyPowerSetMethod", "set_power");
            params.put("toggle");
        } else if ("brightness".equals(action) || "brightness_delta".equals(action)) {
            method = device.optString("legacyBrightSetMethod", "set_bright");
            int v = args.optInt("value", 50);
            if ("brightness_delta".equals(action)) v = 50 + args.optInt("delta", 0);
            if (v < 1) v = 1;
            if (v > 100) v = 100;
            params.put(v);
        } else if ("refresh".equals(action)) {
            method = "get_prop";
            params.put(device.optString("legacyPowerProp", "power"));
        } else {
            out.put("ok", false);
            out.put("channel", "mihome");
            out.put("error", "旧协议不支持 action: " + action);
            return out;
        }
        CallResult cr = callMethod(api, did, method, params);
        return result(out, cr, action, params.length() > 0 ? params.opt(0) : null);
    }

    private String didOf(JSONObject device) throws Exception {
        String did = device.optString("did", "");
        if (did.isEmpty() || "0".equals(did)) did = device.optString("id", "");
        if (did.isEmpty()) throw new Exception("missing device id");
        return did;
    }

    private int intArg(JSONObject o, String key, int def) {
        if (o == null) return def;
        if (!o.has(key)) return def;
        try {
            Object v = o.opt(key);
            if (v instanceof Number) return ((Number) v).intValue();
            return Integer.parseInt(String.valueOf(v));
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s.trim()); } catch (Throwable ignored) { return 0; }
    }

    private static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).doubleValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(java.util.Locale.ROOT);
        return "true".equals(s) || "on".equals(s) || "1".equals(s);
    }

    private Object field(Object target, String name) {
        Class<?> c = target.getClass();
        while (c != null && c != Object.class) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private String strField(Object target, String name) {
        Object v = field(target, name);
        return v == null ? "" : String.valueOf(v);
    }

    private boolean boolField(Object target, String name) {
        Object v = field(target, name);
        return v instanceof Boolean ? (Boolean) v : truthy(v);
    }

    private Object readProp(Object controller, int siid, int piid) throws Exception {
        Method m = controller.getClass().getMethod("getPropertyValue", int.class, int.class);
        return m.invoke(controller, siid, piid);
    }


    private static String fmtTemp(double d) {
        if (Math.abs(d - Math.round(d)) < 0.05) return String.valueOf(Math.round(d));
        return String.format(Locale.US, "%.1f", d);
    }

    private static int asInt(Object v, int def) {
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return (int) Math.round(Double.parseDouble(((String) v).trim())); } catch (Throwable ignored) {}
        }
        return def;
    }

    private static double asDouble(Object v, double def) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try { return Double.parseDouble(((String) v).trim()); } catch (Throwable ignored) {}
        }
        return def;
    }

    private String firstStr(Object target, String... names) {
        for (String n : names) {
            try {
                Object v = field(target, n);
                if (v instanceof String && !((String) v).trim().isEmpty()) return ((String) v).trim();
            } catch (Throwable ignored) {}
        }
        return "";
    }

    /** did -> 房间名：优先走米家原生 XmPluginHostApi.getRoomAll()（RoomStat.dids），仅在其失败时退回 getHomeDeviceList。 */
    private Map<String, String> roomMapFromApi(Object api) {
        Map<String, String> map = new HashMap<>();
        try {
            Object listObj = apiClass().getMethod("getRoomAll").invoke(api);
            if (listObj instanceof List) {
                for (Object r : (List<?>) listObj) {
                    if (r == null) continue;
                    String name = strField(r, "name");
                    Object dids = field(r, "dids");
                    if (dids instanceof List && !name.isEmpty()) {
                        for (Object d : (List<?>) dids) {
                            if (d != null) map.put(String.valueOf(d), name);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (!map.isEmpty()) return map;
        try {
            Method m = apiClass().getMethod("getHomeDeviceList");
            Object raw = m.invoke(api);
            if (raw instanceof String) {
                String js = ((String) raw).trim();
                if (js.startsWith("[") || js.startsWith("{")) {
                    Object parsed = js.startsWith("[") ? new JSONArray(js) : new JSONObject(js);
                    collectRooms(parsed, map);
                }
            }
        } catch (Throwable ignored) {}
        return map;
    }

    private void collectRooms(Object node, Map<String, String> map) {
        try {
            if (node instanceof JSONArray) {
                JSONArray a = (JSONArray) node;
                for (int i = 0; i < a.length(); i++) collectRooms(a.opt(i), map);
            } else if (node instanceof JSONObject) {
                JSONObject o = (JSONObject) node;
                String did = o.optString("did", "");
                if (did.isEmpty()) did = o.optString("deviceId", "");
                if (!did.isEmpty()) {
                    for (String k : new String[]{"roomName", "room_name", "room", "locationName", "roomname"}) {
                        String v = o.optString(k, "");
                        if (!v.isEmpty() && !v.matches("\\d+")) { map.put(did, v); break; }
                    }
                }
                Iterator<String> it = o.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = o.opt(k);
                    if (v instanceof JSONObject || v instanceof JSONArray) collectRooms(v, map);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static class CallResult {
        boolean ok;
        boolean interrupted;
        String error;
        Object value;
    }

    private CallbackHandle callback(ClassLoader cl) throws Exception {
        Class<?> cbClass = Class.forName("com.xiaomi.smarthome.device.api.Callback", false, cl);
        final CountDownLatch latch = new CountDownLatch(1);
        final CallResult result = new CallResult();
        Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{cbClass}, new InvocationHandler() {
            @Override
            public Object invoke(Object p, Method method, Object[] a) {
                String n = method.getName();
                if ("onSuccess".equals(n)) {
                    result.ok = true;
                    result.value = a != null && a.length > 0 ? a[0] : null;
                    latch.countDown();
                } else if ("onFailure".equals(n)) {
                    result.ok = false;
                    result.error = a != null && a.length > 1 ? String.valueOf(a[1]) : "onFailure";
                    latch.countDown();
                }
                return null;
            }
        });
        return new CallbackHandle(proxy, cbClass, latch, result);
    }

    private static class CallbackHandle {
        final Object proxy;
        final Class<?> cbClass;
        final CountDownLatch latch;
        final CallResult result;

        CallbackHandle(Object proxy, Class<?> cbClass, CountDownLatch latch, CallResult result) {
            this.proxy = proxy;
            this.cbClass = cbClass;
            this.latch = latch;
            this.result = result;
        }
    }


    /** on/off 写入：不同设备的开关属性类型可能是 Boolean / Integer 1,0 / String on,off。 */
    private CallResult setSwitchProp(Context ctx, Object controller, int siid, int piid, boolean target) throws Exception {
        Object[] candidates = new Object[]{target, target ? 1 : 0, target ? "on" : "off"};
        CallResult first = null;
        for (int i = 0; i < candidates.length; i++) {
            CallResult cr;
            try {
                cr = setProp(ctx, controller, siid, piid, candidates[i]);
            } catch (Throwable t) {
                cr = new CallResult();
                cr.ok = false;
                cr.error = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            if (cr.ok) return cr;
            if (first == null) first = cr;
            String e = cr.error == null ? "" : cr.error.toLowerCase(Locale.ROOT);
            boolean typeIssue = e.contains("type") || e.contains("invalid") || e.contains("param")
                    || e.contains("format") || e.contains("support") || e.contains("wrong");
            if (!typeIssue) return cr;
        }
        if (first == null) { first = new CallResult(); first.ok = false; first.error = "米家执行失败"; }
        return first;
    }

    private CallResult await(CallbackHandle h, long timeoutMs) {
        try {
            boolean done = h.latch.await(timeoutMs, TimeUnit.MILLISECONDS);
            if (!done) {
                CallResult cr = new CallResult();
                cr.ok = false;
                cr.error = "米家回调超时";
                return cr;
            }
            return h.result;
        } catch (InterruptedException ie) {
            // 等待回调期间被中断：恢复中断标志，返回 interrupted 语义，不继续后续回读/提交。
            Thread.currentThread().interrupt();
            CallResult cr = new CallResult();
            cr.ok = false;
            cr.interrupted = true;
            cr.error = "回调被中断（已取消）";
            return cr;
        } catch (Throwable t) {
            CallResult cr = new CallResult();
            cr.ok = false;
            cr.error = t.toString();
            return cr;
        }
    }

    private CallResult setProp(Context ctx, Object controller, int siid, int piid, Object value) throws Exception {
        CallbackHandle cb = callback(cl);
        Method newProp = null;
        Object param = null;
        for (Method m : controller.getClass().getMethods()) {
            if ("newPropertyParam".equals(m.getName()) && m.getParameterTypes().length == 3) {
                newProp = m;
                break;
            }
        }
        if (newProp == null) {
            CallResult cr = new CallResult();
            cr.ok = false;
            cr.error = "米家 DeviceController 缺少 newPropertyParam";
            return cr;
        }
        param = newProp.invoke(controller, siid, piid, value);
        Method setter = null;
        for (Method m : controller.getClass().getMethods()) {
            if (!"setSpecProperty".equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 3 && pt[0] == Context.class && pt[2] == cb.cbClass) {
                setter = m;
                break;
            }
        }
        if (setter == null) {
            CallResult cr = new CallResult();
            cr.ok = false;
            cr.error = "米家 DeviceController 缺少 setSpecProperty";
            return cr;
        }
        setter.invoke(controller, ctx, param, cb.proxy);
        CallResult cr = await(cb, 1200);
        if (cr.ok) return cr;
        return cr;
    }

    private CallResult doAction(Context ctx, Object controller, int siid, int aiid, List<Object> args) throws Exception {
        CallbackHandle cb = callback(cl);
        Method newAct = null;
        for (Method m : controller.getClass().getMethods()) {
            if ("newActionParam".equals(m.getName()) && m.getParameterTypes().length == 3) {
                newAct = m;
                break;
            }
        }
        if (newAct == null) {
            CallResult cr = new CallResult();
            cr.ok = false;
            cr.error = "米家 DeviceController 缺少 newActionParam";
            return cr;
        }
        Object param = newAct.invoke(controller, siid, aiid, args);
        Method act = null;
        for (Method m : controller.getClass().getMethods()) {
            if (!"doAction".equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 3 && pt[0] == Context.class && pt[2] == cb.cbClass) {
                act = m;
                break;
            }
        }
        if (act == null) {
            CallResult cr = new CallResult();
            cr.ok = false;
            cr.error = "米家 DeviceController 缺少 doAction";
            return cr;
        }
        act.invoke(controller, ctx, param, cb.proxy);
        return await(cb, 1200);
    }

    private CallResult callMethod(Object api, String did, String method, JSONArray params) throws Exception {
        CallbackHandle cb = callback(cl);
        Class<?> apiCls = api.getClass();
        Method target = null;
        for (Method m : apiCls.getMethods()) {
            if (!"callMethod".equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length >= 5 && pt[0] == String.class && pt[1] == String.class
                    && (pt[2] == JSONArray.class || pt[2] == JSONObject.class)
                    && pt[3] == cb.cbClass) {
                target = m;
                break;
            }
        }
        if (target == null) {
            CallResult cr = new CallResult();
            cr.ok = false;
            cr.error = "米家 XmPluginHostApi 缺少 callMethod";
            return cr;
        }
        Object[] invokeArgs = new Object[target.getParameterCount()];
        invokeArgs[0] = did;
        invokeArgs[1] = method;
        if (target.getParameterTypes()[2] == JSONObject.class) {
            JSONObject o = new JSONObject();
            o.put("params", params);
            invokeArgs[2] = o;
        } else {
            invokeArgs[2] = params;
        }
        invokeArgs[3] = cb.proxy;
        if (target.getParameterCount() > 4) {
            Class<?> parserCls = target.getParameterTypes()[4];
            invokeArgs[4] = parserProxy(parserCls);
        }
        target.invoke(api, invokeArgs);
        return await(cb, 1200);
    }

    private Object parserProxy(Class<?> parserCls) {
        try {
            return Proxy.newProxyInstance(cl, new Class<?>[]{parserCls}, (p, method, a) -> {
                if ("parse".equals(method.getName()) && a != null && a.length > 0 && a[0] != null) {
                    String s = String.valueOf(a[0]).trim();
                    try {
                        if (s.startsWith("{")) return new JSONObject(s);
                        if (s.startsWith("[")) return new JSONArray(s);
                    } catch (Throwable ignored) {
                    }
                    return s;
                }
                return null;
            });
        } catch (Throwable t) {
            return null;
        }
    }

// ================= 小爱音箱统一原生入口（走 DeviceController 能力树，不区分型号） =================

    /**
     * 小爱音箱：统一经米家原生控制器 DeviceController 执行，不区分型号。
     * 点歌/播控/播报走能力树里的 execute-text-directive（执行文本指令）/ play-text（播放指定文字）动作，
     * 由米家原生控制器把自然语言指令交给小爱执行它自己的点歌/播放流程；音量走 volume 属性。
     */
    private JSONObject speaker(Context ctx, JSONObject args) throws Exception {
        JSONObject out = new JSONObject();
        out.put("channel", "mihome");
        String did = didFromArgs(args);
        String action = args.optString("action", "").trim().toLowerCase(Locale.ROOT);
        if (action.isEmpty()) throw new Exception("missing action");
        Object api = hostApi();
        if (api == null) throw new Exception("XmPluginHostApi 尚未初始化");
        Object controller = getSpecController(api, did);
        if (controller == null) {
            out.put("ok", false);
            out.put("action", action);
            out.put("error", "米家原生 DeviceController 不可用（控制器未就绪）");
            return out;
        }
        if ("set_volume".equals(action) || "volume".equals(action)) {
            PropRef vol = findPropByNameType(controller, "volume");
            if (vol == null) {
                out.put("ok", false);
                out.put("action", "set_volume");
                out.put("error", "设备能力树没有 volume 属性");
                return out;
            }
            int v = args.has("volume") ? args.optInt("volume", args.optInt("value", -1)) : args.optInt("value", -1);
            if (v < 0 || v > 100) throw new Exception("set_volume 需要 0-100 的 volume/value");
            CallResult cr = setProp(ctx, controller, vol.siid, vol.piid, coerceValue(vol, v));
            return finishWithReadback(ctx, out, cr, "set_volume", v, controller, vol, 0);
        }
        String text;
        if ("play_song".equals(action) || "play_music".equals(action)) {
            String q = args.optString("query", args.optString("text", args.optString("name", ""))).trim();
            if (q.isEmpty()) throw new Exception("play_song 缺少 query（歌名/关键词）");
            text = "播放歌曲 " + q;
        } else if ("tts".equals(action) || "speak".equals(action)) {
            text = args.optString("text", args.optString("query", "")).trim();
            if (text.isEmpty()) throw new Exception("tts 缺少 text");
        } else if ("play".equals(action)) {
            text = "播放";
        } else if ("pause".equals(action)) {
            text = "暂停播放";
        } else if ("stop".equals(action)) {
            text = "停止播放";
        } else if ("next".equals(action)) {
            text = "下一首";
        } else if ("prev".equals(action) || "previous".equals(action)) {
            text = "上一首";
        } else if ("toggle".equals(action)) {
            text = "切换播放和暂停";
        } else {
            out.put("ok", false);
            out.put("error", "不支持的小爱音箱 action: " + action);
            return out;
        }
        // 1) 播报优先 play-text；2) play/pause/next/prev 优先同名动作；3) 其余统一走 execute-text-directive（小爱语音指令）。
        ActionRef ar = null;
        List<Object> params = new ArrayList<>();
        boolean directive = false;
        if ("tts".equals(action) || "speak".equals(action)) {
            ar = findActionByNameType(controller, "play-text");
            if (ar != null) params.add(text);
        }
        if (ar == null && ("play".equals(action) || "pause".equals(action) || "next".equals(action)
                || "prev".equals(action) || "previous".equals(action))) {
            String direct = ("prev".equals(action) || "previous".equals(action)) ? "previous" : action;
            ar = findActionByNameType(controller, direct);
        }
        if (ar == null) {
            ar = findActionByNameType(controller, "execute-text-directive");
            if (ar != null) {
                directive = true;
                params.add(text);
                params.add(Boolean.FALSE);
            }
        }
        if (ar == null) {
            ar = findActionByNameType(controller, "play-text");
            if (ar != null) { params.clear(); params.add(text); }
        }
        if (ar == null) {
            out.put("ok", false);
            out.put("action", action);
            out.put("error", "设备能力树未提供文本指令/播放控制动作");
            return out;
        }
        CallResult cr = doAction(ctx, controller, ar.siid, ar.aiid, params);
        if (!cr.ok && directive) {
            // 第二参数 silent-execution 的类型因能力树声明而异，失败时按整数再试一次（仍走同一原生动作）。
            List<Object> alt = new ArrayList<>();
            alt.add(text);
            alt.add(0);
            CallResult cr2 = doAction(ctx, controller, ar.siid, ar.aiid, alt);
            if (cr2.ok) cr = cr2;
        }
        out.put("ok", cr.ok);
        out.put("action", action);
        out.put("dispatched", cr.ok);
        out.put("confirmed", false);
        out.put("status", cr.ok ? "dispatched" : "failed");
        if (cr.ok) {
            out.put("api", "DeviceController.doAction");
            out.put("verified", false);
            out.put("siid", ar.siid);
            out.put("aiid", ar.aiid);
            out.put("instruction", text);
            if ("play_song".equals(action)) out.put("message", "已通过小爱原生控制器点歌: " + text);
            // play/pause/stop/play_song 的最终效果可用原生 playing-state 属性回读确认（不依赖型号）。
            int expectState = -1;
            if ("play".equals(action) || "play_song".equals(action) || "play_music".equals(action)) expectState = 1;
            else if ("pause".equals(action)) expectState = 2;
            else if ("stop".equals(action)) expectState = 0;
            if (expectState >= 0) {
                PropRef ps = findPropByNameType(controller, "playing-state");
                if (ps != null) {
                    ReadbackPoller.Outcome rb = readback(ctx, controller, ps.siid, ps.piid, expectState, 0, 2500);
                    JSONObject diag = new JSONObject();
                    diag.put("expect", String.valueOf(expectState));
                    diag.put("actual", rb.actualText);
                    diag.put("readable", rb.readable);
                    diag.put("matched", rb.matched);
                    diag.put("verified", rb.verified());
                    diag.put("elapsed_ms", rb.elapsedMs);
                    diag.put("attempts", rb.attempts);
                    diag.put("raw", rb.raw);
                    out.put("readback", diag);
                    if (rb.verified()) {
                        out.put("confirmed", true);
                        out.put("verified", true);
                        out.put("status", "confirmed");
                        String prevMsg = out.optString("message", "");
                        String okMsg = "已确认播放状态: " + playingStateText(expectState);
                        out.put("message", prevMsg.isEmpty() ? okMsg : prevMsg + "；" + okMsg);
                    }
                }
            }
        } else {
            out.put("error", cr.error == null ? "小爱音箱执行失败" : cr.error);
        }
        return out;
    }
}
