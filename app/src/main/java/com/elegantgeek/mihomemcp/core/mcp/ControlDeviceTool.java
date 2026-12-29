package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 控制单台米家设备 —— 所有动作最终都交给米家原生控制器 DeviceController（按设备自身能力树路由），
 * 本工具不做任何按型号/品类的适配。动作：on/off/toggle/brightness/brightness_delta/colorTemp/
 * targetTemp/mode/set_prop/call_action/raw。
 */
public class ControlDeviceTool implements McpTool {

    @Override public String name() { return "control_device"; }

    @Override public String description() {
        return "通过米家原生控制器控制设备：开/关/切换、亮度、亮度增减、色温、目标温度、模式，"
                + "或按能力树属性名 set_prop / 动作名 call_action 执行任意可写属性与动作（先用 get_device_capabilities 查看）。";
    }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", ListDevicesTool.schemaProp("string", "设备 id（也可是唯一的设备名称，如“示例房间A电视”）（必填）"));
        props.put("action", ListDevicesTool.schemaProp("string",
                "on/off/toggle/brightness/brightness_delta/colorTemp/targetTemp/mode/set_prop/call_action/raw（必填）"));
        props.put("value", ListDevicesTool.schemaProp("string", "目标值：亮度/色温/温度数字，或 set_prop 的属性值（数字/字符串/布尔）"));
        props.put("valueText", ListDevicesTool.schemaProp("string", "set_prop 的属性字符串值（如枚举描述/文本；与 value 二选一）"));
        props.put("delta", ListDevicesTool.schemaProp("number", "亮度增减量（brightness_delta 用）"));
        props.put("mode", ListDevicesTool.schemaProp("string", "模式（mode 用）：枚举值或枚举描述，如“制冷”"));
        props.put("name", ListDevicesTool.schemaProp("string", "能力树里的属性 nameType（set_prop）或动作 nameType（call_action），如 on/brightness/turn-on"));
        props.put("args", ListDevicesTool.schemaProp("array", "动作入参数组（call_action / raw 动作用）"));
        props.put("argsJson", ListDevicesTool.schemaProp("string", "动作入参 JSON 数组/对象字符串（call_action / raw 用；与 args 二选一）"));
        props.put("siid", ListDevicesTool.schemaProp("number", "spec 服务 id（raw 用）"));
        props.put("piid", ListDevicesTool.schemaProp("number", "spec 属性 id（raw 用）"));
        props.put("aiid", ListDevicesTool.schemaProp("number", "spec 动作 id（raw 用）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.Arrays.asList("id", "action"));
        return schema;
    }

    /** 动作同义词归一化（中文/英文）。无法识别返回 null。 */
    public static String normalizeAction(String raw) {
        if (raw == null) return null;
        String a = raw.trim().toLowerCase(Locale.ROOT);
        if (a.isEmpty()) return null;
        switch (a) {
            case "on": case "open": case "turnon": case "打开": case "开启": case "启动": case "通电": case "开":
                return "on";
            case "off": case "close": case "turnoff": case "关闭": case "关掉": case "关上": case "断电": case "停止": case "关":
                return "off";
            case "toggle": case "切换": case "翻转":
                return "toggle";
            case "brightness": case "亮度": return "brightness";
            case "brightness_delta": case "调亮": case "调暗": return "brightness_delta";
            case "colortemp": case "color_temp": case "色温": return "colorTemp";
            case "targettemp": case "target_temp": case "温度": case "温度调到": return "targetTemp";
            case "mode": case "模式": return "mode";
            case "set_prop": case "setprop": case "set_property": case "设置属性": return "set_prop";
            case "call_action": case "callaction": case "invoke_action": case "执行动作": return "call_action";
            case "raw": return "raw";
            default: return null;
        }
    }

    private static Object extraArgs(Map<String, Object> args) throws McpException {
        Object extra = MiniJson.get(args, "args");
        if (extra != null) return extra;
        String json = MiniJson.asString(MiniJson.get(args, "argsJson"), "").trim();
        if (json.isEmpty()) return null;
        try {
            Object parsed = MiniJson.parse(json);
            if (!(parsed instanceof java.util.List) && !(parsed instanceof java.util.Map)) {
                throw new McpException(McpException.CODE_INVALID_PARAMS, "argsJson 必须是 JSON 数组或对象");
            }
            return parsed;
        } catch (McpException e) {
            throw e;
        } catch (Throwable t) {
            throw new McpException(McpException.CODE_INVALID_PARAMS, "argsJson 不是合法 JSON: " + t.getMessage());
        }
    }

    private static Object numValue(Object raw) {
        String s = MiniJson.asString(raw, "").trim();
        if (s.isEmpty()) return null;
        if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        try {
            double d = Double.parseDouble(s);
            if (Math.abs(d - Math.rint(d)) < 1e-9) return (long) Math.rint(d);
            return d;
        } catch (Throwable ignored) {
            return raw; // 字符串值（如枚举描述/文本）原样交给米家控制器按能力树转换
        }
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        String id = MiniJson.asString(MiniJson.get(args, "id"), "").trim();
        if (id.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少设备 id 或名称");
        String action = normalizeAction(MiniJson.asString(MiniJson.get(args, "action"), ""));
        if (action == null) {
            throw new McpException(McpException.CODE_INVALID_PARAMS,
                    "未知或缺少动作（支持 on/off/toggle/brightness/brightness_delta/colorTemp/targetTemp/mode/set_prop/call_action/raw）");
        }

        Map<String, Object> callArgs = new LinkedHashMap<>();
        switch (action) {
            case "brightness":
            case "colorTemp":
            case "targetTemp": {
                Object v = numValue(MiniJson.get(args, "value"));
                if (v == null) throw new McpException(McpException.CODE_INVALID_PARAMS, action + " 缺少 value");
                callArgs.put("value", v);
                break;
            }
            case "brightness_delta": {
                Object d = MiniJson.get(args, "delta");
                if (d == null) d = MiniJson.get(args, "value");
                if (d == null) throw new McpException(McpException.CODE_INVALID_PARAMS, "brightness_delta 缺少 delta");
                callArgs.put("delta", MiniJson.asInt(d, 0));
                break;
            }
            case "mode": {
                Object v = MiniJson.get(args, "mode");
                if (v == null) v = MiniJson.get(args, "value");
                if (v == null) throw new McpException(McpException.CODE_INVALID_PARAMS, "mode 缺少 mode/value");
                callArgs.put("mode", v);
                break;
            }
            case "set_prop": {
                String name = MiniJson.asString(MiniJson.get(args, "name"), "").trim();
                if (name.isEmpty()) name = MiniJson.asString(MiniJson.get(args, "nameType"), "").trim();
                if (name.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "set_prop 需要能力树属性 name（nameType）");
                Object v = MiniJson.get(args, "value");
                if (v == null) v = MiniJson.get(args, "valueText");
                if (v == null) throw new McpException(McpException.CODE_INVALID_PARAMS, "set_prop 缺少 value / valueText");
                callArgs.put("name", name);
                callArgs.put("value", numValue(v));
                break;
            }
            case "call_action": {
                String name = MiniJson.asString(MiniJson.get(args, "name"), "").trim();
                if (name.isEmpty()) name = MiniJson.asString(MiniJson.get(args, "nameType"), "").trim();
                if (name.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "call_action 需要能力树动作 name（nameType）");
                callArgs.put("name", name);
                Object extra = extraArgs(args);
                if (extra != null) callArgs.put("args", extra);
                break;
            }
            case "raw": {
                Object siid = MiniJson.get(args, "siid");
                Object aiid = MiniJson.get(args, "aiid");
                Object piid = MiniJson.get(args, "piid");
                if (siid == null) throw new McpException(McpException.CODE_INVALID_PARAMS, "raw 需要 siid");
                callArgs.put("siid", MiniJson.asInt(siid, -1));
                if (piid != null) callArgs.put("piid", MiniJson.asInt(piid, -1));
                if (aiid != null) callArgs.put("aiid", MiniJson.asInt(aiid, -1));
                Object extra = extraArgs(args);
                if (extra != null) callArgs.put("args", extra);
                Object v = args.containsKey("value") ? args.get("value") : args.get("valueText");
                if (v != null) callArgs.put("value", numValue(v));
                break;
            }
            default:
                break;
        }

        McpControlResult r = backend.control(id, action, callArgs);
        Map<String, Object> structured = new LinkedHashMap<>(r.toMap());
        if (r.unsupported) {
            return McpResult.error(McpException.CODE_CAPABILITY_UNSUPPORTED, r.error.isEmpty() ? "该能力暂不支持" : r.error);
        }
        if (r.busy) {
            return McpResult.error(McpException.CODE_BUSY, r.error.isEmpty() ? "设备正在执行上一条指令，请稍后重试" : r.error);
        }
        if (r.interrupted) {
            return McpResult.error(McpException.CODE_BACKEND_FAILED, r.error.isEmpty() ? "请求被中断（已取消）" : r.error);
        }
        // 已下发但未确认：不是真正失败，必须保留完整 structured 诊断且不标记 isError，
        // 让调用方看到 dispatched=true / status=dispatched 并避免误重试。
        if (!r.ok) {
            boolean dispatched = r.dispatched || "dispatched".equals(r.status);
            if (dispatched && !r.confirmed) {
                structured.put("ok", false);
                structured.put("dispatched", true);
                structured.put("confirmed", false);
                structured.put("verified", r.verified);
                structured.put("status", "dispatched");
                String reason = r.error == null ? "" : r.error.trim();
                String reply = (r.reply == null || r.reply.trim().isEmpty())
                        ? ("已下发但未确认 " + action)
                        : r.reply.trim();
                if (!reason.isEmpty() && !reply.contains(reason)) reply = reply + "：" + reason;
                reply = reply + "（指令已被米家受理，请勿重复重试；稍后可用 get_device_state 核对状态）";
                return McpResult.ok(reply, structured);
            }
            int code = r.error.contains("离线") ? McpException.CODE_DEVICE_OFFLINE : McpException.CODE_BACKEND_FAILED;
            return McpResult.error(code, r.error.isEmpty() ? "控制失败" : r.error);
        }
        String reply = r.reply == null || r.reply.isEmpty() ? ("已执行 " + action) : r.reply;
        structured.put("ok", true);
        return McpResult.ok(reply, structured);
    }
}