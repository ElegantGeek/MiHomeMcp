package com.elegantgeek.mihomemcp.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 一条米家设备记录。所有字段都可以持久化到 SharedPreferences 的 JSON 中。
 */
public class MiDevice {
    public String id = "";          // 模块内部稳定 id（默认 did 字符串）
    public long did = 0;            // 米家设备数字 did
    public String name = "";
    public String room = "";
    public String model = "";
    public String token = "";       // 32 位 hex
    public String ip = "";
    public String protocol = "miio"; // miio（经典 UDP JSON-RPC，MIoT 属性也走它） | miot（MIoT LAN，预留）
    public String kind = "unknown";  // light / plug / switch / fan / ac / curtain / vacuum / sensor / unknown
    public String aliases = "";
    public boolean legacy = false;   // true: get_prop / set_xxx 旧协议
    public String legacyPowerProp = "power";
    public String legacyPowerSetMethod = "set_power";
    public String legacyBrightProp = "bright";
    public String legacyBrightSetMethod = "set_bright";
    public String legacyCtProp = "ct";

    // MIoT siid / piid 映射（默认值覆盖绝大多数标准 MIoT 设备）
    public int siidSwitch = 2;
    public int piidSwitch = 1;
    public int siidBrightness = 2;
    public int piidBrightness = 2;
    public int siidColorTemp = 2;
    public int piidColorTemp = 3;
    public int siidTargetTemp = 2;
    public int piidTargetTemp = 2;
    public int siidMode = 2;
    public int piidMode = 3;

    // v3.3：是否由用户在「设备导入」里勾选，只有已导入设备才会进入设备空间/控制中心/小布
    public boolean imported = false;

    // 系统入口勾选
    public boolean selectedSpace = true;   // ColorOS 设备空间（mydevices）
    public boolean selectedCenter = true;  // 控制中心（systemui）
    public boolean selectedVoice = true;   // 小布语音
    public boolean favorite = false;       // 快捷开关 / 磁贴
    public boolean hasCloud = false;       // v2.0.0 是否来自米家云同步
    public boolean cloudOnline = false;    // v2.0.0 云端在线状态

    // v4.0.0 设备空间映射（向下兼容，旧数据缺省值见 fromJson）
    public int spaceOrder = -1;            // 设备空间卡片排序，-1=自动（按 relay 顺序）
    public String spaceSection = "";        // 分区覆盖（对齐 HomeSection 常量），空=自动
    public String spaceAlias = "";         // 卡片显示名覆盖，空=用原名
    public boolean spaceVisible = true;    // 设备空间可见性（false=注入跳过）

    public String displayName() {
        String nm = name == null ? "" : name.trim();
        // v1.0.10：占位名（空 / 「米家设备 <did>」/「设备 <did>」）不再把裸 did 当展示名：优先 model，其次「未知设备」
        boolean placeholder = nm.isEmpty() || nm.matches("^(米家设备|设备)\\s*\\d+$");
        String combined;
        if (placeholder) {
            String fb = (model != null && !model.isEmpty()) ? model : "未知设备";
            combined = (room != null && !room.isEmpty()) ? (room + fb) : fb;
        } else if (room != null && !room.isEmpty() && !nm.startsWith(room)) {
            combined = room + nm;
        } else {
            combined = nm;
        }
        return localizeName(combined);
    }

    /** 是否含 CJK 汉字（基本区、扩展 A、兼容表意）。 */
    public static boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF) || (c >= 0xF900 && c <= 0xFAFF)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 统一的用户可见名称规则（v1.0.6）：
     *  - 含中文 → 只显示中文名：去掉拉丁字母段 [A-Za-z] 及被孤立的多余空格/分隔符，保留中文与数字；
     *  - 不含中文（纯英文/数字/符号）→ 原样返回。
     */
    public static String localizeName(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || !containsCjk(s)) return raw == null ? "" : raw.trim();
        // 去掉拉丁字母段（连续字母整段去掉）
        String out = s.replaceAll("[A-Za-z]+", " ");
        // 规范化空格与分隔符
        String sep = "[-_/|·.,，、:：~]+";
        out = out.replaceAll("\\s+", " ").trim();
        String prev;
        do {
            prev = out;
            // 去掉分隔符周围的空格 → "台灯 -" 形式
            out = out.replaceAll("\\s*" + sep + "\\s*", " ");
            out = out.replaceAll("\\s+", " ").trim();
            // 去掉首尾孤立分隔符与空格
            out = out.replaceAll("^" + sep + "+|" + sep + "+$", "").trim();
            out = out.replaceAll("^" + sep + "+|" + sep + "+$", "").trim();
        } while (!out.equals(prev));
        if (out.isEmpty()) return s;
        return out;
    }


    /** 根据型号/名称推断设备品类（用于设备空间卡片与动态控制面板）。 */
    public static String inferKind(String model, String name) {
        String raw = ((model == null ? "" : model) + " " + (name == null ? "" : name)).toLowerCase(java.util.Locale.ROOT);
        if (raw.matches(".*(空调|air.?condition|aircon|acpartner|miac).*")) return "ac";
        if (raw.matches(".*(台灯|吸顶灯|吊灯|筒灯|射灯|灯带|灯泡|light|lamp|bulb).*")) return "light";
        if (raw.matches(".*(风扇|循环扇|fan).*")) return "fan";
        if (raw.matches(".*(窗帘|curtain).*")) return "curtain";
        if (raw.matches(".*(扫地|扫拖|vacuum|robot).*")) return "vacuum";
        if (raw.matches(".*(插座|插排|开关|plug|socket|switch).*")) return "plug";
        if (raw.matches(".*(humidifier|加湿).*")) return "humidifier";
        if (raw.matches(".*(sensor|传感器|温湿度|门窗|人体).*")) return "sensor";
        return "unknown";
    }

    public String primaryId() {
        if (id != null && !id.isEmpty()) return id;
        if (did != 0) return String.valueOf(did);
        return "dev_" + UUID.randomUUID().toString().substring(0, 8);
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", primaryId());
            o.put("did", did);
            o.put("name", name == null ? "" : name);
            o.put("room", room == null ? "" : room);
            o.put("model", model == null ? "" : model);
            o.put("token", token == null ? "" : token);
            o.put("ip", ip == null ? "" : ip);
            o.put("protocol", protocol == null ? "miio" : protocol);
            o.put("kind", kind == null ? "unknown" : kind);
            o.put("aliases", aliases == null ? "" : aliases);
            o.put("legacy", legacy);
            o.put("legacyPowerProp", legacyPowerProp);
            o.put("legacyPowerSetMethod", legacyPowerSetMethod);
            o.put("legacyBrightProp", legacyBrightProp);
            o.put("legacyBrightSetMethod", legacyBrightSetMethod);
            o.put("legacyCtProp", legacyCtProp);
            o.put("siidSwitch", siidSwitch);
            o.put("piidSwitch", piidSwitch);
            o.put("siidBrightness", siidBrightness);
            o.put("piidBrightness", piidBrightness);
            o.put("siidColorTemp", siidColorTemp);
            o.put("piidColorTemp", piidColorTemp);
            o.put("siidTargetTemp", siidTargetTemp);
            o.put("piidTargetTemp", piidTargetTemp);
            o.put("siidMode", siidMode);
            o.put("piidMode", piidMode);
            o.put("imported", imported);
            o.put("selectedSpace", selectedSpace);
            o.put("selectedCenter", selectedCenter);
            o.put("selectedVoice", selectedVoice);
            o.put("favorite", favorite);
            o.put("hasCloud", hasCloud);
            o.put("cloudOnline", cloudOnline);
            o.put("online", cloudOnline);
            o.put("spaceOrder", spaceOrder);
            o.put("spaceSection", spaceSection == null ? "" : spaceSection);
            o.put("spaceAlias", spaceAlias == null ? "" : spaceAlias);
            o.put("spaceVisible", spaceVisible);
        } catch (Exception ignored) {
        }
        return o;
    }

    public static MiDevice fromJson(JSONObject o) {
        MiDevice d = new MiDevice();
        d.id = o.optString("id", "");
        d.did = o.optLong("did", 0);
        if (d.did == 0) {
            try {
                String s = o.optString("did", "");
                if (!s.isEmpty()) d.did = Long.parseLong(s);
            } catch (Exception ignored) {
            }
        }
        d.name = o.optString("name", "");
        d.room = o.optString("room", "");
        d.model = o.optString("model", "");
        d.token = o.optString("token", "").trim().toLowerCase();
        d.ip = o.optString("ip", "");
        d.protocol = o.optString("protocol", "miio");
        d.kind = o.optString("kind", "unknown");
        d.aliases = o.optString("aliases", "");
        d.legacy = o.optBoolean("legacy", false);
        d.legacyPowerProp = o.optString("legacyPowerProp", "power");
        d.legacyPowerSetMethod = o.optString("legacyPowerSetMethod", "set_power");
        d.legacyBrightProp = o.optString("legacyBrightProp", "bright");
        d.legacyBrightSetMethod = o.optString("legacyBrightSetMethod", "set_bright");
        d.legacyCtProp = o.optString("legacyCtProp", "ct");
        d.siidSwitch = o.optInt("siidSwitch", 2);
        d.piidSwitch = o.optInt("piidSwitch", 1);
        d.siidBrightness = o.optInt("siidBrightness", 2);
        d.piidBrightness = o.optInt("piidBrightness", 2);
        d.siidColorTemp = o.optInt("siidColorTemp", 2);
        d.piidColorTemp = o.optInt("piidColorTemp", 3);
        d.siidTargetTemp = o.optInt("siidTargetTemp", 2);
        d.piidTargetTemp = o.optInt("piidTargetTemp", 2);
        d.siidMode = o.optInt("siidMode", 2);
        d.piidMode = o.optInt("piidMode", 3);
        d.imported = o.has("imported") ? o.optBoolean("imported", false) : o.optBoolean("selectedSpace", true);
        d.selectedSpace = o.optBoolean("selectedSpace", true);
        d.selectedCenter = o.optBoolean("selectedCenter", true);
        d.selectedVoice = o.optBoolean("selectedVoice", true);
        d.favorite = o.optBoolean("favorite", false);
        d.hasCloud = o.optBoolean("hasCloud", false);
        d.cloudOnline = o.optBoolean("cloudOnline", false);
        d.spaceOrder = o.optInt("spaceOrder", -1);
        d.spaceSection = o.optString("spaceSection", "");
        d.spaceAlias = o.optString("spaceAlias", "");
        d.spaceVisible = o.has("spaceVisible") ? o.optBoolean("spaceVisible", true) : true;
        if (d.id.isEmpty()) d.id = d.primaryId();
        return d;
    }

    public List<String> aliasList() {
        List<String> out = new ArrayList<>();
        if (aliases != null) {
            for (String a : aliases.split("[,，]")) {
                String t = a.trim();
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    public boolean looksLikeLight() {
        String m = model == null ? "" : model.toLowerCase();
        return "light".equals(kind) || m.contains("light") || m.contains("bulb")
                || m.contains("lamp") || m.contains("ceiling");
    }

    public boolean looksLikePlug() {
        String m = model == null ? "" : model.toLowerCase();
        return "plug".equals(kind) || "switch".equals(kind) || m.contains("plug")
                || m.contains("outlet") || m.contains("switch");
    }
}