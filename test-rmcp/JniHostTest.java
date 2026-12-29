package com.elegantgeek.mihomemcp.core.mcp;

import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * host 侧 JNI 联调测试：加载 x86_64 版 libmihome_mcp_rs.so（同一份源码 + jni-bridge feature），
 * 验证 Java 侧 RustMcpServer.backendCall 回调 + rmcp 协议层全链路。
 * 不依赖 Android（跳过需要 Context 的 start()，反射直接调 nativeStart 并注入静态后端）。
 */
public class JniHostTest {

    static class StubBackend implements McpBackend {
        volatile String lastAction;
        volatile Map<String, Object> lastArgs;
        public List<McpDeviceView> listDevices(String scope, String room) {
            List<McpDeviceView> out = new ArrayList<>();
            McpDeviceView d = new McpDeviceView();
            d.id = "1001"; d.name = "示例灯具A"; d.room = "示例房间A"; d.kind = "light"; d.online = true; d.on = true; d.summary = "开 亮度80";
            out.add(d);
            return out;
        }
        public McpStateView getState(String id) throws McpException {
            McpStateView s = new McpStateView();
            s.online = true; s.on = true; s.brightness = 80; s.summary = "开 亮度80"; s.source = "live";
            return s;
        }
        public McpControlResult control(String id, String action, Map<String, Object> args) {
            lastAction = action; lastArgs = args;
            McpControlResult r = new McpControlResult();
            r.ok = true; r.action = action; r.reply = "已执行 " + action; r.verified = true;
            return r;
        }
        public List<String> listRooms() { return Arrays.asList("示例房间A", "示例房间B"); }
        public List<McpSceneView> listScenes() throws McpException { throw new McpException(McpException.CODE_CAPABILITY_UNSUPPORTED, "米家本地场景入口尚未接入，暂不支持场景列表"); }
        public McpControlResult runScene(String idOrName) { McpControlResult r = new McpControlResult(); r.unsupported = true; r.error = "未接入"; return r; }
        public McpControlResult refreshDevices() { McpControlResult r = new McpControlResult(); r.ok = true; r.reply = "已刷新"; return r; }
        public List<McpSensorView> listSensors(String room) { return new ArrayList<>(); }
    }

    static int pass = 0, fail = 0;
    static void check(String name, boolean ok, Object detail) {
        if (ok) { pass++; System.out.println("PASS " + name); }
        else { fail++; System.out.println("FAIL " + name + " :: " + detail); }
    }

    static class Resp { int status; String body; }

    static Resp post(int port, String body, String auth) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/mcp").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(3000); c.setReadTimeout(8000);
        if (auth != null) c.setRequestProperty("Authorization", "Bearer " + auth);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json, text/event-stream");
        c.setDoOutput(true);
        c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        Resp r = new Resp();
        r.status = c.getResponseCode();
        InputStream in = r.status >= 400 ? c.getErrorStream() : c.getInputStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            byte[] buf = new byte[4096]; int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        r.body = sb.toString();
        return r;
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        String auth = java.util.UUID.randomUUID().toString().replace("-", "");
        StubBackend backend = new StubBackend();
        AtomicInteger statCount = new AtomicInteger();
        List<String> statLines = Collections.synchronizedList(new ArrayList<>());

        Field f;
        f = RustMcpServer.class.getDeclaredField("sRegistry"); f.setAccessible(true); f.set(null, McpRegistry.defaultRegistry());
        f = RustMcpServer.class.getDeclaredField("sBackend"); f.setAccessible(true); f.set(null, backend);
        f = RustMcpServer.class.getDeclaredField("sStats"); f.setAccessible(true);
        f.set(null, (RustMcpServer.CallStats) (method, tool, ok, err, ms) -> {
            statCount.incrementAndGet();
            statLines.add(method + "|" + tool + "|" + ok + "|" + err);
        });
        check("lib-loaded", RustMcpServer.isAvailable(), RustMcpServer.loadError());

        Method ns = RustMcpServer.class.getDeclaredMethod("nativeStart", String.class, int.class, boolean.class);
        ns.setAccessible(true);
        Method nv = RustMcpServer.class.getDeclaredMethod("nativeVersion"); nv.setAccessible(true);
        Method ne = RustMcpServer.class.getDeclaredMethod("nativeLastError"); ne.setAccessible(true);
        Method nstop = RustMcpServer.class.getDeclaredMethod("nativeStop"); nstop.setAccessible(true);

        int rc = (Integer) ns.invoke(null, auth, port, false);
        check("nativeStart-0", rc == 0, "rc=" + rc + " err=" + ne.invoke(null));
        String ver = String.valueOf(nv.invoke(null));
        check("nativeVersion", ver.contains("rmcp"), ver);
        System.out.println("version: " + ver);

        // 鉴权
        Resp r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", "bad");
        check("bad-auth-401", r.status == 401, r.status + " " + r.body);

        // initialize
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"jni-test\",\"version\":\"0\"}}}", auth);
        Map<String, Object> d = MiniJson.asMap(MiniJson.parse(r.body));
        Map<String, Object> res = d == null ? null : MiniJson.asMap(d.get("result"));
        check("init-echo", res != null && "2025-06-18".equals(res.get("protocolVersion")), r.body);
        check("init-instructions-cn", res != null && String.valueOf(res.get("instructions")).contains("米家设备 MCP 服务"), res == null ? null : res.get("instructions"));

        // 通知
        r = post(port, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", auth);
        check("notify-202", r.status == 202, r.status + " " + r.body);

        // tools/list 与 Java 注册表完全一致
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}", auth);
        d = MiniJson.asMap(MiniJson.parse(r.body));
        res = d == null ? null : MiniJson.asMap(d.get("result"));
        Object tools = res == null ? null : res.get("tools");
        String expected = MiniJson.write(McpRegistry.defaultRegistry().definitions());
        String actual = MiniJson.write(tools);
        boolean same = MiniJson.parse(expected).equals(MiniJson.parse(actual));
        check("tools-list-matches-registry", same, "n=" + (tools instanceof List ? ((List<?>) tools).size() : -1) + "\n  exp=" + expected.substring(0, Math.min(400, expected.length())) + "\n  act=" + actual.substring(0, Math.min(400, actual.length())));

        // tools/call 成功 + 参数归一化（打开→on，brightness 150→100）
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"control_device\",\"arguments\":{\"id\":\"1001\",\"action\":\"打开\",\"brightness\":150}}}", auth);
        d = MiniJson.asMap(MiniJson.parse(r.body));
        res = d == null ? null : MiniJson.asMap(d.get("result"));
        check("call-control-ok", res != null && !Boolean.TRUE.equals(res.get("isError")) && "on".equals(backend.lastAction), r.body);
        Map<String, Object> sc = res == null ? null : MiniJson.asMap(res.get("structuredContent"));
        check("call-control-structured", sc != null && Boolean.TRUE.equals(sc.get("ok")) && "on".equals(sc.get("action")), sc);
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":31,\"method\":\"tools/call\",\"params\":{\"name\":\"control_device\",\"arguments\":{\"id\":\"1001\",\"action\":\"brightness\",\"value\":150}}}", auth);
        d = MiniJson.asMap(MiniJson.parse(r.body));
        res = d == null ? null : MiniJson.asMap(d.get("result"));
        check("call-control-brightness-clamped", res != null && !Boolean.TRUE.equals(res.get("isError")) && "brightness".equals(backend.lastAction) && backend.lastArgs != null && backend.lastArgs.get("value") instanceof Number && ((Number) backend.lastArgs.get("value")).intValue() == 100, r.body + " args=" + backend.lastArgs);

        // 缺参 → -32602
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"get_device_state\",\"arguments\":{}}}", auth);
        d = MiniJson.asMap(MiniJson.parse(r.body));
        Map<String, Object> err = d == null ? null : MiniJson.asMap(d.get("error"));
        check("missing-id-32602", err != null && Integer.valueOf(-32602).equals(((Number) err.get("code")).intValue()), r.body);

        // 未知工具 → -32602
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"nope\",\"arguments\":{}}}", auth);
        d = MiniJson.asMap(MiniJson.parse(r.body));
        err = d == null ? null : MiniJson.asMap(d.get("error"));
        check("unknown-tool-32602", err != null && Integer.valueOf(-32602).equals(((Number) err.get("code")).intValue()), r.body);

        // 能力不支持（业务失败）→ isError 工具结果 + structuredContent
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"list_scenes\",\"arguments\":{}}}", auth);
        d = MiniJson.asMap(MiniJson.parse(r.body));
        res = d == null ? null : MiniJson.asMap(d.get("result"));
        sc = res == null ? null : MiniJson.asMap(res.get("structuredContent"));
        check("list_scenes-isError", res != null && Boolean.TRUE.equals(res.get("isError")) && sc != null && Integer.valueOf(-32002).equals(((Number) sc.get("code")).intValue()), r.body);

        // 统计回调
        check("stats-called", statCount.get() >= 4 && statLines.stream().anyMatch(s -> s.startsWith("tools/call|control_device|true|")), "count=" + statCount + " lines=" + statLines);

        // 并发（验证 JNI 回调多线程 attach）
        final int N = 16;
        final int[] okCount = {0};
        Thread[] ts = new Thread[N];
        for (int i = 0; i < N; i++) {
            ts[i] = new Thread(() -> {
                try {
                    Resp rr = post(port, "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/call\",\"params\":{\"name\":\"list_devices\",\"arguments\":{}}}", auth);
                    Map<String, Object> dd = MiniJson.asMap(MiniJson.parse(rr.body));
                    Map<String, Object> rrres = dd == null ? null : MiniJson.asMap(dd.get("result"));
                    if (rr.status == 200 && rrres != null && !Boolean.TRUE.equals(rrres.get("isError"))) synchronized (okCount) { okCount[0]++; }
                } catch (Throwable ignored) {}
            });
            ts[i].start();
        }
        for (Thread t : ts) t.join();
        check("concurrent-16-jni", okCount[0] == N, okCount[0] + "/" + N);

        // 停止后端口释放
        nstop.invoke(null);
        Thread.sleep(300);
        boolean released;
        try (ServerSocket ss = new ServerSocket()) {
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("127.0.0.1", port));
            released = true;
        } catch (IOException e) { released = false; }
        check("stop-releases-port", released, "port=" + port);

        // 失败后再次启动（同进程重启）
        rc = (Integer) ns.invoke(null, auth, port, false);
        check("restart-0", rc == 0, "rc=" + rc + " err=" + ne.invoke(null));
        r = post(port, "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"tools/call\",\"params\":{\"name\":\"list_devices\",\"arguments\":{}}}", auth);
        check("restart-call-ok", r.status == 200 && r.body.contains("示例灯具A"), r.status + " " + r.body.substring(0, Math.min(160, r.body.length())));
        nstop.invoke(null);

        System.out.println("RESULT pass=" + pass + " fail=" + fail);
        System.exit(fail == 0 ? 0 : 1);
    }
}
