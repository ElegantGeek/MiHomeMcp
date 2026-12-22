import com.elegantgeek.mihomemcp.core.mcp.*;
import java.nio.file.*;

/** 从 Java 侧 MCP 内核导出 tools/list 与若干 tools/call 应答，作为 Rust mock_server 的夹具。 */
public class ToolFixtures {
    static void write(Path dir, String name, String json) throws Exception {
        Files.write(dir.resolve(name), json.getBytes("UTF-8"));
    }
    static String call(McpRegistry reg, String tool, String argsJson) {
        String rpc = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + argsJson + "}}";
        return McpJsonRpc.dispatch(rpc, reg, new McpHttpTest.StubBackend());
    }
    public static void main(String[] a) throws Exception {
        Path dir = Paths.get(a[0]); Files.createDirectories(dir);
        McpRegistry reg = McpRegistry.defaultRegistry();
        write(dir, "tools_list.json", McpJsonRpc.dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}", reg, null));
        write(dir, "call_list_devices.json", call(reg, "list_devices", "{\"room\":\"示例房间B\"}"));
        write(dir, "call_control_device.json", call(reg, "control_device", "{\"id\":\"1001\",\"action\":\"打开\"}"));
        write(dir, "call_get_device_state.json", call(reg, "get_device_state", "{}"));
        write(dir, "call_list_scenes.json", call(reg, "list_scenes", "{}"));
        String init = McpJsonRpc.dispatch("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\"}}", reg, null);
        write(dir, "java_initialize.json", init);
        System.out.println("fixtures written to " + dir.toAbsolutePath());
    }
}
