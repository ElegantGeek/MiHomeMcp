package com.elegantgeek.mihomemcp.core;

import org.json.JSONObject;

/**
 * 设备运行时状态（缓存）。
 */
public class DeviceState {
    public boolean online = false;
    public boolean onlineKnown = false;
    public boolean on = false;
    public boolean onKnown = false;
    public boolean stateKnown = false;
    public int brightness = -1;   // 0..100，-1 未知
    public int colorTemp = -1;    // 色温（设备原始单位），-1 未知
    public double targetTemp = -1; // ℃，-1 未知
    public int mode = -1;
    /** 播放状态：0 停止、1 播放中、2 暂停；-1 未知（通用能力属性 playing-state）。 */
    public int playingState = -1;
    /** 音量 0..100，-1 未知。 */
    public int volume = -1;
    public boolean mute = false;
    public boolean muteKnown = false;
    public String error = "";
    public long ts = 0;
    public String summary = "待连接";
    public boolean stale = false;          // v3.3.3：本次刷新失败，状态来自旧缓存
    public String source = "";            // v3.3.3：live / cache / legacy
    public long lastOkTs = 0;              // v3.3.3：最近一次成功刷新时间戳
    public JSONObject extra = new JSONObject(); // v2.0.0 云端/spec 全量属性读数（含 sensors）

    public static DeviceState unknown() {
        return new DeviceState();
    }

    public String brief() {
        if (!online) {
            return (error != null && !error.isEmpty()) ? ("离线 · " + error) : "离线";
        }
        if (!stateKnown) return "在线 · 状态未获取";
        StringBuilder sb = new StringBuilder();
        if (onKnown) sb.append(on ? "已开启" : "已关闭");
        else if (playingState >= 0) sb.append(playingStateText());
        else sb.append("在线");
        if (onKnown && playingState >= 0) sb.append(" · ").append(playingStateText());
        if (volume >= 0) sb.append(" · 音量 ").append(volume).append("%");
        if (muteKnown) sb.append(mute ? " · 已静音" : " · 未静音");
        if (brightness > 0) sb.append(" · 亮度 ").append(brightness).append("%");
        if (targetTemp > 0) sb.append(" · 目标 ").append(targetTemp).append("℃");
        if (colorTemp > 0) sb.append(" · 色温 ").append(colorTemp);
        if (extra != null) {
            if (extra.has("temperature")) sb.append(" · ").append(targetTemp > 0 ? "当前 " : "").append(extra.optDouble("temperature", 0)).append("℃");
            if (extra.has("humidity")) sb.append(" · 湿度 ").append(extra.optDouble("humidity", 0)).append("%");
            if (extra.has("battery")) sb.append(" · 电量 ").append(extra.optInt("battery", 0)).append("%");
        }
        return sb.toString();
    }

    public String playingStateText() {
        if (playingState == 1) return "正在播放";
        if (playingState == 2) return "已暂停";
        if (playingState == 0) return "已停止";
        return "";
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("online", online);
            o.put("onlineKnown", onlineKnown);
            o.put("on", on);
            o.put("onKnown", onKnown);
            o.put("stateKnown", stateKnown);
            o.put("brightness", brightness);
            o.put("colorTemp", colorTemp);
            o.put("targetTemp", targetTemp);
            o.put("mode", mode);
            o.put("playingState", playingState);
            o.put("volume", volume);
            o.put("mute", mute);
            o.put("muteKnown", muteKnown);
            o.put("error", error == null ? "" : error);
            o.put("ts", ts);
            o.put("summary", summary == null ? brief() : summary);
            o.put("stale", stale);
            o.put("source", source == null ? "" : source);
            o.put("lastOkTs", lastOkTs);
            if (extra != null) o.put("extra", extra);
        } catch (Exception ignored) {
        }
        return o;
    }

    public static DeviceState fromJson(JSONObject o) {
        DeviceState s = new DeviceState();
        if (o == null) return s;
        s.online = o.optBoolean("online", false);
        s.onlineKnown = o.optBoolean("onlineKnown", false);
        s.onKnown = o.optBoolean("onKnown", false);
        s.stateKnown = o.optBoolean("stateKnown", false);
        s.on = o.optBoolean("on", false);
        s.brightness = o.optInt("brightness", -1);
        s.colorTemp = o.optInt("colorTemp", -1);
        s.targetTemp = o.optDouble("targetTemp", -1);
        s.mode = o.optInt("mode", -1);
        s.playingState = o.optInt("playingState", -1);
        s.volume = o.optInt("volume", -1);
        s.mute = o.optBoolean("mute", false);
        s.muteKnown = o.optBoolean("muteKnown", false);
        s.error = o.optString("error", "");
        s.ts = o.optLong("ts", 0);
        s.summary = o.optString("summary", "");
        s.stale = o.optBoolean("stale", false);
        s.source = o.optString("source", "");
        s.lastOkTs = o.optLong("lastOkTs", 0);
        s.extra = o.optJSONObject("extra");
        if (s.extra == null) s.extra = new JSONObject();
        return s;
    }
}