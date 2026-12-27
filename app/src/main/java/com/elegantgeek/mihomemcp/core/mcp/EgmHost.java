package com.elegantgeek.mihomemcp.core.mcp;

import com.elegantgeek.egm.EgmNetworkMode;
import com.elegantgeek.egm.EgmServer;
import com.elegantgeek.egm.EgmStatus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * EGM 服务器宿主封装：Java 侧 McpServerManager 通过它装配/启停 EGM Android AAR（0.4.0）。
 * 支持 0.4.0 网络三模式：Loopback（仅回环，默认）/ Selected(ips)（仅勾选 IPv4 + 回环，空列表退化为回环）/
 * All（显式开启，仅可信网络使用）。
 * start/stop/destroy 阻塞（EGM 约定），调用方必须在后台线程执行。
 */
public final class EgmHost {
    public static final String ENGINE_NAME = "egm";
    public static final String SDK_VERSION = "egm-0.4.0";

    private static volatile EgmServer server;
    private static volatile String lastError = "";
    private static volatile int actualPort = 0;
    private static volatile String actualToken = "";
    private static volatile String actualMode = McpServerConfig.MODE_LOOPBACK;
    private static volatile List<String> actualSelectedIps = Collections.emptyList();
    private static volatile List<String> actualAddrs = Collections.emptyList();

    private EgmHost() {}

    /**
     * 以指定网络模式启动 EGM 服务。
     *
     * @param mode        configured 模式：loopback / selected / all
     * @param selectedIps mode=selected 时的 IPv4 字面量列表；空/非法项经 SDK 校验，空列表退化为 loopback
     */
    public static synchronized int start(
            String token, String mode, List<String> selectedIps, int port, String serverVersion,
            String instructions, McpRegistry registry, McpBackend backend, EgmTools.ToolCallListener listener) {
        EgmServer current = server;
        if (current != null && current.isRunning()) return actualPort;
        try {
            String requested = McpServerConfig.normalizeMode(mode);
            if (requested == null) requested = McpServerConfig.MODE_LOOPBACK;
            EgmNetworkMode networkMode = EgmNetworkMode.Loopback.INSTANCE;
            String effectiveMode = McpServerConfig.MODE_LOOPBACK;
            List<String> effectiveIps = new ArrayList<>();
            if (McpServerConfig.MODE_ALL.equals(requested)) {
                networkMode = EgmNetworkMode.All.INSTANCE;
                effectiveMode = McpServerConfig.MODE_ALL;
            } else if (McpServerConfig.MODE_SELECTED.equals(requested)) {
                List<String> valid = McpServerConfig.validateSelectedIps(selectedIps);
                if (!valid.isEmpty()) {
                    networkMode = new EgmNetworkMode.Selected(valid);
                    effectiveMode = McpServerConfig.MODE_SELECTED;
                    effectiveIps = valid;
                }
                // 未勾选任何地址（或全部非法）→ 显式退化仅回环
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
            // 启动后从实例回读实际端口、Bearer token 与绑定地址（端口可能由系统分配，token 可能由 SDK 自动生成）
            Integer actual = s.getPort();
            actualPort = actual == null ? port : actual;
            String bearer = s.getBearerToken();
            actualToken = bearer == null ? "" : bearer;
            actualMode = effectiveMode;
            actualSelectedIps = Collections.unmodifiableList(new ArrayList<>(effectiveIps));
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
        actualMode = McpServerConfig.MODE_LOOPBACK;
        actualSelectedIps = Collections.emptyList();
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

    /** 实际生效的网络模式（loopback / selected / all；selected 且未勾选地址时为 loopback）。 */
    public static String effectiveMode() {
        return actualMode;
    }

    /** 实际生效的 selected 地址列表（仅 effectiveMode=selected 时非空）。 */
    public static List<String> effectiveSelectedIps() {
        return actualSelectedIps;
    }

    /** SDK status() 回读的实际绑定地址（IPv4 host:port，loopback 仅 127.0.0.1:P，all 仅 0.0.0.0:P）。 */
    public static List<String> boundAddrs() {
        return actualAddrs;
    }

    public static String lastError() {
        return lastError;
    }

    public static String version() {
        return SDK_VERSION;
    }

    /** SDK 生成的 AI 客户端配置提示词；未运行或生成失败返回 null。提示词由宿主自行拼装（0.4.0 无内置类）。 */
    public static String clientPrompt() {
        EgmServer s = server;
        if (s == null || !s.isRunning()) return null;
        try {
            return EgmClientPrompt.build(s);
        } catch (Throwable t) {
            return null;
        }
    }
}