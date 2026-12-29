package com.elegantgeek.mihomemcp.core.mcp;

import com.elegantgeek.egm.EgmTool;
import com.elegantgeek.egm.EgmToolParam;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * EGM 业务工具：11 个米家工具的 @EgmTool 声明，实际执行复用现有 Java McpTool 注册表与后端。
 * 参数类型与 EGM 的 JSON Schema 推导对齐（整数用 Integer、数值用 Double、布尔用 Boolean、
 * 对象用 Map）；返回 Map 由 EGM 映射为 structuredContent + JSON text。
 */
public class EgmTools {
    @FunctionalInterface
    public interface ToolCallListener {
        void onToolCall(String name, boolean ok, String error, long durationMs);
    }

    private final McpRegistry registry;
    private final McpBackend backend;
    private final ToolCallListener listener;

    public EgmTools(McpRegistry registry, McpBackend backend, ToolCallListener listener) {
        this.registry = registry;
        this.backend = backend;
        this.listener = listener;
    }

    @EgmTool(name = "list_devices", title = "列出米家设备",
            description = "列出米家设备：名称、房间、品类、在线/开关状态与摘要；可按房间过滤。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> listDevices(
            @EgmToolParam(description = "all=全部设备，默认 imported 仅已导入设备", required = false) String scope,
            @EgmToolParam(description = "按房间名过滤（可选）", required = false) String room) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (scope != null) m.put("scope", scope);
        if (room != null) m.put("room", room);
        return run("list_devices", m);
    }

    @EgmTool(name = "get_device_state", title = "查询设备状态",
            description = "按设备 id 查询在线/开关/亮度/色温/温度/模式，以及小爱音箱播放状态/音量/静音等状态。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> getDeviceState(
            @EgmToolParam(description = "设备 id（必填）") String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        return run("get_device_state", m);
    }

    @EgmTool(name = "control_device", title = "控制米家设备",
            description = "通过米家原生控制器控制设备：开/关/切换、亮度、色温、温度、模式；或按能力树属性名 set_prop、动作名 call_action 执行；id 也可传唯一设备名。",
            readOnly = false, destructive = false, idempotent = false, openWorld = true)
    public Map<String, Object> controlDevice(
            @EgmToolParam(description = "设备 id 或唯一设备名（必填）") String id,
            @EgmToolParam(description = "on/off/toggle/brightness/brightness_delta/colorTemp/targetTemp/mode/set_prop/call_action/raw（必填）") String action,
            @EgmToolParam(description = "目标数值：亮度/色温/温度（set_prop 的数字值也可放这里）", required = false) Double value,
            @EgmToolParam(description = "亮度增减量（brightness_delta 用）", required = false) Double delta,
            @EgmToolParam(description = "模式（mode 用）：数字或枚举描述如“制冷”", required = false) String mode,
            @EgmToolParam(description = "能力树属性 nameType（set_prop）或动作 nameType（call_action），如 on/brightness/turn-on", required = false) String name,
            @EgmToolParam(description = "属性字符串值（set_prop 用，如枚举描述/文本；与 value 二选一）", required = false) String valueText,
            @EgmToolParam(description = "动作入参 JSON 数组字符串（call_action/raw 用，如 \"[1,2]\"；与 args 二选一）", required = false) String argsJson,
            @EgmToolParam(description = "spec 服务 id（raw 用，整数）", required = false) Integer siid,
            @EgmToolParam(description = "spec 属性 id（raw 用，整数）", required = false) Integer piid,
            @EgmToolParam(description = "spec 动作 id（raw 用，整数）", required = false) Integer aiid,
            @EgmToolParam(description = "spec 扩展参数对象（raw/call_action 用；与 argsJson 二选一）", required = false) Map<String, Object> args) {
        if (value != null && valueText != null && !valueText.isEmpty()) {
            throw new IllegalArgumentException("value 与 valueText 只能传一个");
        }
        if (args != null && argsJson != null && !argsJson.isEmpty()) {
            throw new IllegalArgumentException("args 与 argsJson 只能传一个");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("action", action);
        if (value != null) m.put("value", value);
        if (valueText != null && !valueText.isEmpty()) m.put("value", valueText);
        if (delta != null) m.put("delta", delta);
        if (mode != null && !mode.isEmpty()) m.put("mode", mode);
        if (name != null && !name.isEmpty()) m.put("name", name);
        if (argsJson != null && !argsJson.isEmpty()) {
            Object parsed;
            try {
                parsed = MiniJson.parse(argsJson);
            } catch (Throwable t) {
                throw new IllegalArgumentException("argsJson 不是合法 JSON: " + t.getMessage());
            }
            if (!(parsed instanceof java.util.List) && !(parsed instanceof java.util.Map)) {
                throw new IllegalArgumentException("argsJson 必须是 JSON 数组或对象");
            }
            m.put("args", parsed);
        }
        if (siid != null) m.put("siid", siid);
        if (piid != null) m.put("piid", piid);
        if (aiid != null) m.put("aiid", aiid);
        if (args != null) m.put("args", args);
        return run("control_device", m);
    }

    @EgmTool(name = "get_device_capabilities", title = "读取设备能力树",
            description = "读取米家原生控制器（DeviceController）暴露的设备能力树：可写属性 nameType、动作 nameType、枚举/范围；用于决定 set_prop / call_action 的参数。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> getDeviceCapabilities(
            @EgmToolParam(description = "设备 id 或唯一设备名（必填）") String id) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        return run("get_device_capabilities", m);
    }

    @EgmTool(name = "get_device_properties", title = "读取设备任意属性",
            description = "实时读取设备原生 DeviceController 能力树中任意可读属性；names 传逗号分隔的属性名（留空读取全部），或用 siid+piid 精确读取。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> getDeviceProperties(
            @EgmToolParam(description = "设备 id 或唯一设备名（必填）") String id,
            @EgmToolParam(description = "属性 nameType/type，逗号分隔（可选）", required = false) String names,
            @EgmToolParam(description = "MIoT 服务 id（可选，与 piid 成对，整数）", required = false) Integer siid,
            @EgmToolParam(description = "MIoT 属性 id（可选，与 siid 成对，整数）", required = false) Integer piid,
            @EgmToolParam(description = "是否返回敏感标识原值（默认 false 脱敏）", required = false) Boolean includeSensitive) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        if (names != null && !names.trim().isEmpty()) m.put("names", names);
        if (siid != null) m.put("siid", siid);
        if (piid != null) m.put("piid", piid);
        if (includeSensitive != null) m.put("includeSensitive", includeSensitive);
        return run("get_device_properties", m);
    }

    @EgmTool(name = "speaker_control", title = "小爱音箱控制",
            description = "小爱音箱原生控制器：点歌（play_song + query）、播放控制（play/pause/stop/next/prev/toggle）、音量（set_volume + volume）、播报（tts + text）。id 可传设备 id 或“示例房间A小爱音箱”这类唯一名称。",
            readOnly = false, destructive = false, idempotent = false, openWorld = true)
    public Map<String, Object> speakerControl(
            @EgmToolParam(description = "音箱设备 id 或唯一名称（必填）") String id,
            @EgmToolParam(description = "play_song/play/pause/stop/next/prev/toggle/set_volume/tts（必填）") String action,
            @EgmToolParam(description = "歌名/歌手/关键词（play_song 用）", required = false) String query,
            @EgmToolParam(description = "播报文本（tts 用）", required = false) String text,
            @EgmToolParam(description = "音量 0-100（set_volume 用，整数）", required = false) Integer volume) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("action", action);
        if (query != null && !query.isEmpty()) m.put("query", query);
        if (text != null && !text.isEmpty()) m.put("text", text);
        if (volume != null) m.put("volume", volume);
        return run("speaker_control", m);
    }

    @EgmTool(name = "list_rooms", title = "列出房间",
            description = "列出当前米家设备涉及的房间名称。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> listRooms() {
        return run("list_rooms", new LinkedHashMap<>());
    }

    @EgmTool(name = "list_scenes", title = "列出场景",
            description = "列出米家场景/自动化；当前宿主本地场景入口尚未接入，调用会返回能力不支持错误（设备控制请用 control_device）。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> listScenes() {
        return run("list_scenes", new LinkedHashMap<>());
    }

    @EgmTool(name = "run_scene", title = "执行场景",
            description = "按 id 或名称执行米家场景；当前宿主本地场景入口尚未接入，调用会返回能力不支持错误。",
            readOnly = false, destructive = false, idempotent = false, openWorld = true)
    public Map<String, Object> runScene(
            @EgmToolParam(description = "场景 id（与 name 二选一）", required = false) String id,
            @EgmToolParam(description = "场景名称（与 id 二选一）", required = false) String name) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (id != null) m.put("id", id);
        if (name != null) m.put("name", name);
        return run("run_scene", m);
    }

    @EgmTool(name = "refresh_devices", title = "刷新设备",
            description = "刷新米家设备列表与状态缓存（只读刷新，不改变设备状态）。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> refreshDevices() {
        return run("refresh_devices", new LinkedHashMap<>());
    }

    @EgmTool(name = "list_sensors", title = "列出传感器",
            description = "列出传感器设备及其湿度、温度、电量读数；可按房间过滤。",
            readOnly = true, destructive = false, idempotent = true, openWorld = false)
    public Map<String, Object> listSensors(
            @EgmToolParam(description = "按房间名过滤（可选）", required = false) String room) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (room != null && !room.trim().isEmpty()) m.put("room", room);
        return run("list_sensors", m);
    }

    private Map<String, Object> run(String toolName, Map<String, Object> args) {
        long t0 = System.currentTimeMillis();
        boolean ok = false;
        String err = "";
        try {
            McpTool tool = registry == null ? null : registry.find(toolName);
            if (tool == null) {
                throw new IllegalStateException("未知工具: " + toolName);
            }
            McpResult result = tool.call(backend, args);
            if (result == null) throw new IllegalStateException("工具无返回: " + toolName);
            if (result.isError) {
                err = result.message == null ? "" : result.message;
                throw new IllegalStateException(err.isEmpty() ? "工具执行失败" : err);
            }
            ok = true;
            return result.toMap();
        } catch (McpException e) {
            err = e.getMessage() == null ? e.toString() : e.getMessage();
            throw new IllegalStateException(err, e);
        } catch (RuntimeException e) {
            if (err.isEmpty()) err = e.getMessage() == null ? e.toString() : e.getMessage();
            throw e;
        } finally {
            if (listener != null) {
                try { listener.onToolCall(toolName, ok, err, System.currentTimeMillis() - t0); } catch (Throwable ignored) {}
            }
        }
    }
}
