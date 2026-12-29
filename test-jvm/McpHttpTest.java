import com.elegantgeek.mihomemcp.core.http.McpHttpServer;
import com.elegantgeek.mihomemcp.core.mcp.*;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** JVM 侧自测：Streamable HTTP 传输层 + JSON-RPC 内核 + 8 个工具。不依赖 Android。 */
public class McpHttpTest {

    static class StubBackend implements McpBackend {
        Map<String, Object> lastControlArgs;
        String lastAction;
        public List<McpDeviceView> listDevices(String scope, String room) {
            List<McpDeviceView> out = new ArrayList<>();
            McpDeviceView d = new McpDeviceView();
            d.id = "1001"; d.name = "示例灯具A"; d.room = "示例房间A"; d.kind = "light"; d.online = true; d.on = true; d.summary = "开 亮度80";
            McpDeviceView s = new McpDeviceView();
            s.id = "1002"; s.name = "示例传感器B"; s.room = "示例房间B"; s.kind = "sensor"; s.online = true; s.isSensor = true; s.summary = "温度 24.5℃";
            if (room == null || room.isEmpty() || "示例房间A".equals(room)) out.add(d);
            if (room == null || room.isEmpty() || "示例房间B".equals(room)) out.add(s);
            return out;
        }
        public McpStateView getState(String id) throws McpException {
            if (!"1001".equals(id)) throw new McpException(McpException.CODE_DEVICE_NOT_FOUND, "设备不存在: " + id);
            McpStateView s = new McpStateView();
            s.online = true; s.on = true; s.brightness = 80; s.summary = "开 亮度80"; s.source = "live";
            return s;
        }
        public McpControlResult control(String id, String action, Map<String, Object> args) {
            lastControlArgs = args; lastAction = action;
            McpControlResult r = new McpControlResult();
            r.ok = true; r.action = action; r.reply = "已执行 " + action; r.verified = true;
            return r;
        }
        public List<String> listRooms() { return Arrays.asList("示例房间A", "示例房间B"); }
        public List<McpSceneView> listScenes() throws McpException { throw new McpException(McpException.CODE_CAPABILITY_UNSUPPORTED, "未接入"); }
        public McpControlResult runScene(String idOrName) { McpControlResult r = new McpControlResult(); r.unsupported = true; r.error = "未接入"; return r; }
        public McpControlResult refreshDevices() { McpControlResult r = new McpControlResult(); r.ok = true; r.reply = "已刷新"; return r; }
        public List<McpSensorView> listSensors(String room) { return new ArrayList<>(); }
        public Map<String, Object> capabilities(String id) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("hasController", true);
            m.put("properties", new ArrayList<>());
            m.put("actions", new ArrayList<>());
            return m;
        }
        public McpControlResult speaker(String id, String action, Map<String, Object> args) {
            lastControlArgs = args; lastAction = action;
            McpControlResult r = new McpControlResult();
            r.ok = true; r.action = action; r.reply = "已执行 " + action + (args != null && args.containsKey("query") ? " " + args.get("query") : "");
            return r;
        }
    }

    static int pass = 0, fail = 0;
    static void check(String name, boolean ok, String detail) {
        if (ok) { pass++; System.out.println("PASS " + name); }
        else { fail++; System.out.println("FAIL " + name + " :: " + detail); }
    }

    static class Resp { int status; String body; String ctype; Map<String, List<String>> headers; }

    static Resp http(int port, String method, String path, String auth, String body, String origin) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(3000); c.setReadTimeout(8000);
        if (auth != null) c.setRequestProperty("Authorization", "Bearer " + auth);
        if (origin != null) c.setRequestProperty("Origin", origin);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "application/json, text/event-stream");
            c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        }
        Resp r = new Resp();
        r.status = c.getResponseCode();
        r.ctype = c.getContentType();
        r.headers = c.getHeaderFields();
        InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        r.body = sb.toString();
        return r;
    }

    static Resp raw(int port, String reqText) throws Exception {
        java.net.Socket s = new java.net.Socket("127.0.0.1", port);
        s.setSoTimeout(5000);
        s.getOutputStream().write(reqText.getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096]; int n;
        try { while ((n = s.getInputStream().read(buf)) > 0) bos.write(buf, 0, n); } catch (Exception ignored) {}
        s.close();
        String all = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        Resp r = new Resp();
        int sp = all.indexOf(' ');
        r.status = Integer.parseInt(all.substring(sp + 1, sp + 4));
        r.body = all;
        return r;
    }

    public static void main(String[] args) throws Exception {
        String AUTH = java.util.UUID.randomUUID().toString().replace("-", "");
        StubBackend stub = new StubBackend();
        McpRegistry reg = McpRegistry.defaultRegistry();
        final int[] rpcCount = {0};
        McpHttpHandler h = new McpHttpHandler(AUTH, reg, stub, (m, t, ok, e, ms) -> rpcCount[0]++);
        McpHttpServer srv = new McpHttpServer(0, "127.0.0.1", h, null);
        srv.start();
        int port = srv.getPort();
        System.out.println("server on " + port + " tools=" + reg.listTools().size());

        // 1. 未鉴权
        Resp r = http(port, "POST", "/mcp", null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", null);
        check("no-auth-401", r.status == 401, "status=" + r.status + " body=" + r.body);
        r = http(port, "POST", "/mcp", "wrong", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", null);
        check("bad-auth-401", r.status == 401, "status=" + r.status);

        // 2. initialize 版本协商
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"0\"}}}", null);
        Map<String, Object> m = MiniJson.asMap(MiniJson.parse(r.body));
        Map<String, Object> res = MiniJson.asMap(m.get("result"));
        check("init-200", r.status == 200 && res != null, "status=" + r.status + " body=" + r.body);
        check("init-echo-version", res != null && "2025-03-26".equals(res.get("protocolVersion")), String.valueOf(res));
        Map<String, Object> si = MiniJson.asMap(res.get("serverInfo"));
        check("init-server-name", si != null && "mihome-mcp".equals(si.get("name")) && "1.0.0".equals(si.get("version")), String.valueOf(si));
        check("init-instructions", res != null && String.valueOf(res.get("instructions")).contains("list_devices"), "");
        check("ctype-json", r.ctype != null && r.ctype.contains("application/json"), String.valueOf(r.ctype));

        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2099-01-01\"}}", null);
        Map<String, Object> res2 = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(r.body)).get("result"));
        check("init-fallback-version", "2025-06-18".equals(res2.get("protocolVersion")), String.valueOf(res2));

        // 3. 通知 -> 202 空体
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", null);
        check("notify-202", r.status == 202 && (r.body == null || r.body.isEmpty()), "status=" + r.status + " body=" + r.body);

        // 4. ping
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}", null);
        check("ping-200", r.status == 200 && r.body.contains("\"ok\":true"), r.body);

        // 5. tools/list
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}", null);
        Map<String, Object> listRes = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(r.body)).get("result"));
        List<?> tools = (List<?>) listRes.get("tools");
        check("tools-list-10", r.status == 200 && tools != null && tools.size() == 10, "size=" + (tools == null ? -1 : tools.size()));
        StringBuilder names = new StringBuilder();
        for (Object t : tools) { Map<String, Object> tm = MiniJson.asMap(t); names.append(tm.get("name")).append(','); if (tm.get("inputSchema") == null || tm.get("description") == null) fail++; }
        check("tools-have-schema", names.toString().equals("list_devices,get_device_state,control_device,list_rooms,list_scenes,run_scene,refresh_devices,list_sensors,"), names.toString());

        // 6. tools/call list_devices
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"list_devices\",\"arguments\":{\"room\":\"示例房间B\"}}}", null);
        Map<String, Object> callRes = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(r.body)).get("result"));
        check("call-list_devices", r.status == 200 && callRes != null && Boolean.FALSE.equals(callRes.get("isError")), r.body);
        Map<String, Object> sc = callRes == null ? null : MiniJson.asMap(callRes.get("structuredContent"));
        check("list_devices-filter-room", sc != null && Long.valueOf(1L).equals(asLong(sc.get("count"))), String.valueOf(sc));
        check("list_devices-content", callRes != null && String.valueOf(callRes.get("content")).contains("示例传感器B"), String.valueOf(callRes));

        // 7. control_device：中文同义词 + 亮度钳制
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"control_device\",\"arguments\":{\"id\":\"1001\",\"action\":\"打开\"}}}", null);
        check("control-cn-action", r.status == 200 && "on".equals(stub.lastAction), "action=" + stub.lastAction + " body=" + r.body);
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"control_device\",\"arguments\":{\"id\":\"1001\",\"action\":\"brightness\",\"value\":150}}}", null);
        check("control-brightness-clamp", "brightness".equals(stub.lastAction) && stub.lastControlArgs != null && Long.valueOf(100L).equals(asLong(stub.lastControlArgs.get("value"))), String.valueOf(stub.lastControlArgs));

        // 8. 未知工具 & 缺参数
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\",\"params\":{\"name\":\"nope\",\"arguments\":{}}}", null);
        Map<String, Object> er = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(r.body)).get("error"));
        check("unknown-tool-32002", er != null && Long.valueOf(-32002L).equals(asLong(er.get("code"))), r.body);
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"get_device_state\",\"arguments\":{}}}", null);
        er = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(r.body)).get("error"));
        check("missing-id-32602", er != null && Long.valueOf(-32602L).equals(asLong(er.get("code"))), r.body);

        // 9. list_scenes 能力不支持
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"list_scenes\",\"arguments\":{}}}", null);
        er = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(r.body)).get("error"));
        check("list_scenes-32002", er != null && Long.valueOf(-32002L).equals(asLong(er.get("code"))), r.body);

        // 10. 方法级
        r = http(port, "GET", "/mcp", AUTH, null, null);
        check("get-405", r.status == 405, "status=" + r.status);
        r = http(port, "DELETE", "/mcp", AUTH, null, null);
        check("delete-200", r.status == 200, "status=" + r.status);
        r = http(port, "POST", "/other", AUTH, "{}", null);
        check("other-404", r.status == 404, "status=" + r.status);
        r = http(port, "POST", "/mcp", AUTH, "not-json", null);
        check("bad-json-400", r.status == 400 && r.body.contains("-32700"), r.status + " " + r.body);
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"nope\"}", null);
        er = MiniJson.asMap(MiniJson.asMap(MiniJson.parse(r.body)).get("error"));
        check("unknown-method-32601", er != null && Long.valueOf(-32601L).equals(asLong(er.get("code"))), r.body);

        // 11. Origin 校验
        String evilBody = "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"ping\"}";
        Resp rawEvil = raw(port, "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nOrigin: https://evil.example\r\nAuthorization: Bearer " + AUTH + "\r\nContent-Type: application/json\r\nContent-Length: " + evilBody.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + evilBody);
        check("origin-evil-403", rawEvil.status == 403, "status=" + rawEvil.status + " " + rawEvil.body.substring(0, Math.min(80, rawEvil.body.length())));
        Resp rawChunked = raw(port, "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + AUTH + "\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n" + Integer.toHexString(evilBody.getBytes(StandardCharsets.UTF_8).length) + "\r\n" + evilBody + "\r\n0\r\n\r\n");
        check("chunked-body-200", rawChunked.status == 200 && rawChunked.body.contains("\"ok\":true"), "status=" + rawChunked.status + " " + rawChunked.body.substring(0, Math.min(120, rawChunked.body.length())));
        r = http(port, "POST", "/mcp", AUTH, "{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"ping\"}", "http://localhost:6274");
        check("origin-localhost-200", r.status == 200, "status=" + r.status);

        // 12. 批量
        r = http(port, "POST", "/mcp", AUTH, "[{\"jsonrpc\":\"2.0\",\"id\":14,\"method\":\"ping\"},{\"jsonrpc\":\"2.0\",\"id\":15,\"method\":\"tools/list\"}]", null);
        List<?> arr = MiniJson.asList(MiniJson.parse(r.body));
        check("batch-array", r.status == 200 && arr != null && arr.size() == 2, "status=" + r.status + " body=" + r.body.substring(0, Math.min(120, r.body.length())));

        // 13. 统计回调
        check("stats-called", rpcCount[0] >= 10, "count=" + rpcCount[0]);

        // 14. 端口被占用时 start 抛错，stop 后端口释放
        McpHttpServer s2 = new McpHttpServer(port, "127.0.0.1", h, null);
        boolean threw = false;
        try { s2.start(); } catch (IOException e) { threw = true; }
        check("port-conflict-throws", threw, "no exception");
        srv.stop();
        check("stopped", !srv.isRunning(), "");
        McpHttpServer s3 = new McpHttpServer(port, "127.0.0.1", h, null);
        boolean rebind = true;
        try { s3.start(); } catch (IOException e) { rebind = false; }
        check("rebind-after-stop", rebind, "");
        s3.stop();

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        if (fail > 0) System.exit(1);
    }

    static Long asLong(Object o) {
        if (o instanceof Number) return ((Number) o).longValue();
        return null;
    }
}
