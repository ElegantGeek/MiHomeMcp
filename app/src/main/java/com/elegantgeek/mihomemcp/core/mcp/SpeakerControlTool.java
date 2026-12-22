package com.elegantgeek.mihomemcp.core.mcp;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 小爱音箱统一原生控制器：点歌/播放控制/音量/TTS（米家内嵌小爱 SDK mico）。 */
public class SpeakerControlTool implements McpTool {

    @Override public String name() { return "speaker_control"; }

    @Override public String description() {
        return "小爱音箱原生控制器：点歌（play_song + query）、播放控制（play/pause/stop/next/prev/toggle）、"
                + "音量（set_volume + volume）、播报（tts + text）。id 可传设备 id 或“示例房间A小爱音箱”这类唯一名称。";
    }

    @Override public Map<String, Object> inputSchema() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", ListDevicesTool.schemaProp("string", "音箱设备 id 或唯一名称（必填）"));
        props.put("action", ListDevicesTool.schemaProp("string",
                "play_song/play/pause/stop/next/prev/toggle/set_volume/tts（必填）"));
        props.put("query", ListDevicesTool.schemaProp("string", "歌名/歌手/关键词（play_song 用）"));
        props.put("text", ListDevicesTool.schemaProp("string", "播报文本（tts 用）"));
        props.put("volume", ListDevicesTool.schemaProp("number", "音量 0-100（set_volume 用，也可用 value）"));
        props.put("value", ListDevicesTool.schemaProp("number", "音量 0-100（set_volume 的另一种写法）"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        schema.put("required", java.util.Collections.singletonList("id"));
        return schema;
    }

    private static String normalize(String raw) {
        String a = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        switch (a) {
            case "点歌": case "放歌": case "放一首歌": case "播放音乐": case "play_music": return "play_song";
            case "播放": return "play";
            case "暂停": return "pause";
            case "停止": return "stop";
            case "下一首": case "next_song": return "next";
            case "上一首": case "prev_song": case "previous": return "prev";
            case "切换": return "toggle";
            case "音量": case "volume": return "set_volume";
            case "播报": case "说话": case "speak": return "tts";
            default: return a;
        }
    }

    @Override
    public McpResult call(McpBackend backend, Map<String, Object> args) throws McpException {
        String id = MiniJson.asString(MiniJson.get(args, "id"), "").trim();
        if (id.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少音箱设备 id 或名称");
        String action = normalize(MiniJson.asString(MiniJson.get(args, "action"), ""));
        if (action.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "缺少 action");
        Map<String, Object> callArgs = new LinkedHashMap<>();
        switch (action) {
            case "play_song": {
                String q = MiniJson.asString(MiniJson.get(args, "query"), "").trim();
                if (q.isEmpty()) q = MiniJson.asString(MiniJson.get(args, "text"), "").trim();
                if (q.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "play_song 需要 query（歌名/关键词）");
                callArgs.put("query", q);
                break;
            }
            case "set_volume": {
                Object v = args.containsKey("volume") ? args.get("volume") : args.get("value");
                int vol = MiniJson.asInt(v, -1);
                if (vol < 0 || vol > 100) throw new McpException(McpException.CODE_INVALID_PARAMS, "set_volume 需要 0-100 的 volume");
                callArgs.put("volume", vol);
                break;
            }
            case "tts": {
                String text = MiniJson.asString(MiniJson.get(args, "text"), "").trim();
                if (text.isEmpty()) text = MiniJson.asString(MiniJson.get(args, "query"), "").trim();
                if (text.isEmpty()) throw new McpException(McpException.CODE_INVALID_PARAMS, "tts 需要 text");
                callArgs.put("text", text);
                break;
            }
            default:
                break;
        }
        McpControlResult r = backend.speaker(id, action, callArgs);
        Map<String, Object> structured = new LinkedHashMap<>(r.toMap());
        if (r.interrupted) return McpResult.error(McpException.CODE_BACKEND_FAILED, r.error.isEmpty() ? "请求被中断" : r.error);
        if (!r.ok) {
            int code = r.error.contains("离线") ? McpException.CODE_DEVICE_OFFLINE : McpException.CODE_BACKEND_FAILED;
            return McpResult.error(code, r.error.isEmpty() ? "小爱音箱执行失败" : r.error);
        }
        String reply = r.reply == null || r.reply.isEmpty() ? ("已执行 " + action) : r.reply;
        return McpResult.ok(reply, structured);
    }
}