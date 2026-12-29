package com.elegantgeek.mihomemcp.core.mcp;

import com.elegantgeek.egm.EgmClientPrompt;
import com.elegantgeek.egm.EgmServer;
import com.elegantgeek.egm.EgmStatus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * EGM 服务器宿主封装：Java 侧 McpServerManager 通过它装配/启停 EGM Android AAR（0.7.0）。
 *
 * <p>0.7.0 唯一网络模型：多选具体 IPv4 地址列表 {@code bindAddresses}（默认
 * {@code ["127.0.0.1"]}），只绑定列出的地址、<b>不自动追加任何地址（含 127.0.0.1）</b>，空列表或
 * {@code 0.0.0.0} / IPv6 / 主机名等非法值由 SDK 拒绝。{@code start/stop/destroy} 阻塞
 * （EGM 约定），调用方必须在后台线程执行。</p>
 *
 * <p>宿主只读使用 SDK 对宿主开放的能力：{@code status()}（EgmStatus 全量快照与 raw JSON）、
 * {@code bearerToken()}、{@code port()}、{@code addrs}、{@code path} 与
 * {@code EgmClientPrompt.build(server)}；Host/Origin 校验、并发闸口与工具注解由 SDK 统一处理。</p>
 */
public final class EgmHost {
    public static final String ENGINE_NAME = "egm";
    public static final String SDK_VERSION = "egm-0.7.0";
    public static final String SERVER_NAME = "mihome-mcp";
    public static final String SERVER_PATH = "/mcp";
    public static final int MAX_CONCURRENT = 16;
    public static final int SHUTDOWN_TIMEOUT_MS = 10000;
    public static final boolean TASK_ENABLED = false;

    private static volatile EgmServer server;
    private static volatile String lastError = "";
    private static volatile int actualPort = 0;
    private static volatile String actualToken = "";
    private static volatile List<String> actualBindAddresses =
            Collections.singletonList(McpServerConfig.DEFAULT_BIND_ADDRESS);
    private static volatile List<String> actualAddrs = Collections.emptyList();
    private static volatile EgmStatus actualStatus;

    private EgmHost() {}

    /**
     * 以指定绑定地址列表启动 EGM 服务。
     *
     * @param bindAddresses 具体 IPv4 字面量列表；必须至少一个合法 IPv4（空列表按 SDK 规则报错）
     */
    public static synchronized int start(
            String token, List<String> bindAddresses, int port, String serverVersion,
            String instructions, McpRegistry registry, McpBackend backend, EgmTools.ToolCallListener listener) {
        EgmServer current = server;
        if (current != null && current.isRunning()) return actualPort;
        EgmServer s = null;
        try {
            List<String> valid = McpServerConfig.validateBindAddresses(bindAddresses);
            if (valid.isEmpty()) {
                lastError = "至少需要勾选一个具体 IPv4 地址（如 127.0.0.1）";
                return -1;
            }

            EgmServer.Builder builder = new EgmServer.Builder();
            builder.setName(SERVER_NAME);
            builder.setVersion(serverVersion);
            builder.setInstructions(instructions);
            builder.setToken(token);
            builder.setBindAddresses(new ArrayList<>(valid));
            builder.setPort(port);
            builder.setPath(SERVER_PATH);
            builder.setTaskEnabled(TASK_ENABLED);
            builder.setMaxConcurrent(MAX_CONCURRENT);
            builder.setShutdownTimeoutMs(SHUTDOWN_TIMEOUT_MS);
            builder.addTool(new EgmTools(registry, backend, listener));
            s = builder.build();
            s.start();
            server = s;
            // 启动后从实例回读实际端口、Bearer token、实际绑定地址与 EgmStatus 全量快照。
            EgmStatus st = s.status();
            actualStatus = st;
            Integer actual = s.getPort();
            if (actual == null && st != null) actual = st.getPort();
            actualPort = actual == null ? port : actual;
            String bearer = s.getBearerToken();
            actualToken = bearer == null ? "" : bearer;
            actualBindAddresses = Collections.unmodifiableList(new ArrayList<>(valid));
            List<String> addrs = new ArrayList<>();
            if (st != null && st.getAddrs() != null) {
                for (String addr : st.getAddrs()) {
                    if (addr != null && !addr.trim().isEmpty()) addrs.add(addr.trim());
                }
            }
            if (addrs.isEmpty()) {
                for (String ip : valid) addrs.add(ip + ":" + actualPort);
            }
            actualAddrs = Collections.unmodifiableList(addrs);
            lastError = "";
            return actualPort;
        } catch (Throwable t) {
            lastError = t.getMessage() == null ? t.toString() : t.getMessage();
            try {
                if (s != null) s.destroy();
            } catch (Throwable ignored) {
            }
            try {
                EgmServer old = server;
                if (old != null && old != s) old.destroy();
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
        actualBindAddresses = Collections.singletonList(McpServerConfig.DEFAULT_BIND_ADDRESS);
        actualAddrs = Collections.emptyList();
        actualStatus = null;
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

    /** 实际生效的绑定地址列表（仅具体 IPv4，不自动追加任何地址（含 127.0.0.1））。 */
    public static List<String> bindAddresses() {
        return actualBindAddresses;
    }

    /** SDK status() 回读的实际绑定地址（具体 IPv4 host:port，绝不出现 0.0.0.0）。 */
    public static List<String> boundAddrs() {
        return actualAddrs;
    }

    /** 最近一次 EGM EgmStatus 快照（含 raw JSON、tools、path 等）；未运行为 null。 */
    public static EgmStatus statusSnapshot() {
        return actualStatus;
    }

    public static String path() {
        EgmStatus st = actualStatus;
        return st != null && st.getPath() != null && !st.getPath().isEmpty()
                ? st.getPath() : SERVER_PATH;
    }

    public static String lastError() {
        return lastError;
    }

    public static String version() {
        return SDK_VERSION;
    }

    /** SDK 0.7.0 内置 EgmClientPrompt 生成的极简接入提示词；未运行或生成失败返回 null。 */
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
