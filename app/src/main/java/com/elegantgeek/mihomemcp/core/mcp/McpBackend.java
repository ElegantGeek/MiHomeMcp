package com.elegantgeek.mihomemcp.core.mcp;

import java.util.List;
import java.util.Map;

/**
 * MCP 后端适配接口（纯 Java）。Android 侧由 {@code McpProviderBackend} 实现，
 * 内部走 DeviceStore / DeviceController / MiHomeRelay 既有本地链路；JVM 单测用测试桩实现。
 * 所有方法禁止访问云 API / 局域网直连。
 */
public interface McpBackend {

    /** 设备列表；scope=all 全部，其余默认仅已导入设备；room 非空时按房间过滤。 */
    List<McpDeviceView> listDevices(String scope, String room) throws McpException;

    /** 单台设备实时/缓存状态；设备不存在抛 {@link McpException#CODE_DEVICE_NOT_FOUND}。 */
    McpStateView getState(String id) throws McpException;

    /** 控制单台设备；action 见 ControlDeviceTool 动作表。 */
    McpControlResult control(String id, String action, Map<String, Object> args) throws McpException;

    /** 已存在设备去重后的房间名列表。 */
    List<String> listRooms() throws McpException;

    /** 场景列表；米家本地场景入口未探测到时抛 {@link McpException#CODE_CAPABILITY_UNSUPPORTED}。 */
    List<McpSceneView> listScenes() throws McpException;

    /** 执行场景（按 id 或名称）；未探测到入口时抛能力不支持。 */
    McpControlResult runScene(String idOrName) throws McpException;

    /** 触发设备列表/状态刷新，返回刷新结果。 */
    McpControlResult refreshDevices() throws McpException;

    /** 传感器读数列表；room 非空时按房间过滤。 */
    List<McpSensorView> listSensors(String room) throws McpException;

    /** 读取米家原生控制器 DeviceController 的能力树（服务/属性/动作、类型、可写、枚举/范围）。 */
    Map<String, Object> capabilities(String id) throws McpException;

    /** 通用实时属性读取：按 nameType 列表或 siid/piid 读取任意可读属性，不按设备型号分支。 */
    Map<String, Object> properties(String id, Map<String, Object> args) throws McpException;

    /** 小爱音箱统一原生控制器（米家内嵌小爱 SDK mico）：点歌/播放控制/音量/TTS。 */
    McpControlResult speaker(String id, String action, Map<String, Object> args) throws McpException;
}
