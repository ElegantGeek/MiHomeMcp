package com.elegantgeek.mihomemcp.core;

import android.content.Context;
import android.content.SharedPreferences;

import com.elegantgeek.mihomemcp.core.log.EgLc;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 设备与状态的持久化存储（仅 App 进程读写；hook 进程通过 ContentProvider 访问）。
 */
public class DeviceStore {
    private static final String PREFS = "config";
    private static final String KEY_DEVICES = "devices";
    private static final String KEY_STATES = "states";

    private final SharedPreferences prefs;
    private final Context app;

    public DeviceStore(Context ctx) {
        this.app = ctx.getApplicationContext();
        this.prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized List<MiDevice> list() {
        List<MiDevice> out = new ArrayList<>();
        String raw = prefs.getString(KEY_DEVICES, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                out.add(MiDevice.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public synchronized void saveAll(List<MiDevice> devices) {
        JSONArray arr = new JSONArray();
        for (MiDevice d : devices) arr.put(d.toJson());
        prefs.edit().putString(KEY_DEVICES, arr.toString()).apply();
    }

    public synchronized MiDevice get(String id) {
        if (id == null) return null;
        for (MiDevice d : list()) {
            if (id.equals(d.id) || id.equals(String.valueOf(d.did))) return d;
        }
        return null;
    }

    public synchronized void upsert(MiDevice device) {
        if (device == null) return;
        if (device.id == null || device.id.isEmpty()) device.id = device.primaryId();
        List<MiDevice> all = list();
        boolean replaced = false;
        for (int i = 0; i < all.size(); i++) {
            MiDevice d = all.get(i);
            if (d.id.equals(device.id) || (device.did != 0 && d.did == device.did)) {
                all.set(i, device);
                replaced = true;
                break;
            }
        }
        if (!replaced) all.add(device);
        saveAll(all);
    }

    public synchronized void remove(String id) {
        List<MiDevice> all = list();
        Iterator<MiDevice> it = all.iterator();
        while (it.hasNext()) {
            MiDevice d = it.next();
            if (d.id.equals(id) || String.valueOf(d.did).equals(id)) it.remove();
        }
        saveAll(all);
    }

    public synchronized MiDevice findFavorite() {
        for (MiDevice d : list()) {
            if (d.favorite) return d;
        }
        return null;
    }

    // ---------------- 状态缓存 ----------------

    public synchronized Map<String, DeviceState> states() {
        Map<String, DeviceState> out = new LinkedHashMap<>();
        try {
            JSONObject o = new JSONObject(prefs.getString(KEY_STATES, "{}"));
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                out.put(k, DeviceState.fromJson(o.optJSONObject(k)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public synchronized DeviceState getState(String id) {
        try {
            JSONObject o = new JSONObject(prefs.getString(KEY_STATES, "{}"));
            if (o.has(id)) return DeviceState.fromJson(o.optJSONObject(id));
        } catch (Exception ignored) {
        }
        return DeviceState.unknown();
    }

    public synchronized void putState(String id, DeviceState state) {
        try {
            JSONObject o = new JSONObject(prefs.getString(KEY_STATES, "{}"));
            o.put(id, state.toJson());
            prefs.edit().putString(KEY_STATES, o.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    public synchronized List<MiDevice> selected(String scope) {
        List<MiDevice> out = new ArrayList<>();
        for (MiDevice d : list()) {
            if (scope == null) {
                out.add(d);
            } else if ("space".equals(scope)) {
                if (d.imported && d.spaceVisible) out.add(d);
            } else if ("center".equals(scope)) {
                if (d.imported) out.add(d);
            } else if ("voice".equals(scope)) {
                if (d.imported) out.add(d);
            } else if ("favorite".equals(scope)) {
                if (d.favorite) out.add(d);
            } else {
                out.add(d);
            }
        }
        return out;
    }

    public synchronized void appendLogs(String lines) {
        // v1.1：日志统一落到 EGLC diag 流（分段存储 + 游标查询），不再写 SharedPreferences 大字符串
        String normalized = LogSanitizer.normalizeAppend(lines);
        if (normalized.isEmpty()) return;
        EgLc.init(app);
        for (String line : normalized.split("\n")) {
            String t = line.trim();
            if (!t.isEmpty()) EgLc.logLine("app", t);
        }
    }

    public synchronized String logs() {
        EgLc.init(app);
        return EgLc.recentText(200);
    }

    public synchronized void clearLogs() {
        EgLc.init(app);
        EgLc.clear();
    }


    public List<MiDevice> snapshot() {
        List<MiDevice> l = list();
        return Collections.unmodifiableList(l);
    }
}