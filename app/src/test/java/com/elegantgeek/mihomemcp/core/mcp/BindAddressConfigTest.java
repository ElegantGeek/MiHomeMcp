package com.elegantgeek.mihomemcp.core.mcp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.elegantgeek.egm.EgmNetworkAddress;
import java.lang.reflect.Field;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** EGM 0.7.0 绑定地址列表宿主配置规则：多选具体 IPv4、拒绝 0.0.0.0/特殊地址、旧模式迁移、端口冲突规避。 */
public class BindAddressConfigTest {

    @Test
    public void validateBindAddressesDeduplicatesAndKeepsOrder() {
        List<String> out = McpServerConfig.validateBindAddresses(
                Arrays.asList("127.0.0.1", " 192.168.1.5 ", "127.0.0.1", ""));
        assertEquals(Arrays.asList("127.0.0.1", "192.168.1.5"), out);
        assertTrue(McpServerConfig.validateBindAddresses(null).isEmpty());
        assertTrue(McpServerConfig.validateBindAddresses(Collections.singletonList(" ")).isEmpty());
    }

    @Test
    public void validateBindAddressesRejectsNonIpv4AndSpecialAddresses() {
        String[] bad = {"localhost", "::1", "[::1]", "0.0.0.0", "169.254.1.1", "224.0.0.1", "255.255.255.255", "192.168.1"};
        for (String raw : bad) {
            boolean threw = false;
            try {
                McpServerConfig.validateBindAddresses(Collections.singletonList(raw));
            } catch (Throwable t) {
                threw = true;
            }
            assertTrue("应拒绝非法地址: " + raw, threw);
        }
    }

    @Test
    public void legacyAllAndLoopbackMigrateToLoopbackOnly() {
        assertEquals(Collections.singletonList("127.0.0.1"),
                McpServerConfig.migrateLegacyAddresses("all", Arrays.asList("192.168.1.5"), false));
        assertEquals(Collections.singletonList("127.0.0.1"),
                McpServerConfig.migrateLegacyAddresses("loopback", Collections.singletonList("192.168.1.5"), false));
        assertEquals(Collections.singletonList("127.0.0.1"),
                McpServerConfig.migrateLegacyAddresses("", Collections.singletonList("192.168.1.5"), true));
        assertEquals(Collections.singletonList("127.0.0.1"),
                McpServerConfig.migrateLegacyAddresses("", Collections.emptyList(), false));
    }

    @Test
    public void legacySelectedKeepsSelectedIpsAndFallsBackToLoopback() {
        assertEquals(Arrays.asList("127.0.0.1", "192.168.1.5"),
                McpServerConfig.migrateLegacyAddresses("selected", Arrays.asList("127.0.0.1", "192.168.1.5"), false));
        assertEquals(Collections.singletonList("127.0.0.1"),
                McpServerConfig.migrateLegacyAddresses("selected", Collections.emptyList(), false));
    }

    @Test
    public void defaultsAndConflictPort() {
        assertEquals("127.0.0.1", McpServerConfig.DEFAULT_BIND_ADDRESS);
        assertEquals(18988, McpServerConfig.DEFAULT_PORT);
        assertTrue(McpServerConfig.isConflictPort(8766));
        assertFalse(McpServerConfig.isConflictPort(18988));
        assertTrue(McpServerConfig.PORT_CONFLICT_ERROR.contains("8766"));
    }

    @Test
    public void egm070NetworkAddressIsPlainThreeArgWithoutLoopbackField() throws Exception {
        EgmNetworkAddress a = new EgmNetworkAddress("127.0.0.1", "lo", "lo");
        assertEquals("127.0.0.1", a.getAddress());
        assertEquals("http://127.0.0.1:18988/mcp", a.endpoint(18988, "/mcp"));
        for (Field f : EgmNetworkAddress.class.getDeclaredFields()) {
            assertFalse("0.7.0 不应再有回环专用字段: " + f.getName(),
                    f.getName().toLowerCase().contains("loopback"));
        }
    }
}
