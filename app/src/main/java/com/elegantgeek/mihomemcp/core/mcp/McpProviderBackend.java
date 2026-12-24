package com.elegantgeek.mihomemcp.core.mcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import com.elegantgeek.mihomemcp.core.DeviceController;
import com.elegantgeek.mihomemcp.core.DeviceState;
import com.elegantgeek.mihomemcp.core.DeviceStore;
import com.elegantgeek.mihomemcp.core.MiDevice;
import com.elegantgeek.mihomemcp.core.MiHomeRelay;
import com.elegantgeek.mihomemcp.core.RelayErrorPolicy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模块进程内 MCP 后端实现（Android 侧）。
 * 设备列表/状态/控制全部走米家 App 进程内的中继（MiHomeRelay → MiHomeBackendHook → XmPluginHostApi/DeviceController），
 * 不访问云 API、不做局域网直连。所有设备默认可用（无「导入」门槛）。
 */
public class McpProviderBackend implements McpBackend {

    private static final Object SYNC_LOCK = new Object();
    private static JSONArray sRelayDevicesCache;
    private static long sLastRelayTry = 0L;
    private static long sLastRelayOk = 0L;
    private static String sLastListError = "";

    private final Context ctx;
    private final DeviceStore store;

    public McpProviderBackend(Context ctx) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext();
        this.store = new DeviceStore(this.ctx);
    }

    // ---------------- 设备同步（中继 → DeviceStore） ----------------

    private JSONArray loadDevices(boolean force) {
        Context app = ctx;
        SharedPreferences sp = app.getSharedPreferences("relay_cache", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        synchronized (SYNC_LOCK) {
            if (sRelayDevicesCache == null) {
                try {
                    sRelayDevicesCache = new JSONArray(sp.getString("devices", "[]"));
                } catch (Throwable t) {
                    sRelayDevicesCache = new JSONArray();
                }
            }
            boolean empty = sRelayDevicesCache.length() == 0;
            if (!force && sLastRelayTry > 0 && now - sLastRelayTry < 2000) {
                return sRelayDevicesCache;
            }
            if (!force && sLastRelayTry > 0 && !empty && now - sLastRelayTry < 2000) {
                return sRelayDevicesCache;
            }
            sLastRelayTry = now;
            try {
                JSONObject r = MiHomeRelay.list(app);
                if (r.optBoolean("ok", false)) {
                    JSONArray arr = r.optJSONArray("devices");
                    sLastListError = "";
                    sLastRelayOk = now;
                    if (arr != null) {
                        sRelayDevicesCache = arr;
                        sp.edit().putString("devices", arr.toString()).putLong("ts", now).apply();
                        syncStore(arr);
                        return arr;
                    }
                } else {
                    sLastListError = r.optString("error", "unknown");
                }
            } catch (Throwable t) {
                sLastListError = String.valueOf(t);
            }
            return sRelayDevicesCache == null ? new JSONArray() : sRelayDevicesCache;
        }
    }

    private void syncStore(JSONArray arr) {
        try {
            for (int i = 0; i < arr.length(); i++) {
                MiDevice d = relayToDevice(arr.optJSONObject(i));
                if (d == null) continue;
                MiDevice old = store.get(d.id);
                if (old != null) {
                    d.favorite = old.favorite;
                    d.aliases = old.aliases;
                    if ((d.room == null || d.room.isEmpty()) && old.room != null) d.room = old.room;
                    if ("unknown".equals(d.kind) && old.kind != null && !"unknown".equals(old.kind)) d.kind = old.kind;
                }
                d.imported = true;
                store.upsert(d);
            }
        } catch (Throwable ignored) {
        }
    }

    private static MiDevice relayToDevice(JSONObject rd) {
        if (rd == null) return null;
        try {
            JSONObject jo = new JSONObject();
            String did = rd.optString("id", rd.optString("did", ""));
            if (did.isEmpty()) return null;
            jo.put("id", did);
            jo.put("did", rd.optLong("did", 0));
            String nm = rd.optString("name", "");
            String model = rd.optString("model", "");
            jo.put("name", nm);
            jo.put("model", model);
            jo.put("mac", rd.optString("mac", ""));
            jo.put("room", rd.optString("room", ""));
            jo.put("kind", MiDevice.inferKind(model, nm));
            jo.put("hasCloud", true);
            jo.put("cloudOnline", rd.optBoolean("online", false));
            jo.put("imported", true);
            MiDevice d = MiDevice.fromJson(jo);
            if (d != null) {
                d.hasCloud = true;
                d.cloudOnline = rd.optBoolean("online", false);
                d.imported = true;
                if (d.did == 0) {
                    try { d.did = Long.parseLong(did); } catch (Throwable ignored) {}
                }
            }
            return d;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private MiDevice resolveDevice(String id, boolean forceSync) {
        if (id == null || id.isEmpty()) return null;
        MiDevice d = store.get(id);
        if (d != null) return d;
        loadDevices(forceSync);
        d = store.get(id);
        if (d != null) return d;
        // 允许直接用设备名称/别名定位（如“示例房间A的电视”传“示例房间A电视”或“电视”），唯一命中才采用。
        String key = id.trim().toLowerCase(java.util.Locale.ROOT);
        MiDevice hit = null;
        int count = 0;
        for (MiDevice cand : store.list()) {
            if (cand == null) continue;
            String nm = cand.displayName() == null ? "" : cand.displayName().trim().toLowerCase(java.util.Locale.ROOT);
            String raw = cand.name == null ? "" : cand.name.trim().toLowerCase(java.util.Locale.ROOT);
            boolean match = key.equals(nm) || key.equals(raw)
                    || (cand.aliases != null && cand.aliases.contains(id.trim()));
            if (!match && cand.room != null && !cand.room.isEmpty()) {
                String combined = (cand.room + nm).toLowerCase(java.util.Locale.ROOT);
                String combined2 = (cand.room + raw).toLowerCase(java.util.Locale.ROOT);
                match = key.equals(combined) || key.equals(combined2);
            }
            if (match) { hit = cand; count++; }
        }
        return count == 1 ? hit : null;
    }

    /** 设备原生能力树：中继 caps → DeviceController.getServices() 的属性/动作清单。 */
    @Override
    public Map<String, Object> capabilities(String id) throws McpException {
        MiDevice d = resolveDevice(id, true);
        if (d == null) throw new McpException(McpException.CODE_DEVICE_NOT_FOUND, "设备不存在: " + id);
        JSONObject a = new JSONObject();
        try {
            a.put("device", d.toJson());
            a.put("did", d.id);
        } catch (Throwable ignored) {}
        JSONObject r = MiHomeRelay.caps(ctx, a);
        if (!r.optBoolean("ok", false)) {
            throw new McpException(McpException.CODE_BACKEND_FAILED, r.optString("error", "读取设备原生能力树失败"));
        }
        Object parsed = MiniJson.parse(r.toString());
        if (parsed instanceof Map) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) parsed;
            return m;
        }
        return new java.util.LinkedHashMap<>();
    }

    @Override
    public Map<String, Object> properties(String id, Map<String, Object> args) throws McpException {
        MiDevice d = resolveDevice(id, true);
        if (d == null) throw new McpException(McpException.CODE_DEVICE_NOT_FOUND, "设备不存在: " + id);
        JSONObject a = new JSONObject();
        try {
            a.put("device", d.toJson());
            a.put("did", d.id);
            if (args != null) {
                Object names = args.get("names");
                if (names instanceof List) {
                    JSONArray arr = new JSONArray();
                    for (Object o : (List<?>) names) if (o != null) arr.put(String.valueOf(o));
                    if (arr.length() > 0) a.put("names", arr);
                } else if (names != null && !String.valueOf(names).trim().isEmpty()) {
                    a.put("names", String.valueOf(names));
                }
                if (args.get("siid") != null) a.put("siid", toInt(args.get("siid")));
                if (args.get("piid") != null) a.put("piid", toInt(args.get("piid")));
                if (Boolean.TRUE.equals(args.get("includeSensitive"))) a.put("includeSensitive", true);
            }
        } catch (Throwable ignored) {}
        JSONObject r = MiHomeRelay.properties(ctx, a);
        if (!r.optBoolean("ok", false)) {
            throw new McpException(McpException.CODE_BACKEND_FAILED,
                    r.optString("error", "读取设备属性失败"));
        }
        Object parsed = MiniJson.parse(r.toString());
        if (parsed instanceof Map) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) parsed;
            return m;
        }
        return new java.util.LinkedHashMap<>();
    }

    /** 小爱音箱统一原生控制器（米家内嵌小爱能力）：play_song/play/pause/stop/next/prev/toggle/set_volume/tts。 */
    @Override
    public McpControlResult speaker(String id, String action, Map<String, Object> args) throws McpException {
        MiDevice d = resolveDevice(id, true);
        if (d == null) throw new McpException(McpException.CODE_DEVICE_NOT_FOUND, "设备不存在: " + id);
        JSONObject a = new JSONObject();
        try {
            a.put("device", d.toJson());
            a.put("did", d.id);
            a.put("action", action == null ? "" : action);
            if (args != null) {
                for (String k : new String[]{"query", "text", "volume"}) {
                    if (args.containsKey(k) && args.get(k) != null) a.put(k, args.get(k));
                }
                if (args.containsKey("value") && args.get("value") != null) a.put("value", args.get("value"));
            }
        } catch (Throwable ignored) {}
        JSONObject r = MiHomeRelay.speaker(ctx, a);
        McpControlResult out = mapResult(r, d, action == null ? "speaker" : action);
        if (out.ok) {
            String msg = r.optString("message", "");
            if (!msg.isEmpty()) out.reply = msg;
            if (r.has("song")) out.extra.put("song", r.optString("song", ""));
            if (r.has("artist")) out.extra.put("artist", r.optString("artist", ""));
            if (r.has("deviceId")) out.extra.put("deviceId", r.optString("deviceId", ""));
            if (r.has("value")) out.extra.put("value", r.opt("value"));
        }
        return out;
    }

    private McpDeviceView view(MiDevice d, DeviceState st) {
        McpDeviceView v = new McpDeviceView();
        v.id = d.id;
        v.name = d.displayName();
        v.room = d.room == null ? "" : d.room;
        v.model = d.model == null ? "" : d.model;
        v.kind = d.kind == null ? "unknown" : d.kind;
        v.favorite = d.favorite;
        v.imported = true;
        v.isSensor = "sensor".equals(d.kind);
        // 在线状态以米家设备列表的 isOnline 为准；状态缓存只提供属性读数。
        v.online = d.cloudOnline;
        if (!d.cloudOnline) {
            v.on = false;
            v.summary = "离线";
        } else if (st != null && st.onlineKnown) {
            v.on = st.onKnown && st.on;
            v.stateKnown = st.stateKnown;
            v.summary = (st.summary == null || st.summary.isEmpty())
                    ? (st.stateKnown ? st.brief() : "在线 · 状态未获取")
                    : st.summary;
            v.brightness = st.brightness;
            v.colorTemp = st.colorTemp;
            v.targetTemp = st.targetTemp;
            v.mode = st.mode;
        } else {
            v.on = false;
            v.summary = "在线 · 待刷新";
        }
        return v;
    }

    private static McpStateView stateView(DeviceState st) {
        McpStateView s = new McpStateView();
        if (st == null) return s;
        s.online = st.online;
        s.onlineKnown = st.onlineKnown;
        s.on = st.on;
        s.onKnown = st.onKnown;
        s.stateKnown = st.stateKnown;
        s.brightness = st.brightness;
        s.colorTemp = st.colorTemp;
        s.targetTemp = st.targetTemp;
        s.mode = st.mode;
        s.playingState = st.playingState;
        s.playingStateName = st.playingStateText();
        s.volume = st.volume;
        s.mute = st.mute;
        s.muteKnown = st.muteKnown;
        if (st.extra != null) {
            Object parsed = MiniJson.parse(st.extra.toString());
            Map<String, Object> em = MiniJson.asMap(parsed);
            if (em != null) s.extra.putAll(em);
        }
        s.summary = st.summary == null ? "" : st.summary;
        s.error = st.error == null ? "" : st.error;
        s.stale = st.stale;
        s.source = st.source == null ? "" : st.source;
        s.ts = st.ts;
        return s;
    }

    // ---------------- McpBackend ----------------

    @Override
    public List<McpDeviceView> listDevices(String scope, String room) throws McpException {
        loadDevices(false);
        List<McpDeviceView> out = new ArrayList<>();
        for (MiDevice d : store.list()) {
            if (room != null && !room.isEmpty() && !room.equals(d.room)) continue;
            out.add(view(d, store.getState(d.id)));
        }
        return out;
    }

    @Override
    public McpStateView getState(String id) throws McpException {
        MiDevice d = resolveDevice(id, true);
        if (d == null) throw new McpException(McpException.CODE_DEVICE_NOT_FOUND, "设备不存在: " + id);
        DeviceState st;
        try {
            st = new DeviceController(ctx).refresh(d);
        } catch (Throwable t) {
            st = store.getState(id);
        }
        return stateView(st);
    }

    @Override
    public McpControlResult control(String id, String action, Map<String, Object> args) throws McpException {
        MiDevice d = resolveDevice(id, true);
        if (d == null) throw new McpException(McpException.CODE_DEVICE_NOT_FOUND, "设备不存在: " + id);
        Bundle ex = new Bundle();
        ex.putString("action", action);
        ex.putString("source", "mcp");
        if (args != null) {
            if (args.containsKey("value") && args.get("value") != null) {
                Object v = args.get("value");
                if (v instanceof Boolean) ex.putBoolean("value", (Boolean) v);
                else if (v instanceof Number) ex.putDouble("value", ((Number) v).doubleValue());
                else ex.putString("value", String.valueOf(v));
            }
            if (args.containsKey("delta")) ex.putInt("delta", toInt(args.get("delta")));
            if (args.containsKey("mode") && args.get("mode") != null) {
                Object mv = args.get("mode");
                if (mv instanceof Number) ex.putInt("mode", ((Number) mv).intValue());
                else ex.putString("modeStr", String.valueOf(mv));
            }
            if (args.containsKey("siid")) ex.putInt("siid", toInt(args.get("siid")));
            if (args.containsKey("piid")) ex.putInt("piid", toInt(args.get("piid")));
            if (args.containsKey("aiid")) ex.putInt("aiid", toInt(args.get("aiid")));
            Object rawArgs = args.get("args");
            if (rawArgs != null) ex.putString("args", MiniJson.write(rawArgs));
            for (String k : new String[]{"name", "nameType", "query", "text"}) {
                if (args.containsKey(k) && args.get(k) != null) ex.putString(k, String.valueOf(args.get(k)));
            }
            if (args.containsKey("volume") && args.get("volume") != null) ex.putInt("volume", toInt(args.get("volume")));
        }
        JSONObject r = new DeviceController(ctx).control(d, action, ex);
        return mapResult(r, d, action);
    }

    @Override
    public List<String> listRooms() {
        // 优先走米家原生 XmPluginHostApi.getRoomAll()，失败才退回本地设备缓存聚合。
        List<String> nativeRooms = new ArrayList<>();
        try {
            JSONObject r = MiHomeRelay.rooms(ctx);
            JSONArray arr = r.optJSONArray("rooms");
            if (r.optBoolean("ok", false) && arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    String name = o == null ? "" : o.optString("name", "");
                    if (!name.isEmpty() && !nativeRooms.contains(name)) nativeRooms.add(name);
                }
            }
        } catch (Throwable ignored) {}
        if (!nativeRooms.isEmpty()) return nativeRooms;
        loadDevices(false);
        Set<String> rooms = new LinkedHashSet<>();
        for (MiDevice d : store.list()) {
            if (d.room != null && !d.room.isEmpty()) rooms.add(d.room);
        }
        return new ArrayList<>(rooms);
    }

    @Override
    public List<McpSceneView> listScenes() throws McpException {
        throw new McpException(McpException.CODE_CAPABILITY_UNSUPPORTED,
                "米家本地场景入口尚未接入，暂不支持场景列表（可改用 control_device 直接控制设备）");
    }

    @Override
    public McpControlResult runScene(String idOrName) throws McpException {
        McpControlResult r = new McpControlResult();
        r.unsupported = true;
        r.action = "run_scene";
        r.error = "米家本地场景入口尚未接入，暂不支持执行场景";
        return r;
    }

    @Override
    public McpControlResult refreshDevices() {
        McpControlResult r = new McpControlResult();
        loadDevices(true);
        List<MiDevice> all = store.list();
        int total = all.size();
        AtomicInteger online = new AtomicInteger(0);
        AtomicInteger done = new AtomicInteger(0);
        AtomicInteger failed = new AtomicInteger(0);
        java.util.concurrent.atomic.AtomicReference<String> firstError = new java.util.concurrent.atomic.AtomicReference<>("");
        int threads = Math.min(6, Math.max(1, total));
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(total);
        for (MiDevice d : all) {
            pool.execute(() -> {
                try {
                    DeviceState st = new DeviceController(ctx).refresh(d);
                    boolean bad = st == null || st.stale || (st.error != null && !st.error.isEmpty());
                    if (bad) {
                        failed.incrementAndGet();
                        String err = st == null ? "空状态" : (st.error == null || st.error.isEmpty() ? "状态已过期" : st.error);
                        firstError.compareAndSet("", err);
                    } else if (st.online) {
                        online.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failed.incrementAndGet();
                    firstError.compareAndSet("", t.getMessage() == null ? t.toString() : t.getMessage());
                } finally {
                    done.incrementAndGet();
                    latch.countDown();
                }
            });
        }
        boolean finished = false;
        try {
            finished = latch.await(25, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            r.interrupted = true;
        } finally {
            pool.shutdownNow();
        }
        r.action = "refresh";
        int doneCount = done.get();
        int taskFailed = failed.get();
        int unfinished = Math.max(0, total - doneCount);
        int failedCount = taskFailed + unfinished;
        int okCount = Math.max(0, doneCount - taskFailed);
        if (unfinished > 0) {
            firstError.compareAndSet("", finished ? "未完成" : "刷新超时");
            r.extra.put("timedOut", !finished);
            r.extra.put("unfinished", unfinished);
        }
        boolean partial = failedCount > 0 && okCount > 0;
        r.ok = total > 0 && (failedCount == 0 || partial);
        if (r.interrupted) {
            r.ok = false;
            r.error = "刷新被中断（已完成 " + doneCount + "/" + total + "）";
        } else if (total == 0) {
            r.error = "没有可刷新的设备";
        } else if (failedCount == total) {
            r.ok = false;
            r.error = "刷新失败 " + failedCount + "/" + total + " 台：" + firstError.get();
        } else if (partial) {
            r.extra.put("partial", true);
            r.extra.put("warning", failedCount + " 台失败：" + firstError.get());
        }
        r.reply = "刷新完成 " + doneCount + "/" + total + "，成功 " + okCount
                + "，失败 " + failedCount + "，在线 " + online.get()
                + (unfinished > 0 ? "（其中 " + unfinished + " 台未完成）" : "")
                + (partial ? "（部分设备失败：" + firstError.get() + "）" : "");
        r.extra.put("total", total);
        r.extra.put("refreshed", doneCount);
        r.extra.put("succeeded", okCount);
        r.extra.put("failed", failedCount);
        r.extra.put("online", online.get());
        return r;
    }

    @Override
    public List<McpSensorView> listSensors(String room) {
        loadDevices(false);
        List<McpSensorView> out = new ArrayList<>();
        for (MiDevice d : store.list()) {
            if (!"sensor".equals(d.kind)) continue;
            if (room != null && !room.isEmpty() && !room.equals(d.room)) continue;
            DeviceState st = store.getState(d.id);
            McpSensorView s = new McpSensorView();
            s.id = d.id;
            s.name = d.displayName();
            s.room = d.room == null ? "" : d.room;
            s.online = d.cloudOnline;
            s.summary = d.cloudOnline ? (st.summary == null ? "在线" : st.summary) : "离线";
            if (d.cloudOnline && st.extra != null) {
                s.humidity = st.extra.optDouble("humidity", -1);
                s.temperature = st.extra.optDouble("temperature", -1);
                s.battery = st.extra.optInt("battery", -1);
            }
            out.add(s);
        }
        return out;
    }

    // ---------------- 结果映射 ----------------

    private McpControlResult mapResult(JSONObject r, MiDevice d, String action) {
        McpControlResult out = new McpControlResult();
        if (r == null) {
            out.error = "米家中继无返回";
            return out;
        }
        out.ok = r.optBoolean("ok", false);
        out.verified = r.optBoolean("verified", false);
        out.dispatched = r.optBoolean("dispatched", out.ok);
        out.confirmed = r.optBoolean("confirmed", out.verified);
        out.status = r.optString("status", out.confirmed ? "confirmed" : (out.dispatched ? "dispatched" : "failed"));
        out.skipped = r.optString("skipped", "");
        out.busy = r.optBoolean("busy", false);
        out.interrupted = RelayErrorPolicy.isInterrupted(r.optBoolean("interrupted"), r.optBoolean("cancelled"));
        out.error = r.optString("error", "");
        out.action = action;
        // 诊断信息透传（便于调用方/日志区分动作路径、属性回退与回读耗时）
        String apiUsed = r.optString("api", "");
        out.api = apiUsed;
        if (!apiUsed.isEmpty()) out.extra.put("api", apiUsed);
        String pairing = r.optString("pairing", "");
        if (!pairing.isEmpty()) out.extra.put("pairing", pairing);
        String fallback = r.optString("fallback", "");
        if (!fallback.isEmpty()) out.extra.put("fallback", fallback);
        String fallbackError = r.optString("fallbackError", "");
        if (!fallbackError.isEmpty()) out.extra.put("fallbackError", fallbackError);
        if (r.has("siid")) out.extra.put("siid", r.optInt("siid", -1));
        if (r.has("piid")) out.extra.put("piid", r.optInt("piid", -1));
        if (r.has("actionSiid")) out.extra.put("actionSiid", r.optInt("actionSiid", -1));
        if (r.has("actionAiid")) out.extra.put("actionAiid", r.optInt("actionAiid", -1));
        String nameType = r.optString("nameType", "");
        if (!nameType.isEmpty()) out.extra.put("nameType", nameType);
        JSONObject rbDiag = r.optJSONObject("readback");
        if (rbDiag != null) {
            out.readback.put("expect", rbDiag.optString("expect", ""));
            out.readback.put("actual", rbDiag.optString("actual", ""));
            out.readback.put("readable", rbDiag.optBoolean("readable", false));
            out.readback.put("matched", rbDiag.optBoolean("matched", false));
            out.readback.put("verified", rbDiag.optBoolean("verified", false));
            out.readback.put("elapsed_ms", rbDiag.optLong("elapsed_ms", 0));
            out.readback.put("attempts", rbDiag.optInt("attempts", 0));
            out.readback.put("raw", rbDiag.optString("raw", ""));
            out.extra.put("readback_readable", rbDiag.optBoolean("readable", false));
            out.extra.put("readback_matched", rbDiag.optBoolean("matched", false));
            out.extra.put("readback_verified", rbDiag.optBoolean("verified", false));
            out.extra.put("readback_elapsed_ms", rbDiag.optLong("elapsed_ms", 0));
            out.extra.put("readback_attempts", rbDiag.optInt("attempts", 0));
            out.extra.put("readback_actual", rbDiag.optString("actual", ""));
            out.extra.put("readback_raw", rbDiag.optString("raw", ""));
        }
        JSONObject stateJson = r.optJSONObject("state");
        if (stateJson != null) out.state = stateView(DeviceState.fromJson(stateJson));
        if (out.ok) {
            String rpl = r.optString("reply", "");
            if (rpl.isEmpty()) {
                String prefix = out.confirmed ? "已确认" : (out.dispatched ? "已下发（尚未确认）" : "已执行");
                rpl = prefix + " " + action + " " + d.displayName();
            }
            out.reply = rpl;
        } else if (out.dispatched && !out.busy && !out.interrupted && !out.unsupported) {
            String rpl = r.optString("reply", "");
            if (rpl.isEmpty()) rpl = "已下发但未确认 " + action + " " + d.displayName();
            out.reply = rpl;
        }
        return out;
    }

    private static int toInt(Object v) {
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return 0; }
    }

    private static double toDouble(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return 0; }
    }
}