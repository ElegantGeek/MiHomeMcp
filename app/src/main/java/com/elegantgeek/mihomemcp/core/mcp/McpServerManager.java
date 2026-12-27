package com.elegantgeek.mihomemcp.core.mcp;

import android.content.Context;
import android.os.Looper;

import com.elegantgeek.egm.EgmNetworkAddress;
import com.elegantgeek.egm.EgmNetworkInterface;
import com.elegantgeek.egm.EgmNetworks;
import com.elegantgeek.mihomemcp.core.DeviceStore;
import com.elegantgeek.mihomemcp.core.log.EgLc;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MCP Streamable HTTP 服务生命周期管理（模块进程内单例）。
 *
 * <p>协议层使用 EGM（Elegant Geek MCP Server SDK 0.4.0，AAR），业务工具通过
 * {@code @EgmTool} 注册在 {@code EgmTools}，执行仍复用 Java 侧
 * {@link McpProviderBackend} 与米家中继链路；日志统一写入 EGLC。</p>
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

    /** 配置模式解析后的实际生效模式：selected 但未勾选任何合法地址时退化为 loopback。 */
    public static String resolveEffectiveMode(Context ctx) {
        String configured = McpServerConfig.networkMode(ctx);
        if (McpServerConfig.MODE_SELECTED.equals(configured)
                && McpServerConfig.validSelectedIps(ctx).isEmpty()) {
            return McpServerConfig.MODE_LOOPBACK;
        }
        return configured;
    }

    /** 配置为 selected 但未勾选任何合法地址（退化为仅回环）。 */
    public static boolean isNetworkDegraded(Context ctx) {
        return McpServerConfig.MODE_SELECTED.equals(McpServerConfig.networkMode(ctx))
                && McpServerConfig.validSelectedIps(ctx).isEmpty();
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
            String configuredMode = McpServerConfig.networkMode(app);
            List<String> savedIps = McpServerConfig.validSelectedIps(app);
            String mode = resolveEffectiveMode(app);
            boolean degraded = McpServerConfig.MODE_SELECTED.equals(configuredMode)
                    && McpServerConfig.MODE_LOOPBACK.equals(mode);
            List<String> selectedIps = McpServerConfig.MODE_SELECTED.equals(mode)
                    ? savedIps : new ArrayList<>();
            String configuredToken = McpServerConfig.token(app);
            McpRegistry registry = McpRegistry.defaultRegistry();
            McpProviderBackend backend = new McpProviderBackend(app);
            EgmTools.ToolCallListener listener = (name, ok, error, durationMs) ->
                    reportStat(app, "mcp-egm", "tools/call", name == null ? "" : name, ok,
                            error == null ? "" : error, durationMs);

            EgLc.init(app);
            EgLc.event("mcp.start", "start",
                    "starting EGM MCP server mode=" + mode + " port=" + port,
                    "{\"port\":" + port + ",\"configured_mode\":\"" + configuredMode
                            + "\",\"network_mode\":\"" + mode
                            + "\",\"selected_ips\":" + toJsonIps(selectedIps)
                            + ",\"degraded\":" + degraded + ",\"engine\":\"egm\"}");

            int actual = EgmHost.start(configuredToken, mode, selectedIps, port, McpJsonRpc.SERVER_VERSION,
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
                String boundMode = EgmHost.effectiveMode();
                String line = now() + " [mcp-egm] 服务已启动 mode=" + boundMode + " port=" + actual
                        + " engine=egm auth=bearer " + sEgmVersion + "\n";
                try { new DeviceStore(app).appendLogs(line); } catch (Throwable ignored) {}
                EgLc.event("mcp.start", "end", "EGM MCP server started",
                        "{\"port\":" + actual + ",\"engine\":\"egm\",\"network_mode\":\"" + boundMode
                                + "\",\"selected_ips\":" + toJsonIps(EgmHost.effectiveSelectedIps())
                                + ",\"addrs\":" + toJsonArr(EgmHost.boundAddrs()) + "}");
                return true;
            }
            sLastError = "EGM 启动失败: " + EgmHost.lastError();
            EgmHost.stop();
            sEngine = "";
            sPort = 0;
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
            if (was && ctx != null) {
                try {
                    new DeviceStore(ctx.getApplicationContext()).appendLogs(now() + " [mcp-egm] 服务已停止\n");
                } catch (Throwable ignored) {}
                try { EgLc.init(ctx.getApplicationContext()); } catch (Throwable ignored) {}
                EgLc.event("mcp.stop", "end", "EGM MCP server stopped", "{\"port\":" + oldPort + "}");
            }
        }
    }

    /** 端口变更后重启（网络模式与勾选地址从已保存配置读取）。 */
    public static void updateConfigAndRestart(Context ctx, int port) {
        Context app = ctx.getApplicationContext();
        McpServerConfig.setPort(app, port);
        boolean wasRunning = isRunning();
        stop(app);
        if (wasRunning || McpServerConfig.isEnabled(app)) start(app);
    }

    public static JSONObject status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            Context app = ctx.getApplicationContext();
            boolean running = isRunning();
            String configured = McpServerConfig.networkMode(app);
            List<String> savedIps = McpServerConfig.validSelectedIps(app);
            String effective = resolveEffectiveMode(app);
            boolean degraded = McpServerConfig.MODE_SELECTED.equals(configured)
                    && McpServerConfig.MODE_LOOPBACK.equals(effective);
            String mode = running ? EgmHost.effectiveMode() : effective;
            List<String> activeIps = running ? EgmHost.effectiveSelectedIps() : savedIps;
            int p = running ? runningPort() : McpServerConfig.port(app);
            o.put("running", running);
            o.put("port", p);
            o.put("bind_all", McpServerConfig.MODE_ALL.equals(mode));
            o.put("network_mode", configured);
            o.put("effective_network_mode", mode);
            o.put("network_degraded", degraded);
            o.put("selected_ips", new JSONArray(savedIps));
            o.put("engine", running ? ENGINE_EGM : "");
            o.put("egm_version", EgmHost.version());
            o.put("rust_available", false);
            o.put("rust_version", "");
            o.put("enabled", McpServerConfig.isEnabled(app));
            o.put("started_at", sStartedAt);
            o.put("calls", sCalls.get());
            o.put("last_call_at", sLastCallAt);
            o.put("last_call", sLastCall);
            o.put("last_error", sLastError);
            o.put("log_backend", "eglc");
            if (running) o.put("bound_addrs", new JSONArray(EgmHost.boundAddrs()));
            JSONArray urls = new JSONArray();
            if (running) {
                urls.put("http://127.0.0.1:" + p + "/mcp");
                if (McpServerConfig.MODE_ALL.equals(mode)) {
                    for (String u : lanEndpointUrls(p)) urls.put(u);
                } else if (McpServerConfig.MODE_SELECTED.equals(mode)) {
                    for (String u : selectedEndpointUrls(activeIps, p)) urls.put(u);
                }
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
                        ao.put("is_loopback", a.isLoopback());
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

    /** 本机非回环地址字面量（委托 SDK EgmNetworks 枚举；签名保留供 HostApi/Provider 使用）。 */
    public static List<String> localIpv4() {
        List<String> out = new ArrayList<>();
        for (EgmNetworkAddress a : lanAddresses()) {
            out.add(a.getAddress());
        }
        return out;
    }

    /** 本机可选网卡地址（IPv4，EgmNetworks.list() 已过滤回环/链接本地/组播等）。 */
    private static List<EgmNetworkAddress> lanAddresses() {
        List<EgmNetworkAddress> out = new ArrayList<>();
        try {
            for (EgmNetworkInterface ni : EgmNetworks.INSTANCE.list()) {
                if (ni == null) continue;
                for (EgmNetworkAddress a : ni.getAddresses()) {
                    if (a != null && !a.isLoopback()) out.add(a);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static List<String> lanEndpointUrls(int port) {
        List<String> out = new ArrayList<>();
        for (EgmNetworkAddress a : lanAddresses()) {
            out.add(a.endpoint(port, "/mcp"));
        }
        return out;
    }

    private static List<String> selectedEndpointUrls(List<String> ips, int port) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (ips != null) {
            for (String ip : ips) {
                if (ip == null || ip.isEmpty()) continue;
                out.add("http://" + ip + ":" + port + "/mcp");
            }
        }
        return new ArrayList<>(out);
    }

    /** 服务可访问端点：回环 +（按生效模式）所选地址或全部网卡地址。 */
    public static List<String> serverUrls(Context ctx) {
        Context app = ctx.getApplicationContext();
        int p = isRunning() ? runningPort() : McpServerConfig.port(app);
        String mode = isRunning() ? EgmHost.effectiveMode() : resolveEffectiveMode(app);
        List<String> out = new ArrayList<>();
        out.add("http://127.0.0.1:" + p + "/mcp");
        if (McpServerConfig.MODE_ALL.equals(mode)) {
            out.addAll(lanEndpointUrls(p));
        } else if (McpServerConfig.MODE_SELECTED.equals(mode)) {
            List<String> ips = isRunning() ? EgmHost.effectiveSelectedIps() : McpServerConfig.validSelectedIps(app);
            out.addAll(selectedEndpointUrls(ips, p));
        }
        return out;
    }

    /** SDK 生成的 AI 客户端配置提示词：运行中取 server 实例，未运行走纯函数重载。 */
    public static String buildAiConfig(Context ctx) {
        Context app = ctx.getApplicationContext();
        String running = EgmHost.clientPrompt();
        if (running != null) return running;
        try {
            String mode = resolveEffectiveMode(app);
            int port = isRunning() ? runningPort() : McpServerConfig.port(app);
            String token = McpServerConfig.token(app);
            List<String> addrs = new ArrayList<>();
            addrs.add("127.0.0.1:" + port);
            if (McpServerConfig.MODE_SELECTED.equals(mode)) {
                for (String ip : McpServerConfig.validSelectedIps(app)) addrs.add(ip + ":" + port);
            }
            // all 模式由 EgmClientPrompt 用本机全部可用地址拼端点，addrs 仅作回退
            return EgmClientPrompt.build(mode, addrs, port, "/mcp", token,
                    EgmNetworks.INSTANCE.allAddresses());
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