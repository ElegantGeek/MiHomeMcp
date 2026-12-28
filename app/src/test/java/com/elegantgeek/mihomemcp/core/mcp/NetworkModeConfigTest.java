package com.elegantgeek.mihomemcp.core.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** EGM 0.5.3 两模式（Selected / All）宿主配置规则：仅接受 selected/all、Selected 校验 IPv4、空选不静默。 */
public class NetworkModeConfigTest {

    @Test
    public void normalizeModeAcceptsOnlySelectedAndAll() {
        assertEquals(McpServerConfig.MODE_SELECTED, McpServerConfig.normalizeMode("selected"));
        assertEquals(McpServerConfig.MODE_SELECTED, McpServerConfig.normalizeMode(" SELECTED "));
        assertEquals(McpServerConfig.MODE_ALL, McpServerConfig.normalizeMode("all"));
        assertNull("历史 loopback 已移除，不再作为合法模式", McpServerConfig.normalizeMode("loopback"));
        assertNull(McpServerConfig.normalizeMode(""));
        assertNull(McpServerConfig.normalizeMode("host"));
    }

    @Test
    public void validateSelectedIpsDeduplicatesAndKeepsOrder() {
        List<String> out = McpServerConfig.validateSelectedIps(
                Arrays.asList("127.0.0.1", " 192.168.1.5 ", "127.0.0.1", ""));
        assertEquals(Arrays.asList("127.0.0.1", "192.168.1.5"), out);
        assertTrue(McpServerConfig.validateSelectedIps(null).isEmpty());
        assertTrue(McpServerConfig.validateSelectedIps(Collections.singletonList(" ")).isEmpty());
    }

    @Test
    public void validateSelectedIpsRejectsNonIpv4AndSpecialAddresses() {
        String[] bad = {"localhost", "::1", "[::1]", "0.0.0.0", "169.254.1.1", "224.0.0.1", "255.255.255.255", "192.168.1"};
        for (String raw : bad) {
            boolean threw = false;
            try {
                McpServerConfig.validateSelectedIps(Collections.singletonList(raw));
            } catch (Throwable t) {
                threw = true;
            }
            assertTrue("应拒绝非法地址: " + raw, threw);
        }
    }

    @Test
    public void defaultSelectedIsLoopback() {
        assertEquals("127.0.0.1", McpServerConfig.DEFAULT_SELECTED_IP);
    }
}
