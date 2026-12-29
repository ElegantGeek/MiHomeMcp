package com.elegantgeek.mihomemcp.core.mcp;

import android.content.Context;
import android.os.Looper;

import com.elegantgeek.egm.EgmNetworkAddress;
import com.elegantgeek.egm.EgmNetworkInterface;
import com.elegantgeek.egm.EgmNetworks;
import com.elegantgeek.egm.EgmStatus;
import com.elegantgeek.mihomemcp.core.DeviceStore;
import com.elegantgeek.mihomemcp.core.log.EgLc;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MCP Streamable HTTP 服务生命周期管理（模块进程内单例）。
 *
 * <p>协议层使用 EGM（Elegant Geek MCP Server SDK 0.7.0，AAR），业务工具通过
 * {@code @EgmTool} 注册在 {@code EgmTools}，执行仍复用 Java 侧
 * {@link McpProviderBackend} 与米家中继链路；日志统一写入 EGLC。</p>
 *
 * <p>宿主状态查询走 EGM {@code EgmStatus}（含 raw JSON 里的 toolCount /
 * concurrentRequests / maxConcurrent / uptimeMs / capabilities），不作为 MCP 工具暴露；
 * 配置 JSON 同步输出 EGM 0.7.0 唯一网络字段 {@code network.addresses}。</p>
 */
public final class McpServerManager {

    private static final Object LOCK = new Object();
    private static final String ENGINE_EGM = "egm";
    private static int sPort = 0;
    private static String sEngine = "";
    private static String sEgmVersion = "";
    private static String sLastError = "";
    private static long sStartedAt = 0L;
    private static long sLastCallAt = 0L;
    private static String sLastCall = "";
    private static final AtomicInteger sCalls = new AtomicInteger(0);

    private McpServerManager() {}

    public static boolean isRunning() {
        return EgmHost.isRunning();
    }

    public static int runningPort() {
        return isRunning() ? EgmHost.port() : 0;
    }

    /** 当前引擎："egm"；未运行为空串。 */
    public static String engine() {
        return isRunning() ? sEngine : "";
    }

    /** 若开关打开且未运行则启动（幂等）。返回是否在运行。 */
    public static boolean ensureStarted(Context ctx) {
        if (ctx == null) return false;
        Context app = ctx.getApplicationContext();
        if (!McpServerConfig.isEnabled(app)) return isRunning();
        return start(app);
    }

    public static boolean start(Context ctx) {
        if (ctx == null) return false;
        final Context app = ctx.getApplicationContext();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // EGM start() 阻塞，禁止主线程；转到后台线程启动
            Thread t = new Thread(() -> start(app), "EgEgmStart");
            t.setDaemon(true);
            t.start();
            return isRunning();
        }
        synchronized (LOCK) {
            if (isRunning()) return true;
            int port = McpServerConfig.port(app);
            List<String> bindAddresses = McpServerConfig.validBindAddresses(app);
            String configuredToken = McpServerConfig.token(app);
            McpRegistry registry = McpRegistry.defaultRegistry();
            McpProviderBackend backend = new McpProviderBackend(app);
            EgmTools.ToolCallListener listener = (name, ok, error, durationMs) ->
                    reportStat(app, "mcp-egm", "tools/call", name == null ? "" : name, ok,
                            error == null ? "" : error, durationMs);

            EgLc.init(app);
            EgLc.event("mcp.start", "start",
                    "starting EGM MCP server port=" + port,
                    "{\"port\":" + port
                            + ",\"network\":{\"addresses\":" + toJsonIps(bindAddresses) + "}"
                            + ",\"engine\":\"egm\"}");

            int actual = EgmHost.start(configuredToken, bindAddresses, port, McpJsonRpc.SERVER_VERSION,
                    McpJsonRpc.INSTRUCTIONS, registry, backend, listener);
            if (actual > 0) {
                // SDK 自动生成（或回读得到）的 token 写回配置，便于下次复制给客户端
                String effective = EgmHost.bearerToken();
                if (effective != null && !effective.isEmpty() && !effective.equals(configuredToken)) {
                    McpServerConfig.setToken(app, effective);
                }
                sPort = actual;
                sEngine = ENGINE_EGM;
                sEgmVersion = EgmHost.version();
                sLastError = "";
                sStartedAt = System.currentTimeMillis();
                String line = now() + " [mcp-egm] 服务已启动 port=" + actual
                        + " engine=egm auth=bearer " + sEgmVersion + "\n";
                try { new DeviceStore(app).appendLogs(line); } catch (Throwable ignored) {}
                EgLc.event("mcp.start", "end", "EGM MCP server started",
                        "{\"port\":" + actual + ",\"engine\":\"egm\",\"network\":{\"addresses\":"
                                + toJsonIps(EgmHost.bindAddresses())
                                + "},\"addrs\":" + toJsonArr(EgmHost.boundAddrs()) + "}");
                return true;
            }
            sLastError = "EGM 启动失败: " + EgmHost.lastError();
            EgmHost.stop();
            sEngine = "";
            sPort = 0;
            sStartedAt = 0L;
            try {
                new DeviceStore(app).appendLogs(now() + " [mcp-egm] " + sLastError + "\n");
            } catch (Throwable ignored) {}
            EgLc.event("mcp.start", "fail", sLastError, "{\"port\":" + port + "}");
            return false;
        }
    }

    private static void reportStat(Context app, String tag, String method, String toolName, boolean ok, String error, long ms) {
        sCalls.incrementAndGet();
        sLastCallAt = System.currentTimeMillis();
        sLastCall = method + (toolName.isEmpty() ? "" : " " + toolName) + " " + (ok ? "ok" : "err");
        try {
            String line = now() + " [" + tag + "] " + method + (toolName.isEmpty() ? "" : " name=" + toolName)
                    + " ok=" + ok + (ok ? "" : " err=" + error) + " " + ms + "ms\n";
            new DeviceStore(app).appendLogs(line);
        } catch (Throwable ignored) {
        }
        try {
            EgLc.event("mcp.tool.call", ok ? "end" : "fail",
                    toolName.isEmpty() ? method : toolName,
                    "{\"tool\":\"" + jsonEscape(toolName) + "\",\"ok\":" + ok
                            + ",\"duration_ms\":" + ms + "}");
        } catch (Throwable ignored) {
        }
    }

    public static void stop(Context ctx) {
        synchronized (LOCK) {
            boolean was = isRunning();
            String oldPort = String.valueOf(runningPort());
            EgmHost.stop();
            sEngine = "";
            sPort = 0;
            sStartedAt = 0L;
            if (was && ctx != null) {
                try {
                    new DeviceStore(ctx.getApplicationContext()).appendLogs(now() + " [mcp-egm] 服务已停止\n");
                } catch (Throwable ignored) {}
                try { EgLc.init(ctx.getApplicationContext()); } catch (Throwable ignored) {}
                EgLc.event("mcp.stop", "end", "EGM MCP server stopped", "{\"port\":" + oldPort + "}");
            }
        }
    }

    /** 端口变更后重启（绑定地址列表从已保存配置读取）。 */
    public static void updateConfigAndRestart(Context ctx, int port) {
        Context app = ctx.getApplicationContext();
        McpServerConfig.setPort(app, port);
        boolean wasRunning = isRunning();
        stop(app);
        if (wasRunning || McpServerConfig.isEnabled(app)) start(app);
    }

    /** 组装 EGM EgmStatus 全量快照对象（含 raw JSON 中未建模字段）。 */
    private static JSONObject buildEgmStatus(boolean running, int port, List<String> activeAddrs) {
        JSONObject egm = new JSONObject();
        try {
            EgmStatus st = running ? EgmHost.statusSnapshot() : null;
            JSONObject raw = null;
            if (st != null && st.getRaw() != null && !st.getRaw().trim().isEmpty()) {
                try { raw = new JSONObject(st.getRaw()); } catch (Throwable ignored) {}
            }
            List<String> addrs = st != null && st.getAddrs() != null ? st.getAddrs() : Collections.emptyList();
            List<String> tools = st != null && st.getTools() != null ? st.getTools() : Collections.emptyList();
            int actualPort = st != null && st.getPort() != null ? st.getPort() : port;
            String addr = st != null && st.getAddr() != null ? st.getAddr() : "";
            String path = st != null && st.getPath() != null && !st.getPath().isEmpty()
                    ? st.getPath() : EgmHost.SERVER_PATH;
            egm.put("running", st != null && st.getRunning());
            egm.put("status", raw != null ? raw.optString("status", st != null && st.getRunning() ? "running" : "stopped")
                    : (st != null && st.getRunning() ? "running" : "stopped"));
            egm.put("name", raw != null ? raw.optString("name", EgmHost.SERVER_NAME) : EgmHost.SERVER_NAME);
            egm.put("version", raw != null ? raw.optString("version", McpJsonRpc.SERVER_VERSION) : McpJsonRpc.SERVER_VERSION);
            egm.put("transport", raw != null ? raw.optString("transport", "streamable-http") : "streamable-http");
            egm.put("addr", addr);
            egm.put("port", actualPort);
            egm.put("addrs", new JSONArray(addrs));
            egm.put("path", path);
            egm.put("tools", new JSONArray(tools));
            egm.put("toolCount", raw != null ? raw.optInt("toolCount", tools.size()) : tools.size());
            egm.put("concurrentRequests", raw != null ? raw.optInt("concurrentRequests", 0) : 0);
            egm.put("maxConcurrent", raw != null ? raw.optInt("maxConcurrent", EgmHost.MAX_CONCURRENT)
                    : EgmHost.MAX_CONCURRENT);
            egm.put("uptimeMs", raw != null ? raw.optLong("uptimeMs", 0L) : 0L);
            JSONObject caps = raw != null ? raw.optJSONObject("capabilities") : null;
            egm.put("capabilities", caps != null ? caps : new JSONObject());
            egm.put("raw", st != null && st.getRaw() != null ? st.getRaw() : "");
            if (st == null && activeAddrs != null) {
                // 未运行时也提供实际绑定地址预测，便于面板/接口读取。
                egm.put("addrs", new JSONArray(activeAddrs));
            }
        } catch (Throwable ignored) {
        }
        return egm;
    }

    public static JSONObject status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            Context app = ctx.getApplicationContext();
            boolean running = isRunning();
            List<String> savedAddrs = McpServerConfig.validBindAddresses(app);
            List<String> activeAddrs = running ? EgmHost.bindAddresses() : savedAddrs;
            int p = running ? runningPort() : McpServerConfig.port(app);
            JSONObject egm = buildEgmStatus(running, p, activeAddrs);
            o.put("running", running);
            o.put("port", p);
            o.put("bind_addresses", new JSONArray(activeAddrs));
            o.put("network", McpServerConfig.networkJson(activeAddrs));
            o.put("engine", running ? ENGINE_EGM : "");
            o.put("egm_version", EgmHost.version());
            o.put("server_version", McpJsonRpc.SERVER_VERSION);
            o.put("enabled", McpServerConfig.isEnabled(app));
            o.put("started_at", sStartedAt);
            o.put("calls", sCalls.get());
            o.put("last_call_at", sLastCallAt);
            o.put("last_call", sLastCall);
            o.put("last_error", sLastError);
            o.put("log_backend", "eglc");
            o.put("addr", egm.optString("addr", ""));
            o.put("path", egm.optString("path", EgmHost.SERVER_PATH));
            o.put("tools", egm.optJSONArray("tools"));
            o.put("tool_count", egm.optInt("toolCount", 0));
            o.put("concurrent_requests", egm.optInt("concurrentRequests", 0));
            o.put("max_concurrent", egm.optInt("maxConcurrent", EgmHost.MAX_CONCURRENT));
            o.put("uptime_ms", egm.optLong("uptimeMs", 0L));
            o.put("capabilities", egm.optJSONObject("capabilities"));
            o.put("egm_status", egm);
            if (running) o.put("bound_addrs", new JSONArray(EgmHost.boundAddrs()));
            JSONArray urls = new JSONArray();
            if (running) {
                for (String u : urlsFromAddrs(EgmHost.boundAddrs())) urls.put(u);
            } else {
                for (String u : endpointUrls(savedAddrs, p)) urls.put(u);
            }
            o.put("urls", urls);
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 本机可选网卡与地址（EgmNetworks.list()，供设置面板勾选；仅 IPv4，已过滤不可选地址）。 */
    public static JSONArray networkInterfaces() {
        JSONArray list = new JSONArray();
        try {
            for (EgmNetworkInterface ni : EgmNetworks.INSTANCE.list()) {
                if (ni == null) continue;
                JSONObject io = new JSONObject();
                io.put("name", ni.getName());
                io.put("display_name", ni.getDisplayName());
                JSONArray arr = new JSONArray();
                if (ni.getAddresses() != null) {
                    for (EgmNetworkAddress a : ni.getAddresses()) {
                        if (a == null) continue;
                        JSONObject ao = new JSONObject();
                        ao.put("address", a.getAddress());
                        ao.put("interface_name", a.getInterfaceName());
                        ao.put("display_name", a.getDisplayName());
                        arr.put(ao);
                    }
                }
                io.put("addresses", arr);
                list.put(io);
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    /** 本机可选 IPv4 字面量（统一取 SDK EgmNetworks.list()，127.0.0.1 与其它地址同构、普通列出）。 */
    public static List<String> localIpv4() {
        List<String> out = new ArrayList<>();
        for (EgmNetworkAddress a : allAddresses()) {
            out.add(a.getAddress());
        }
        return out;
    }

    /** 本机可选网卡地址（IPv4，EgmNetworks.list() 已过滤未指定/链路本地/组播/广播；不特殊标记 127.0.0.1）。 */
    private static List<EgmNetworkAddress> allAddresses() {
        List<EgmNetworkAddress> out = new ArrayList<>();
        try {
            for (EgmNetworkInterface ni : EgmNetworks.INSTANCE.list()) {
                if (ni == null) continue;
                for (EgmNetworkAddress a : ni.getAddresses()) {
                    if (a != null) out.add(a);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 把 SDK 回读的绑定地址（host:port）转为端点 URL；不额外拼回环。 */
    private static List<String> urlsFromAddrs(List<String> addrs) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (addrs != null) {
            for (String addr : addrs) {
                if (addr == null || addr.trim().isEmpty()) continue;
                out.add("http://" + addr.trim() + EgmHost.SERVER_PATH);
            }
        }
        return new ArrayList<>(out);
    }

    private static List<String> endpointUrls(List<String> ips, int port) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (ips != null) {
            for (String ip : ips) {
                if (ip == null || ip.isEmpty() || "0.0.0.0".equals(ip)) continue;
                out.add("http://" + ip + ":" + port + EgmHost.SERVER_PATH);
            }
        }
        return new ArrayList<>(out);
    }

    /** 服务可访问端点：运行中取 SDK 实际绑定地址；未运行按勾选的具体 IPv4 预测。 */
    public static List<String> serverUrls(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (isRunning()) return urlsFromAddrs(EgmHost.boundAddrs());
        int p = McpServerConfig.port(app);
        return endpointUrls(McpServerConfig.validBindAddresses(app), p);
    }

    /**
     * SDK 0.7.0 内置 EgmClientPrompt（极简四段：固定头 + 端点 + 单独端口行 + Authorization）。
     * 运行中取 server 实例；未运行走 SDK 纯函数重载（无模式参数），端点只列勾选的具体 IPv4，
     * 不自动追加任何地址（含 127.0.0.1），不出现 0.0.0.0。
     */
    public static String buildAiConfig(Context ctx) {
        Context app = ctx.getApplicationContext();
        String running = EgmHost.clientPrompt();
        if (running != null) return running;
        try {
            int port = isRunning() ? runningPort() : McpServerConfig.port(app);
            String token = McpServerConfig.token(app);
            List<String> addrs = new ArrayList<>();
            for (String ip : McpServerConfig.validBindAddresses(app)) {
                if (ip == null || ip.isEmpty() || "0.0.0.0".equals(ip)) continue;
                addrs.add(ip + ":" + port);
            }
            return com.elegantgeek.egm.EgmClientPrompt.build(addrs, port, EgmHost.SERVER_PATH, token);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String toJsonIps(List<String> ips) {
        JSONArray arr = new JSONArray();
        if (ips != null) for (String s : ips) arr.put(s);
        return arr.toString();
    }

    private static String toJsonArr(List<String> vals) {
        JSONArray arr = new JSONArray();
        if (vals != null) for (String s : vals) arr.put(s);
        return arr.toString();
    }

    private static String jsonEscape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String now() {
        return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
    }
}
