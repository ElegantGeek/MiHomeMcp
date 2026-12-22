package com.elegantgeek.mihomemcp.core.mcp;

/**
 * MCP 工具/后端业务异常。错误码沿用 JSON-RPC 2.0 约定：
 * -32700 解析错误、-32601 方法不存在、-32602 参数无效；业务段 -32001 起自定义。
 */
public class McpException extends Exception {

    public static final int CODE_PARSE = -32700;
    public static final int CODE_INVALID_REQUEST = -32600;
    public static final int CODE_METHOD_NOT_FOUND = -32601;
    public static final int CODE_INVALID_PARAMS = -32602;
    public static final int CODE_DEVICE_NOT_FOUND = -32001;
    public static final int CODE_CAPABILITY_UNSUPPORTED = -32002;
    public static final int CODE_DEVICE_OFFLINE = -32003;
    public static final int CODE_RELAY_TIMEOUT = -32004;
    public static final int CODE_BUSY = -32005;
    public static final int CODE_BACKEND_FAILED = -32006;

    public final int code;

    public McpException(int code, String message) {
        super(message);
        this.code = code;
    }

    public McpException(int code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}
