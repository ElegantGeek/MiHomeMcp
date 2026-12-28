package com.elegantgeek.mihomemcp.core.mcp;

import com.elegantgeek.egm.EgmNetworkMode;
import com.elegantgeek.egm.EgmServer;
import com.elegantgeek.egm.EgmStatus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * EGM 服务器宿主封装：Java 侧 McpServerManager 通过它装配/启停 EGM Android AAR（0.5.3）。
 *
 * <p>0.5.3 网络仅两种互斥模式：{@code Selected(ips)}（默认 {@code ["127.0.0.1"]}，只绑定勾选的
 * IPv4，<b>不自动叠加回环</b>，空列表非法）与 {@code All}（只绑 {@code 0.0.0.0}，显式开启）。
 * {@code start/stop/destroy} 阻塞（EGM 约定），调用方必须在后台线程执行。</p>
 */
public final class EgmHost {
    public static final String ENGINE_NAME = "egm";
    public static final String SDK_VERSION = "egm-0.5.3";

    private static volatile EgmServer server;
    private static volatile String lastError = "";
    private static volatile int actualPort = 0;
    private static volatile String actualToken = "";
    private static volatile String actualMode = McpServerConfig.MODE_SELECTED;
    private static volatile List<String> actualSelectedIps = Collections.singletonList(McpServerConfig.DEFAULT_SELECTED_IP);
    private static volatile List<String> actualAddrs = Collections.emptyList();

    private EgmHost() {}

    /**
     * 以指定网络模式启动 EGM 服务。
     *
     * @param mode        configured 模式：selected / all（历史 loopback 已迁移）
     * @param selectedIps mode=selected 时的 IPv4 字面量列表；必须至少一个合法 IPv4，空列表按 SDK 规则报错
     */
    public static synchronized int start(
            String token, String mode, List<String> selectedIps, int port, String serverVersion,
            String instructions, McpRegistry registry, McpBackend backend, EgmTools.ToolCallListener listener) {
        EgmServer current = server;
        if (current != null && current.isRunning()) return actualPort;
        try {
            String requested = McpServerConfig.normalizeMode(mode);
            if (requested == null) requested = McpServerConfig.MODE_SELECTED;

            EgmNetworkMode networkMode;
            String effectiveMode;
            List<String> effectiveIps = new ArrayList<>();
            if (McpServerConfig.MODE_ALL.equals(requested)) {
                networkMode = EgmNetworkMode.All.INSTANCE;
                effectiveMode = McpServerConfig.MODE_ALL;
            } else {
                List<String> valid = McpServerConfig.validateSelectedIps(selectedIps);
                if (valid.isEmpty()) {
                    lastError = "仅所选地址至少需要勾选一个 IPv4 地址（如 127.0.0.1），或改用全部网卡";
                    return -1;
                }
                networkMode = new EgmNetworkMode.Selected(valid);
                effectiveMode = McpServerConfig.MODE_SELECTED;
                effectiveIps = valid;
            }

            EgmServer.Builder builder = new EgmServer.Builder();
            builder.setName("mihome-mcp");
            builder.setVersion(serverVersion);
            builder.setInstructions(instructions);
            builder.setToken(token);
            builder.setNetworkMode(networkMode);
            builder.setPort(port);
            builder.setPath("/mcp");
            builder.setMaxConcurrent(16);
            builder.setShutdownTimeoutMs(10000);
            builder.addTool(new EgmTools(registry, backend, listener));
            EgmServer s = builder.build();
            s.start();
            server = s;
            // 启动后从实例回读实际端口、Bearer token 与实际绑定地址（端口可能由系统分配，token 可能由 SDK 自动生成）
            Integer actual = s.getPort();
            actualPort = actual == null ? port : actual;
            String bearer = s.getBearerToken();
            actualToken = bearer == null ? "" : bearer;
            actualMode = effectiveMode;
            actualSelectedIps = McpServerConfig.MODE_SELECTED.equals(effectiveMode)
                    ? Collections.unmodifiableList(new ArrayList<>(effectiveIps))
                    : Collections.emptyList();
            List<String> addrs = new ArrayList<>();
            try {
                EgmStatus st = s.status();
                if (st != null && st.getAddrs() != null) addrs.addAll(st.getAddrs());
            } catch (Throwable ignored) {
            }
            actualAddrs = Collections.unmodifiableList(addrs);
            lastError = "";
            return actualPort;
        } catch (Throwable t) {
            lastError = t.getMessage() == null ? t.toString() : t.getMessage();
            try {
                EgmServer old = server;
                if (old != null) old.destroy();
            } catch (Throwable ignored) {
            }
            server = null;
            resetState();
            return -1;
        }
    }

    public static synchronized void stop() {
        try {
            EgmServer s = server;
            if (s != null) s.destroy();
        } catch (Throwable ignored) {
        }
        server = null;
        resetState();
    }

    private static void resetState() {
        actualPort = 0;
        actualToken = "";
        actualMode = McpServerConfig.MODE_SELECTED;
        actualSelectedIps = Collections.singletonList(McpServerConfig.DEFAULT_SELECTED_IP);
        actualAddrs = Collections.emptyList();
    }

    public static boolean isRunning() {
        EgmServer s = server;
        return s != null && s.isRunning();
    }

    public static int port() {
        return actualPort;
    }

    /** 实际生效的 Bearer Token（SDK 自动生成后可从这里回读）；未运行为空串。 */
    public static String bearerToken() {
        return actualToken;
    }

    /** 实际生效的网络模式（仅 selected / all）。 */
    public static String effectiveMode() {
        return actualMode;
    }

    /** 实际生效的 selected 地址列表（仅 effectiveMode=selected 时非空；不自动叠加回环）。 */
    public static List<String> effectiveSelectedIps() {
        return actualSelectedIps;
    }

    /** SDK status() 回读的实际绑定地址（IPv4 host:port；selected 仅勾选地址，all 仅 0.0.0.0:P）。 */
    public static List<String> boundAddrs() {
        return actualAddrs;
    }

    public static String lastError() {
        return lastError;
    }

    public static String version() {
        return SDK_VERSION;
    }

    /** SDK 0.5.3 内置 EgmClientPrompt 生成的极简接入提示词；未运行或生成失败返回 null。 */
    public static String clientPrompt() {
        EgmServer s = server;
        if (s == null || !s.isRunning()) return null;
        try {
            return com.elegantgeek.egm.EgmClientPrompt.build(s);
        } catch (Throwable t) {
            return null;
        }
    }
}