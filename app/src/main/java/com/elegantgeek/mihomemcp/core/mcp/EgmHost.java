package com.elegantgeek.mihomemcp.core.mcp;

import com.elegantgeek.egm.EgmNetworkMode;
import com.elegantgeek.egm.EgmServer;

/**
 * EGM 服务器宿主封装：Java 侧 McpServerManager 通过它装配/启停 EGM Android AAR（0.4.0）。
 * start/stop/destroy 阻塞（EGM 约定），调用方必须在后台线程执行。
 */
public final class EgmHost {
    public static final String ENGINE_NAME = "egm";
    public static final String SDK_VERSION = "egm-0.4.0";

    private static volatile EgmServer server;
    private static volatile String lastError = "";
    private static volatile int actualPort = 0;
    private static volatile String actualToken = "";

    private EgmHost() {}

    public static synchronized int start(
            String token, boolean bindAll, int port, String serverVersion, String instructions,
            McpRegistry registry, McpBackend backend, EgmTools.ToolCallListener listener) {
        EgmServer current = server;
        if (current != null && current.isRunning()) return actualPort;
        try {
            EgmServer.Builder builder = new EgmServer.Builder();
            builder.setName("mihome-mcp");
            builder.setVersion(serverVersion);
            builder.setInstructions(instructions);
            builder.setToken(token);
            builder.setNetworkMode(bindAll ? EgmNetworkMode.All.INSTANCE : EgmNetworkMode.Loopback.INSTANCE);
            builder.setPort(port);
            builder.setPath("/mcp");
            builder.setMaxConcurrent(16);
            builder.setShutdownTimeoutMs(10000);
            builder.addTool(new EgmTools(registry, backend, listener));
            EgmServer s = builder.build();
            s.start();
            server = s;
            // 启动后从实例回读实际端口与 Bearer token（端口可能由系统分配，token 可能由 SDK 自动生成）
            Integer actual = s.getPort();
            actualPort = actual == null ? port : actual;
            String bearer = s.getBearerToken();
            actualToken = bearer == null ? "" : bearer;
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
            actualPort = 0;
            actualToken = "";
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
        actualPort = 0;
        actualToken = "";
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
