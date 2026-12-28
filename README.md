# 米家 MCP（EG-MiHomeMcp）v1.6.2

把米家 App 的设备能力通过标准 **MCP（Streamable HTTP + JSON-RPC 2.0）** 开放给任意 AI 客户端的 LSPosed 模块。

> 本项目与小米 / 米家官方无任何关联，非官方项目。仅供学习研究与个人自动化使用，详见[免责声明](#免责声明)。
> 完整的工具入参、返回字段与调用约定见 [docs/接口清单.md](docs/接口清单.md)。

## 功能特性

- 只注入米家 App（`com.xiaomi.smarthome`），不另起独立 App 进程，不访问小米云端接口，不直连设备局域网/蓝牙协议。
- **统一米家原生控制器**：所有设备控制、状态读取、房间列表全部交给米家 App 自身的 `XmPluginHostApi` / `DeviceController`，由米家按设备自身能力树（MIoT Spec）路由，**不按设备型号/品类写适配分支**，支持米家支持的各类设备。
- 覆盖：设备列表、设备状态、设备控制（开关/亮度/色温/温度/模式/任意可写属性/任意动作）、设备能力树、任意可读属性读取、房间列表、传感器读数、小爱音箱原生点歌/播控/音量/播报。
- **v1.6.2 更新（强制对齐 EGM 0.5.3、EGK 4.0.1、EGLC skill V0.18.2，视觉保持 1:1 不变）**：
  - MCP 服务端升级 **EGM 0.5.3**：网络仅两种互斥模式 **仅所选地址 `Selected(ips)`（默认 `["127.0.0.1"]`，只绑勾选 IPv4、不再自动叠加回环、空选报错并阻止保存）/ 全部网卡 `All`（`0.0.0.0`，带风险提示）**；历史 `loopback` 配置自动迁移为 `selected + 127.0.0.1`。
  - AI 接入提示词改用 SDK 0.5.3 内置 `EgmClientPrompt` 极简四段（固定头 + 端点 + 单独一行 `端口：<port>` + `Authorization`），不再由宿主自拼；`All` 端点按契约原样为 `http://0.0.0.0:<port>/mcp`。
  - 保活 SDK 升级 **EGK 4.0.1**（`egk-4.0.1.jar` / `egk-xposed-4.0.1.jar`）；设置面板新增「后台保活 · 系统白名单（保活前置）」三步引导（`Egk.powerGuideSteps()` / `Egk.openPowerGuideStep()`：允许后台运行/关闭省电优化、允许自启动、最近任务加锁），跳转失败显示手动路径。
  - 日志 JNI 桥与 vendored EGLC 0.17.0 对齐 **eglc skill V0.18.2** 非 Rust 宿主边界（全入口 `catch_unwind`、查询/导出/统计前 flush、重复初始化幂等、自动清理保持开启）。
- **v1.6.1 更新（补齐 EGM 0.4.0 网络三模式并对齐最新 EGK / EGLC skill，视觉保持 1:1 不变）**：
  - 设置面板「网络访问」改为 **仅本机回环 / 仅所选地址 / 全部网卡** 三模式：所选地址由 `EgmNetworks.list()` 枚举 IPv4 网卡后勾选，逐项经 `EgmNetworks.validateIpLiteral()` 校验（拒绝 IPv6 / 主机名 / 0.0.0.0 / 链路本地 / 组播 / 广播）；未勾选任何地址时自动退化为仅本机回环；全部网卡模式在 UI 与文档中带风险提示（仅可信网络使用，仍强制 Bearer Token）。
  - 日志 JNI 桥（EGLC 0.17.0）对齐最新 eglc skill：全部 JNI 入口 `catch_unwind` 兜底、查询/导出/统计前 flush、重复初始化幂等。
  - EGK 开关实现补齐 `enabledCallback` 并读写宿主持久化偏好，通知栏「停止保活」可同步停掉 MCP 服务。
- **v1.6.0 更新（仅 SDK 对接升级，设置面板与视觉保持 1:1 不变）**：
  - 保活对接 **EGK 4.0.0**（LSPosed 模式，复用米家已有前台服务，固定通知模板「米家 服务 / 后台保活运行中 / 停止保活」）。
  - MCP 服务端对接 **EGM 0.4.0**（Streamable HTTP，强制 Bearer Token，仅本机回环 / 仅所选地址 / 全部网卡三模式，AI 客户端接入提示词改由宿主自行拼装）。
  - 日志对接 **EGLC 0.17.0**（统一结构化日志：级别 / target / message / fields，自动清理旧分段，导出路径由宿主指定）。
- **v1.5.4 新增**：
  - 新增通用 `get_device_properties`：不依赖设备型号，读取能力树中任意可读属性，支持按属性名筛选或 `siid+piid` 精确读取；序列号/MAC/SSID/UUID 等敏感标识默认脱敏，`includeSensitive` 显式开启才返回原值。
  - `get_device_state` 补充小爱音箱播放状态（`playingState`/`playingStateName`）、音量、静音，附加读数在 `extra` 中透传。
  - `refresh_devices` 返回结构化成功/失败计数（总数、已刷新、成功、失败、在线），部分失败时标记 `partial` 与首条失败原因。
  - `speaker_control` 的 `play`/`pause`/`stop`/`play_song` 用原生 `playing-state` 回读确认，命中预期状态才置为已确认。
- MCP 服务、日志与设置面板运行在米家宿主进程内；米家「我的 → 设置」内嵌设置面板，可开关服务、改端口、查看/复制/重置访问 Token。
- 鉴权：强制 `Authorization: Bearer <token>`，Token 在本机随机生成，不硬编码。

## 工作原理

```
AI 客户端 ──(MCP / Streamable HTTP, Bearer Token)──▶ 米家进程内 MCP 服务（EGM 引擎）
                                                     │
                                                     ▼
                                          XmPluginHostApi / DeviceController
                                                     │
                                                     ▼
                                   米家原生链路：局域网 / 蓝牙 / 网关 / 云端
```

- **注入与中继**：LSPosed 在米家进程加载 `MiHomeBackendHook` 并注册中继广播接收器；宿主进程内的 HTTP MCP 服务通过带 Token 校验的广播把 `method(list / state / control / rooms / caps / speaker ...)` 交给 Hook 执行并带回结果。中继 Token 保存在宿主 `files/relay_token` 并用跨进程文件锁生成，保证米家主进程与插件进程拿到同一个值。
- **统一原生控制器**：`XmPluginHostApi.getSpecDeviceController(did)` 取得 `DeviceController`：
  - 读取 `getServices()` 枚举服务/属性/动作（能力树：`nameType`、可写、单位、枚举/范围、动作入参）；
  - `getPropertyIid(nameType)` / `getActionIid(nameType)` 定位 `siid/piid/aiid`；
  - `newPropertyParam` / `newActionParam` → `setSpecProperty` / `doAction` 下发；
  - 写入后通过 `getSpecProperties` 长轮询回读确认（`on/off` 总预算 14s、命中即提前返回）：`verified = readable && matched`，`confirmed` 表示已下发且回读一致，`dispatched` 表示已被原生控制器受理下发；返回成功但回读不符时不会当作成功。
- `on/off` 优先使用能力树原生动作 `turn-on` / `turn-off`，没有动作时才写同服务的开关属性；属性写入返回成功但回读不符/读不到时，回退到同服务的原生 `turn-on` / `turn-off` 动作。
- **同服务配对解析**：`turn-on` / `turn-off` 与开关属性必须在同一个能力树服务内配对；`is-on` 只有在同服务存在电源动作时才能作为电源属性。无可靠电源属性时（例如电视的 `is-on` 属于 `speaker-mode` 而非 `Television` 电源）`on/off` 只按同服务动作下发，绝不跨服务回退写其他属性；`state()` / `toggle` 使用同一解析逻辑，不再把全局 `is-on` 当设备电源。
- 已移除 `on/off` 幂等跳过：无论本地状态已知、未知还是已等于目标值，都会真实下发并由回读确认，避免陈旧缓存导致假成功。
- **已下发未确认不丢诊断**：`ok=false` 但 `dispatched=true`（`status=dispatched`）以非 `isError` 的工具结果返回，保留 `api` / `readback` / `extra` 完整诊断与“已下发但未确认，请勿重复重试”文案；状态缓存仅 `verified && confirmed` 才更新并标 `live`，仅 `dispatched` 时保留旧状态并标 `stale`。
- **设备与房间**：设备列表来自 `XmPluginHostApi.getDeviceList()`，在线状态取 `getDeviceByDid(did).isOnline`；房间来自 `getRoomAll()`（`RoomStat{id,name,dids}`）；状态属性用 `getPropertyIid(nameType)` 解析。
- **小爱音箱**：点歌/播放控制/播报复用同一个 `DeviceController` —— 通过设备能力树里的 `execute-text-directive`（执行文本指令）/ `play-text`（播放指定文字）动作交由小爱执行其原生点歌/播放流程，音量写 `volume` 属性。
- **日志 / 保活**：日志使用 EGLC（纯 Rust 日志 SDK，JNI 加载）；米家宿主进程内使用 EGK 复用米家已有前台服务保活。

## MCP 工具（13 个）

| 工具 | 说明 |
|---|---|
| `list_devices` | 列出设备（名称、房间、品类、在线/开关状态、摘要），可按 `room` 过滤；`scope=all` 读取全部设备 |
| `get_device_state` | 读取设备实时状态（在线、开关、亮度、色温、目标温度、模式、小爱播放状态/音量/静音、附加读数） |
| `control_device` | 统一原生控制：`on` / `off` / `toggle` / `brightness` / `brightness_delta` / `colorTemp` / `targetTemp` / `mode` / `set_prop`（能力树属性 `nameType` + 值）/ `call_action`（能力树动作 `nameType` + 入参数组）/ `raw`（`siid`/`piid`/`aiid`）。`id` 可传设备 id 或唯一设备名称 |
| `get_device_capabilities` | 读取米家 `DeviceController` 暴露的能力树：服务、属性（`nameType`、可写、单位、枚举/范围）、动作及入参 |
| `get_device_properties` | 读取能力树中任意可读属性：`names` 按属性名筛选（逗号分隔），或 `siid+piid` 精确读取；敏感标识默认脱敏，`includeSensitive` 开启后返回原值 |
| `speaker_control` | 小爱音箱原生控制器：`play_song`（+ `query`）、`play` / `pause` / `stop` / `next` / `prev` / `toggle`、`set_volume`（+ `volume`）、`tts`（+ `text`） |
| `list_rooms` | 米家原生房间列表（`getRoomAll()`） |
| `list_sensors` | 传感器设备及温湿度、电量读数，可按房间过滤 |
| `list_scenes` | 场景列表（**尚未接入**，当前返回能力不支持） |
| `run_scene` | 执行场景（**尚未接入**，当前返回能力不支持） |
| `refresh_devices` | 刷新设备列表与状态缓存，返回成功/失败/在线计数，部分失败结构化标记 |
| `egm_server_status` | EGM 服务内置诊断：服务运行状态、端口、网络模式与调用统计（SDK 提供，字段以实际返回为准） |
| `egm_audit_tail` | EGM 服务内置诊断：审计 / 调用日志尾部（SDK 提供，字段以实际返回为准） |

> 各工具的完整入参表、返回字段、状态语义与示例见 [docs/接口清单.md](docs/接口清单.md)。

常见用法：先 `list_devices` 拿到设备 id（或直接用唯一设备名）→ 需要复杂控制时 `get_device_capabilities` 查看可写属性/动作 → `control_device` 执行（`on/off` 等文本控制返回 `dispatched`、`confirmed`、`verified`、`status=confirmed|dispatched|failed`，便于区分“已下发”和“已确认”）；不确定当前属性读数时可用 `get_device_properties` 实时读取。

## 安装（使用 Release APK）

- 设备要求：Android 12+（minSdk 31），已安装并启用 **LSPosed**（libxposed API 102），米家 App（`com.xiaomi.smarthome`，开发与验证基于 11.11.621）。
- 当前版本 **v1.6.2（versionCode 26）**。从 Release 下载安装 `米家MCP-v1.6.2.apk`（文件名以 Release 页面为准），在 LSPosed 管理器中启用模块并勾选作用域 **米家**，然后强行停止并重新打开米家。
- 米家「我的 → 设置 → 米家 MCP」进入设置面板：启用服务、查看端口（默认 `8766`）与访问 Token、复制 AI 客户端接入提示词。
- 客户端接入示例（Streamable HTTP）：

```json
{
  "mcpServers": {
    "mihome": {
      "type": "http",
      "url": "http://<手机IP>:8766/mcp",
      "headers": { "Authorization": "Bearer <面板生成的 token>" }
    }
  }
}
```

- 默认「仅所选地址」且默认勾选 `127.0.0.1`（仅本机访问）；可在面板「网络访问」勾选要监听的 IPv4 地址（只绑定勾选地址，不自动叠加回环；需要本机访问请勾选 `127.0.0.1`；未勾选任何地址时不允许保存）或切换「全部网卡」（绑定 `0.0.0.0`）。**全部网卡模式有风险，仅在可信网络使用**，仍强制 Bearer Token。

## 从源码构建

环境：JDK 17、Android SDK（platform 35 / build-tools 35.0.0）、Gradle 8.13+、Rust 工具链与 Android NDK（cargo-ndk；仅重新编译日志 JNI 库时需要）。

```bash
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$PATH"

# 1)（可选）重新编译 EGLC JNI 桥，产物为 app/src/main/jniLibs/arm64-v8a/libmihome_eglc.so
cd rust/mihome-mcp-rs
ANDROID_NDK_HOME=/path/to/android-sdk/ndk/28.2.13676358 \
  cargo ndk -t arm64-v8a -o ../../app/src/main/jniLibs build --release --lib
cd ../..

# 2) 构建 Release APK（使用 Android 默认 debug 签名，仅适合测试/个人安装）
gradle assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`。

- 仓库预置了构建所需的第三方/作者组件：`app/libs/`（EGM 服务端 SDK 0.5.3 patched AAR、EGK 4.0.1 JAR 与 Xposed 层 JAR、Kotlin stdlib/reflect、annotations）、`app/src/main/jniLibs/`（EGLC 0.17.0 JNI）与 `rust/`（EGLC 0.17.0 源码及 JNI 桥）。它们归各自作者所有，按其各自许可使用（EGLC 0.17.0 为 MIT，EGM/EGK 按其仓库许可）。
- `local.properties`、`build/`、`*.apk`、签名 keystore 等已列入 `.gitignore`，不会被提交。

## 安全说明

- 模块仅注入 `com.xiaomi.smarthome`，并在米家进程内工作；MCP 服务监听需要 `INTERNET` 权限，但仅用于本地 HTTP 监听，不访问外部网络。
- 中继广播优先校验宿主共享的 `files/relay_token`，并兼容外部模块经 Provider 下发的 token；只允许持有同一 token 的调用方触发米家进程操作。
- 源码中不包含任何个人 Token、设备 ID、家庭 ID、房间/设备名称、签名密钥或本机路径。
- Release APK 使用 Android debug 签名，仅供个人测试；如需分发请自行配置正式签名。

## 已知限制

- `list_scenes` / `run_scene` 场景入口尚未接入（返回 unsupported），不影响设备/房间/控制能力。
- 依赖米家 App 内部私有接口（`XmPluginHostApi` / `DeviceController` 等），米家版本升级后可能失效，需按实际版本验证。
- 仅支持 arm64-v8a（日志 JNI 库）。

## 免责声明

- 本项目为**非官方**第三方开源项目，与小米公司、米家 App 及其关联方没有任何关联、赞助或授权。
- 本项目仅用于学习研究、技术交流和个人合法的智能家居自动化。使用者应自行遵守所在地区法律法规以及米家/小米相关用户协议与服务条款，不得用于任何违法、侵权或干扰他人设备的用途。
- 通过本模块可执行真实的设备控制（开关、调光、空调、红外等），可能导致设备状态改变甚至产生安全/财产影响。请在非关键设备上充分测试，控制重要设备前自行确认风险。
- 软件按“现状”提供，不附带任何明示或暗示的担保；因使用、修改或分发本项目造成的任何直接或间接损失，作者不承担责任。


## 致谢与引用

本项目使用了以下作者组件与开源软件，感谢各项目的作者与贡献者：

- **EGM**（egm 0.5.3，Elegant Geek MCP Server SDK）：提供 Streamable HTTP MCP 服务端引擎、`@EgmTool` 注册、Bearer Token 与 `EgmClientPrompt` 一键接入提示词；本项目使用移除内置 `EgmNative` 的 patched AAR，由宿主模块按需提取加载 `libegm_jni.so`。
- **EGK**（egk 4.0.1 / egk-xposed 4.0.1，Elegant Geek KeepAlive SDK）：LSPosed 模式下复用米家已有前台服务实现后台保活、固定通知模板与系统白名单引导（`EgkPowerGuide`）。
- **EGLC**（eglc 0.17.0，Elegant Geek Log Core）：纯 Rust 结构化日志 SDK，含 `eglc-core`、`eglc-storage`、`eglc-query`、`eglc-export` 组件；本项目通过自建 `jni` 桥 crate 接入 Android 进程。
- **libxposed API**（api 102.0.0）：LSPosed 模块编译期 API（`compileOnly`）。
- **Kotlin 标准库与反射**（kotlin-stdlib 2.4.20、kotlin-reflect 2.4.20）：EGM / EGK SDK 运行时依赖。
- **JetBrains Annotations**（annotations 23.0.0）：Kotlin 运行时注解依赖。
- **JUnit**（junit 4.13.2）：单元测试框架（仅测试使用）。
- **jni**（jni 0.21）与 **serde_json**（1）：EGLC JNI 桥与 JSON 序列化依赖。
- **log**（log 0.4）：EGLC 可选 `log-bridge` feature 的 Rust 日志门面依赖。

## 许可证

Copyright (c) 2026 ElegantGeek (Elegant Geek)

本仓库除第三方组件外，原创代码与文档均以 **GNU Affero General Public License v3.0 or later（AGPL-3.0-or-later）** 授权发布，完整条款见根目录 [`LICENSE`](LICENSE)（GNU AGPL v3 全文）。

要点（以 `LICENSE` 全文为准）：

- 你可以自由使用、修改、再分发本项目，但必须保留版权署名与许可声明；
- **分发修改版或通过本项目提供网络服务**（例如将本模块或其修改版部署为你自己的 MCP 服务供他人使用）时，须以 AGPL-3.0-or-later 开源你修改/分发/运行的完整对应源码，并为用户提供获取源码的方式；
- 本软件不含任何担保，详见 `LICENSE` 中 Warranty / Liability 条款。

**双授权说明**：如需闭源使用或商业授权（包含但不限于不希望公开修改源码的商业产品、闭源分发、商业服务），请通过 GitHub（[@ElegantGeek](https://github.com/ElegantGeek)）或本仓库 Issues 联系作者另行取得书面商业授权。除此之外不附加任何与 AGPL-3.0-or-later 冲突的额外限制。