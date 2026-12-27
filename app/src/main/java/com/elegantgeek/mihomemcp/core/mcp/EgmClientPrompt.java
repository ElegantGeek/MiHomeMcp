package com.elegantgeek.mihomemcp.core.mcp;

import com.elegantgeek.egm.EgmNetworkAddress;
import com.elegantgeek.egm.EgmNetworks;
import com.elegantgeek.egm.EgmServer;
import com.elegantgeek.egm.EgmStatus;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 宿主自拼的 MCP AI 客户端配置提示词。
 *
 * <p>EGM 0.4.0 SDK 已删除内置 {@code EgmClientPrompt}，提示词改由宿主自行拼装；本类复刻旧
 * 0.2.0 SDK 内置实现的文案与排版（逐行等价），供 {@link EgmHost} 与 {@link McpServerManager}
 * 调用。token 仅按配置/运行实例取值，不在此处记录日志；UI 展示由调用方走 {@code EgmToken.mask}。</p>
 */
public final class EgmClientPrompt {

    private static final String HEADER = "请帮我配置这个 MCP 服务（Streamable HTTP）：";
    private static final String MODE_LOOPBACK = "loopback";
    private static final String MODE_SELECTED = "selected";
    private static final String MODE_ALL = "all";

    private EgmClientPrompt() {}

    /**
     * 从运行中的服务状态拼装提示词。
     *
     * @throws IllegalStateException 服务未运行或状态快照为空时抛出，由调用方兜底返回 null/空串。
     */
    public static String build(EgmServer server) {
        if (server == null || !server.isRunning()) {
            throw new IllegalStateException("EgmServer 未启动，无法生成 AI 配置提示词");
        }
        EgmStatus status = server.status();
        if (status == null) {
            throw new IllegalStateException("EgmServer 状态为空，无法生成 AI 配置提示词");
        }

        String mode = status.getMode();
        if (mode == null || mode.isEmpty()) {
            mode = server.getNetworkMode() == null ? "" : server.getNetworkMode().getWireName();
        }

        List<String> addrs = status.getAddrs();
        if (addrs == null || addrs.isEmpty()) {
            String addr = status.getAddr();
            Integer port = status.getPort();
            addrs = new ArrayList<>();
            if (addr != null && !addr.isEmpty() && port != null) {
                addrs.add(addr + ":" + port);
            }
        }

        Integer statusPort = status.getPort();
        int port = statusPort != null ? statusPort : (server.getPort() != null ? server.getPort() : 0);
        String path = status.getPath();
        if (path == null || path.isEmpty()) path = server.getPath();
        String token = server.getBearerToken();
        List<EgmNetworkAddress> currentIps = EgmNetworks.INSTANCE.allAddresses();

        return build(mode, addrs, port, path, token, currentIps);
    }

    /**
     * 纯函数重载：按配置字段拼装，文案与旧 SDK 等价。所有入参做空/null 健壮兜底。
     *
     * @param mode        网络模式：{@code loopback} / {@code selected} / {@code all}，其他值按默认分支处理
     * @param addrs       已绑定的 {@code host:port} 地址列表（回退/默认分支使用）
     * @param port        实际监听端口
     * @param path        MCP 端点路径，空/null 回退 {@code /mcp}
     * @param token       Bearer token，null 按空串处理
     * @param currentIps  本机当前可用 IPv4 地址（{@code all} 模式生成端点使用）
     */
    public static String build(String mode, List<String> addrs, int port, String path, String token,
                               List<EgmNetworkAddress> currentIps) {
        String safeMode = mode == null ? "" : mode;
        List<String> safeAddrs = addrs == null ? new ArrayList<>() : addrs;
        String safePath = path == null || path.isEmpty() ? "/mcp" : path;
        if (!safePath.startsWith("/")) safePath = "/" + safePath;
        String safeToken = token == null ? "" : token;
        List<EgmNetworkAddress> safeIps = currentIps == null ? new ArrayList<>() : currentIps;

        LinkedHashSet<String> endpoints = new LinkedHashSet<>();
        List<String> lines = new ArrayList<>();
        lines.add(HEADER);

        if (MODE_LOOPBACK.equals(safeMode)) {
            lines.add("仅本机回环（loopback），外部网络不可达。");
            for (String addr : safeAddrs) addAddrEndpoint(endpoints, addr, safePath);
        } else if (MODE_SELECTED.equals(safeMode)) {
            lines.add("按网卡勾选（selected），仅监听已勾选地址与本机回环。");
            for (String addr : safeAddrs) addAddrEndpoint(endpoints, addr, safePath);
        } else if (MODE_ALL.equals(safeMode)) {
            lines.add("已开启允许所有网卡接入。");
            for (EgmNetworkAddress a : safeIps) {
                if (a == null) continue;
                String ip = a.getAddress();
                if ("0.0.0.0".equals(ip) || "::".equals(ip)) continue;
                endpoints.add(a.endpoint(port, safePath));
            }
            lines.add("任一地址只要网络可达即可连接。");
            lines.add("风险提示：仅限可信网络使用，仍强制 Bearer Token。");
        } else {
            for (String addr : safeAddrs) addAddrEndpoint(endpoints, addr, safePath);
        }

        if (!endpoints.isEmpty()) {
            lines.add("端点：");
            lines.addAll(endpoints);
        }
        lines.add("端口：" + port);
        lines.add("请求头：");
        lines.add("Authorization: Bearer " + safeToken);
        lines.add("Accept: application/json, text/event-stream");

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) sb.append("\n");
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    private static void addAddrEndpoint(LinkedHashSet<String> endpoints, String addr, String path) {
        if (addr == null || addr.isEmpty()) return;
        endpoints.add("http://" + addr + path);
    }
}
