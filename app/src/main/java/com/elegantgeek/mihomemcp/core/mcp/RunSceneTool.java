package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 执行米家本地场景/自动化。场景入口未接入时返回能力不支持（-32002）。 */
public class RunSceneTool implements McpTool {

    @Override public String name() { return "run_scene"; }

    @Override public String description() { return "按 id 或名称执行米家场景；当前宿主场景入口尚未接入，调用会返回能力不支持错误。"; }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", ListDevicesTool.schemaProp("string", "场景 id（与 name 二选一）"));
        props.put("name", ListDevicesTool.schemaProp("string", "场景名称（与 id 二选一）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        return schema;
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        String id = MiniJson.asString(MiniJson.get(args, "id"), "").trim();
        String name = MiniJson.asString(MiniJson.get(args, "name"), "").trim();
        if (id.isEmpty() && name.isEmpty()) {
            throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少场景 id 或名称");
        }
        McpControlResult r = backend.runScene(id.isEmpty() ? name : id);
        Map<String, Object> structured = new LinkedHashMap<>(r.toMap());
        if (r.unsupported || !r.ok) {
            return McpResult.error(McpException.CODE_CAPABILITY_UNSUPPORTED,
                    r.error.isEmpty() ? "米家本地场景入口尚未探测到，暂不支持执行场景" : r.error);
        }
        return McpResult.ok(r.reply.isEmpty() ? "场景已执行" : r.reply, structured);
    }
}
