package com.elegantgeek.mihomemcp.core;

import android.content.Context;
import android.os.Bundle;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * v3.0.0 米家中继控制：refresh/control 不再访问小米云 API，也不再直连局域网，
 * 统一交给米家 App 进程内的 XmPluginHostApi / DeviceController 执行。
 */
public class DeviceController {

    private final DeviceStore store;
    private final Context ctx;

    public DeviceController(Context ctx) {
        this.ctx = ctx == null ? null : ctx.getApplicationContext();
        this.store = new DeviceStore(ctx);
    }

    public DeviceStore store() {
        return store;
    }

    private void appendLog(String line) {
        try { store.appendLogs(LogSanitizer.stampBlock(line, System.currentTimeMillis())); } catch (Throwable ignored) {}
    }

    public DeviceState refresh(MiDevice d) {
        if (d == null) return new DeviceState();
        DeviceState old = store.getState(d.id);
        DeviceState st = new DeviceState();
        st.ts = System.currentTimeMillis();
        try {
            JSONObject r = MiHomeRelay.state(ctx, d);
            if (r.optBoolean("ok", false)) {
                JSONObject sj = r.optJSONObject("state");
                if (sj != null) st = DeviceState.fromJson(sj);
                if (r.has("online")) st.online = r.optBoolean("online", st.online);
                if (r.has("onlineKnown")) st.onlineKnown = r.optBoolean("onlineKnown", st.onlineKnown);
                if (r.has("on")) st.on = r.optBoolean("on", st.on);
                if (r.has("onKnown")) st.onKnown = r.optBoolean("onKnown", st.onKnown);
                if (r.has("stateKnown")) st.stateKnown = r.optBoolean("stateKnown", st.stateKnown);
                st.ts = System.currentTimeMillis();
                st.error = r.optString("error", "");
                st.stale = r.optBoolean("stale", sj != null && sj.optBoolean("stale", false));
                String src = r.optString("source", "");
                st.source = src.isEmpty() ? (st.stateKnown ? "live" : "device_list") : src;
                if (st.onlineKnown || st.stateKnown) st.lastOkTs = st.ts;
                if (st.summary == null || st.summary.isEmpty()) st.summary = st.brief();
                store.putState(d.id, st);
                appendLog("[mihome] 刷新 " + d.displayName() + " 走 mihome OK online=" + st.online
                        + " stateKnown=" + st.stateKnown + " onKnown=" + st.onKnown);
                return st;
            }
            // 中断/取消：不动旧缓存的在线/开关/亮度等字段，不标离线、不覆盖；只记取消日志。
            if (RelayErrorPolicy.isInterrupted(r.optBoolean("interrupted"), r.optBoolean("cancelled"))) {
                DeviceState keep = hasCache(old) ? old : new DeviceState();
                keep.error = "已取消（线程中断）";
                keep.stale = true;
                keep.source = "cache";
                keep.summary = keep.brief();
                store.putState(d.id, keep);
                appendLog("[mihome] 刷新 " + d.displayName() + " 已取消(线程中断)");
                return keep;
            }
            // 失败/超时：保留旧缓存的在线/开关/亮度等字段，不用空状态覆盖成离线；
            // 只更新 error 与 stale/source 标记，lastOkTs 沿用旧值。
            DeviceState keep = hasCache(old) ? old : new DeviceState();
            keep.online = d.cloudOnline;
            keep.onlineKnown = true;
            keep.error = r.optString("error", "米家中继失败");
            keep.stale = true;
            keep.source = "cache";
            keep.summary = keep.brief();
            store.putState(d.id, keep);
            appendLog("[mihome] 刷新 " + d.displayName() + " 失败: " + keep.error);
            return keep;
        } catch (Throwable t) {
            if (t instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                DeviceState keep = hasCache(old) ? old : new DeviceState();
                keep.error = "已取消（线程中断）";
                keep.stale = true;
                keep.source = "cache";
                keep.summary = keep.brief();
                store.putState(d.id, keep);
                appendLog("[mihome] 刷新 " + d.displayName() + " 已取消(线程中断)");
                return keep;
            }
            DeviceState keep = hasCache(old) ? old : new DeviceState();
            keep.online = d.cloudOnline;
            keep.onlineKnown = true;
            keep.error = t.getMessage() == null ? t.toString() : t.getMessage();
            keep.stale = true;
            keep.source = "cache";
            keep.summary = keep.brief();
            store.putState(d.id, keep);
            appendLog("[mihome] 刷新 " + d.displayName() + " 异常: " + keep.error);
            return keep;
        }
    }

    /** 旧缓存是否带有效字段（避免把全默认空状态当缓存保留）。 */
    private static boolean hasCache(DeviceState s) {
        return s != null && (s.online || s.on || s.brightness >= 0 || s.colorTemp >= 0
                || s.targetTemp >= 0 || s.mode >= 0 || s.lastOkTs > 0);
    }

    /** 回读实际值优先：readback.actual → 回包 value → 旧值。 */
    private static int actualInt(JSONObject rb, JSONObject r, int fallback) {
        try {
            Object a = rb == null ? null : rb.opt("actual");
            if (a instanceof Number) return ((Number) a).intValue();
            if (a != null) return (int) Math.round(Double.parseDouble(String.valueOf(a).trim()));
            if (r != null && r.has("value")) return r.optInt("value", fallback);
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static double actualDouble(JSONObject rb, JSONObject r, double fallback) {
        try {
            Object a = rb == null ? null : rb.opt("actual");
            if (a instanceof Number) return ((Number) a).doubleValue();
            if (a != null) return Double.parseDouble(String.valueOf(a).trim());
            if (r != null && r.has("value")) return r.optDouble("value", fallback);
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static String shortReq() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    public JSONObject control(MiDevice d, String action, Bundle extras) {
        JSONObject out = new JSONObject();
        long now = System.currentTimeMillis();
        String source = extras == null ? "call" : extras.getString("source", "call");
        String req = shortReq();
        String gateKey = d == null ? null : d.id;
        ControlGate.Enter gate = ControlGate.tryEnter(gateKey, 1500);
        try {
            if (d == null) throw new Exception("设备不存在");
            String act = action == null ? "toggle" : action;
            if ("refresh".equals(act)) {
                DeviceState st = refresh(d);
                out.put("ok", st.online);
                out.put("channel", "mihome");
                out.put("state", st.toJson());
                if (!st.online) out.put("error", st.error);
                return out;
            }
            // 单飞锁：同一设备在途时排队等待，超时仍在途则 busy 拒绝
            if (!gate.entered) {
                out.put("ok", false);
                out.put("busy", true);
                out.put("channel", "mihome");
                out.put("req", req);
                out.put("error", "设备正在执行上一条控制，请稍后重试");
                appendLog("[mihome] busy " + d.displayName() + " " + act + " source=" + source + " req=" + req);
                return out;
            }
            // v1.5.1：移除 on/off 幂等跳过。本地缓存可能陈旧或状态未知，跳过下发会产生假成功；
            // 现在始终真实下发到米家原生控制器，并由回读区分“已下发”(dispatched) 与“已确认”(confirmed)。
            JSONObject r = MiHomeRelay.control(ctx, d, act, extras);
            boolean ok = r.optBoolean("ok", false);
            boolean verified = r.optBoolean("verified", false);
            // 中断/取消：不改 DeviceStore 状态，不当普通失败刷 err 文本，回包带 interrupted/cancelled。
            if (RelayErrorPolicy.isInterrupted(r.optBoolean("interrupted"), r.optBoolean("cancelled"))) {
                appendLog("[mihome] " + d.displayName() + " " + act + " 已取消(thread interrupted) source=" + source
                        + " req=" + req);
                r.put("req", req);
                r.put("interrupted", true);
                r.put("cancelled", true);
                return r;
            }
            boolean confirmedFlag = r.optBoolean("confirmed", verified);
            boolean dispatchedFlag = r.optBoolean("dispatched", ok);
            boolean confirmedOk = verified && confirmedFlag;
            if (confirmedOk || dispatchedFlag || ok) {
                DeviceState st = store.getState(d.id);
                JSONObject rb = r.optJSONObject("readback");
                if (confirmedOk) {
                    // 只有 verified && confirmed 才更新状态缓存与新鲜度。
                    st.online = true;
                    st.onlineKnown = true;
                    st.stateKnown = true;
                    if ("on".equals(act)) { st.on = true; st.onKnown = true; }
                    else if ("off".equals(act)) { st.on = false; st.onKnown = true; }
                    else if ("toggle".equals(act)) {
                        st.on = r.has("value") ? truthy(r.opt("value")) : !st.on;
                        st.onKnown = true;
                    } else if ("brightness".equals(act) || "brightness_delta".equals(act)) {
                        st.brightness = actualInt(rb, r, st.brightness);
                    } else if ("targetTemp".equals(act)) {
                        st.targetTemp = actualDouble(rb, r, st.targetTemp);
                    } else if ("mode".equals(act)) {
                        st.mode = actualInt(rb, r, st.mode);
                    } else if ("colorTemp".equals(act)) {
                        st.colorTemp = actualInt(rb, r, st.colorTemp);
                    }
                    st.ts = System.currentTimeMillis();
                    st.error = "";
                    st.stale = false;
                    st.source = "live";
                    st.lastOkTs = st.ts;
                    st.summary = st.brief();
                } else {
                    // 仅“已下发未确认”：保留旧 on/onKnown/亮度等状态、旧 error、旧 ts/lastOkTs，
                    // 标记 stale 与未确认来源，summary 明确体现“已下发未确认”。
                    st.stale = true;
                    st.source = "dispatched";
                    String oldSummary = st.summary == null ? "" : st.summary.trim();
                    if (!oldSummary.contains("已下发未确认")) {
                        st.summary = oldSummary.isEmpty() ? "已下发未确认" : oldSummary + "（已下发未确认）";
                    }
                }
                store.putState(d.id, st);
            }
            String verdict = r.optString("status", verified ? "confirmed" : (ok ? "dispatched" : "failed"));
            appendLog("[mihome] " + d.displayName() + " " + act + " source=" + source + " req=" + req
                    + " ok=" + ok + " verified=" + verified + " dispatched=" + r.optBoolean("dispatched", false)
                    + " confirmed=" + r.optBoolean("confirmed", false) + " status=" + verdict
                    + " err=" + (ok ? "-" : r.optString("error", "")));
            r.put("req", req);
            return r;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            try {
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("req", req);
                out.put("interrupted", true);
                out.put("cancelled", true);
                out.put("error", RelayErrorPolicy.MSG_INTERRUPTED);
            } catch (Exception ignored) {}
            appendLog("[mihome] " + (d == null ? "设备" : d.displayName()) + " " + action
                    + " 已取消(thread interrupted) source=" + source + " req=" + req);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("channel", "mihome");
                out.put("req", req);
                out.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
            } catch (Exception ignored) {}
            appendLog("[mihome] 控制 " + d.displayName() + " " + action + " 失败: " + t
                    + " source=" + source + " req=" + req);
        } finally {
            if (gate.entered) ControlGate.release(gateKey, gate.token);
        }
        return out;
    }

    public JSONObject info(MiDevice d) throws Exception {
        if (d == null) throw new Exception("设备不存在");
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("channel", "mihome");
        JSONObject r = MiHomeRelay.state(ctx, d);
        DeviceState st = store.getState(d.id);
        if (r.optBoolean("ok", false) && r.optJSONObject("state") != null) {
            st = DeviceState.fromJson(r.optJSONObject("state"));
        }
        o.put("online", st.online);
        o.put("state", st.toJson());
        return o;
    }

    public List<String> testAll(List<MiDevice> devices) {
        List<String> out = new ArrayList<>();
        for (MiDevice d : devices) {
            DeviceState st = refresh(d);
            out.add(d.displayName() + " -> " + st.brief() + (st.error.isEmpty() ? "" : " (" + st.error + ")"));
        }
        return out;
    }

    public static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).doubleValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(java.util.Locale.ROOT);
        return s.equals("true") || s.equals("on") || s.equals("1");
    }

    public static int asInt(Object v, int def) {
        if (v instanceof Number) return ((Number) v).intValue();
        try { return Integer.parseInt(String.valueOf(v).trim()); } catch (Exception e) { return def; }
    }

    public static double asDouble(Object v, double def) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return Double.parseDouble(String.valueOf(v).trim()); } catch (Exception e) { return def; }
    }
}