package com.elegantgeek.mihomemcp.core.mcp;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON-RPC 2.0 调度内核（纯 Java，无 Android/org.json）。
 * 支持：initialize / ping / tools/list / tools/call；通知（无 id）忽略并返回 null。
 * 错误信封：{jsonrpc:"2.0", id, error:{code, message}}。
 */
public final class McpJsonRpc {

    /** 本模块支持并回显的 MCP 协议版本（按新到旧）。 */
    public static final List<String> SUPPORTED_PROTOCOL_VERSIONS = Collections.unmodifiableList(Arrays.asList(
            "2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05"));
    public static final String PROTOCOL_VERSION = "2025-06-18";
    public static final String SERVER_NAME = "mihome-mcp";
    public static final String SERVER_VERSION = "1.9.0";
    public static final String INSTRUCTIONS =
            "米家设备 MCP 服务。先调用 list_devices 获取设备 id（含房间、品类、在线与开关状态），"
                    + "再用 get_device_state 读取状态、control_device 控制设备（on/off/toggle/brightness/brightness_delta/"
                    + "colorTemp/targetTemp/mode/set_prop/call_action/raw）、speaker_control 控制小爱音箱；"
                    + "get_device_capabilities / get_device_properties 读取能力树与任意属性，"
                    + "list_rooms / list_sensors 查看房间与传感器，refresh_devices 刷新设备缓存。"
                    + "list_scenes / run_scene 当前宿主场景入口尚未接入，会返回能力不支持错误。"
                    + "设备状态来自米家 App 本机桥接，不经过小米云 API。";

    private McpJsonRpc() {}

    /**
     * 调度一条 JSON-RPC 请求。
     * @param requestJson 请求文本
     * @param registry    工具注册表
     * @param backend     后端适配（设备/控制/场景等）
     * @return 应答 JSON 文本；通知（无 id）返回 null（不回包）
     */
    public static String dispatch(String requestJson, McpRegistry registry, McpBackend backend) {
        Object parsed;
        try {
            parsed = MiniJson.parse(requestJson);
        } catch (Throwable t) {
            return MiniJson.write(error(null, McpException.CODE_PARSE, "请求 JSON 解析失败: " + t.getMessage()));
        }
        Map<String, Object> req = MiniJson.asMap(parsed);
        if (req == null) {
            return MiniJson.write(error(null, McpException.CODE_PARSE, "请求必须是 JSON 对象"));
        }
        // 通知：无 id 字段，按 MCP 约定不回包。
        if (!req.containsKey("id")) return null;
        Object id = req.get("id");
        String method = MiniJson.asString(req.get("method"), "");
        Map<String, Object> params = MiniJson.asMap(req.get("params"));

        Object result;
        try {
            switch (method) {
                case "initialize":
                    result = initialize(params);
                    break;
                case "ping":
                    result = ping();
                    break;
                case "tools/list":
                    result = toolsList(registry);
                    break;
                case "tools/call":
                    result = toolsCall(registry, backend, params);
                    break;
                default:
                    throw new McpException(McpException.CODE_METHOD_NOT_FOUND, "未知方法: " + method);
            }
        } catch (McpException e) {
            return MiniJson.write(error(id, e.code, e.getMessage()));
        } catch (Throwable t) {
            return MiniJson.write(error(id, McpException.CODE_BACKEND_FAILED,
                    t.getMessage() == null ? t.toString() : t.getMessage()));
        }
        return MiniJson.write(ok(id, result));
    }

    /** 协商协议版本：客户端请求的版本受支持则回显，否则回本服务最新支持的版本。 */
    static String negotiateVersion(Map<String, Object> params) {
        String requested = params == null ? "" : MiniJson.asString(params.get("protocolVersion"), "");
        if (requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested)) return requested;
        return PROTOCOL_VERSION;
    }

    private static Map<String, Object> initialize(Map<String, Object> params) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("protocolVersion", negotiateVersion(params));
        Map<String, Object> caps = new LinkedHashMap<>();
        Map<String, Object> toolsCap = new LinkedHashMap<>();
        toolsCap.put("listChanged", false);
        caps.put("tools", toolsCap);
        o.put("capabilities", caps);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("name", SERVER_NAME);
        info.put("version", SERVER_VERSION);
        o.put("serverInfo", info);
        o.put("instructions", INSTRUCTIONS);
        return o;
    }

    private static Map<String, Object> ping() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("ok", true);
        return o;
    }

    private static Map<String, Object> toolsList(McpRegistry registry) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("tools", registry == null ? java.util.Collections.emptyList() : registry.definitions());
        return o;
    }

    private static Map<String, Object> toolsCall(McpRegistry registry, McpBackend backend, Map<String, Object> params)
            throws McpException {
        if (params == null) throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少 params");
        String name = MiniJson.asString(params.get("name"), "");
        if (name.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少工具名 name");
        McpTool tool = registry == null ? null : registry.find(name);
        if (tool == null) {
            throw new McpException(McpException.CODE_CAPABILITY_UNSUPPORTED, "未知工具: " + name);
        }
        Map<String, Object> arguments = MiniJson.asMap(params.get("arguments"));
        if (arguments == null) arguments = new LinkedHashMap<>();
        McpResult r = tool.call(backend, arguments);
        if (r.isError) {
            // 工具级失败映射为 JSON-RPC 顶层错误信封（code/message 透传）。
            throw new McpException(r.code == 0 ? McpException.CODE_BACKEND_FAILED : r.code, r.message);
        }
        return r.toMap();
    }

    private static Map<String, Object> ok(Object id, Object result) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("jsonrpc", "2.0");
        o.put("id", id);
        o.put("result", result);
        return o;
    }

    private static Map<String, Object> error(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message == null ? "" : message);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("jsonrpc", "2.0");
        o.put("id", id);
        o.put("error", err);
        return o;
    }
}
