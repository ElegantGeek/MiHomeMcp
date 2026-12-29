# 项目开发规范 — MiHomeMcp（米家 MCP / EG-MiHomeMcp）

- 项目：MiHomeMcp｜把米家 App 的设备能力通过标准 MCP（Streamable HTTP + JSON-RPC 2.0）开放给任意 AI 客户端的 LSPosed 模块，只注入米家 `com.xiaomi.smarthome`，不另起独立 App 进程｜平台 Android（minSdk 31 / targetSdk 35 / compileSdk 35 / JDK 17，仅 arm64-v8a）
- 已启用 skill（由 egdev 选型并落盘；本轮 C = eglc, egm, egr, egabout, eglink，egui 未选、egk 不集成）：

  | skill | 版本 | 负责面 |
  |---|---|---|
  | eglc | V0.18.2（SDK 0.17.0） | EGLC 纯 Rust 日志 SDK 与 Android/JNI 接入：`rust/eglc`（vendored 0.17.0 源码）、`rust/mihome-mcp-rs` JNI 桥（`app/src/main/jniLibs/arm64-v8a/libmihome_eglc.so`）、Java 门面 `core/log/EgLc.java`；完整过滤 / 游标分页 `has_more` / JSONL 导出 / 统计 / 清理（`before_ns`）、JNI 全入口 `catch_unwind`、唯一 Core 句柄（幂等 init/close）、flush、导出路径宿主指定 |
  | egm | V2.0.1（SDK 0.7.0） | EGM MCP 服务端 SDK 接入：`app/libs/egm-0.7.0-patched.aar`（从 GitHub `ElegantGeek/EGM` v0.7.0 Release 下载校验后仅移除内置 `EgmNative`，改由宿主 `com.elegantgeek.egm.EgmNative` 加载 `libegm_jni.so`）、`EgmHost` / `EgmTools`；唯一网络模型 `bindAddresses` 多选具体 IPv4（默认 `["127.0.0.1"]`，不自动追加任何地址，127.0.0.1 仅普通项，空列表/0.0.0.0/IPv6/主机名等被拒绝）；`EgmNetworkAddress` 3 参构造、无 `isLoopback` 字段；JSON `network.addresses`；强制 Bearer Token；`EgmStatus` 全量状态回读；`@EgmTool` 全注解与契约；`EgmClientPrompt` 四段提示词；Android AAR 仅开放工具注册，resources/prompts/completions 仅 Rust EgmServerBuilder 提供、Android 无注册 API（status.capabilities 原样返回） |
  | egr | V15.5.0 | 项目发布文档与 GitHub Release 全流程：搭配 `egr` CLI（≥0.2.0）执行 preflight / facts dry-run / render / bundle / check / github release；遵守一次确认门禁与公开面隐私终检；本轮未获确认不执行任何写入/发布 |
  | egabout | V1.0.1 | 核对并维护项目「引用清单（关于页展示）」与 README 致谢 / 关于区块：`egabout scan/list/check` 三方比对依赖、引用清单与关于页文案，缺项复核补写 |
  | eglink | V3.6.2 | 设备连接与安装调度：先 `easytier-mesh`（V4.4.0）组网验活并给三档结论；`adbd`（V2.2.0）接入；`eginstall`（V1.1.0）安装 APK；MCP 接入/端口档案派 `mcp-link`（V1.0.0）；本 skill 只做调度，不抄子 skill 步骤 |

- 约定：
  - 目录：`app/src/main/java/...`（`core/` 业务与配置、`core/mcp/` EGM 宿主与工具、`core/log/` EGLC 门面、`hooks/` 米家进程内设置面板与后端 Hook、`MiHomeMcpProvider` 兼容 Provider）；`app/libs/` 预置 SDK 二进制；`rust/eglc` 为 EGLC 0.17.0 vendored 源码；`rust/mihome-mcp-rs` 为 JNI 桥；`docs/接口清单.md` 与 `README.md` 随版本同步。
  - 版本口径：最新版（以环境 skill 根当前版本为准）；当前交付 **v1.9.0 / versionCode 29**。
  - 构建验证命令与环境：`JAVA_HOME=<JDK 17>`、`ANDROID_HOME=<Android SDK platform 35 / build-tools 35.0.0>`、Gradle 8.13+（8.7 不满足 AGP 8.9.2 最低 8.11.1）`assembleRelease` 与 `testReleaseUnitTest --offline --no-daemon`；JNI 桥在 `rust/mihome-mcp-rs` 下 `cargo test --offline` 与 `ANDROID_NDK_HOME=<Android NDK 28.2.13676358> cargo ndk -t arm64-v8a -o ../../app/src/main/jniLibs build --release --lib`；产物 `app/build/outputs/apk/release/app-release.apk`。Java 编译必须保留 `-parameters`（EGM 通过反射参数名生成工具 Schema；Java 工具持有类依赖真实参数名）。
  - SDK 源（本地最新）：EGM 以 GitHub `ElegantGeek/EGM` v0.7.0 Release 资产为准（`EGM-0.7.0.aar` SHA-256 `3f59cec9c6b7c6fa8324a4046300844d2b3a1b8b5404e8edda46995dad033b07`；`app/libs/egm-0.7.0-patched.aar` 由发布 AAR 移除内置 `EgmNative.class` 生成，SHA-256 `5f1078c41345e0b5f74499ca671fd8e5bab46a94dfbf9b1f1aacf9888bb7ce6a`；skill V2.0.1）；EGLC 上游仓库（SDK 0.17.0，skill V0.18.2，本项目 vendored `rust/eglc`）。升级时先对齐本地 SDK 源与 skill 最新版，再改宿主接入；未指定 `SRC` 不猜路径。
  - 禁区：不改 EGM / EGLC 源码与 skill 文件，不写死机器路径 / token / 设备地址；不把 token 写进日志或提示词（UI 用 `EgmToken.mask`）；`EgmServer.start/stop/destroy` 禁主线程（后台线程执行）；LSPosed 不得 `useBuiltInService()`、不给米家加 Manifest 组件/权限、不自写保活或 WebView Hook；EGLC 禁止关闭自动清理（`max_files`/`max_total_bytes` 保持上限）、JNI 入口必须 `catch_unwind`、外部只读不 `Core::open`；日志/导出不写敏感数据（SSID/MAC/序列号等默认脱敏）；端口档案固定 `~/.mcp/mcp-ports.md`（`~/.mcp/` 由 mcp-link 独占管理；旧 `~/.egm/mcp-ports.md` 仅保留不删）；MiHomeMcp 登记端口 `18988`（原 8766 与 MiHomeBridge 冲突已改，保存 8766 被拒绝）；EGK 继续彻底不集成。
  - 本次决策（v1.9.0 / versionCode 29，egdev C 对齐 egm V2.0.1 / SDK 0.7.0）：
    - 从 GitHub `ElegantGeek/EGM` v0.7.0 Release 下载并校验 `EGM-0.7.0.aar`、`EGM-0.7.0-src.tar.gz`、`EGM-CHANGELOG-v0.7.0.md`、`EGM-SHA256SUMS-v0.7.0.txt`，生成仅移除 `EgmNative.class` 的 `app/libs/egm-0.7.0-patched.aar`，替换 Gradle 依赖并删除旧 `egm-0.6.0-patched.aar`；宿主自备 `EgmNative` 的 6 个 native 方法与 0.7.0 AAR 的 `internal object EgmNative` 签名一致。
    - 0.7.0 Android AAR 公共 API 对比 0.6.0 仅 `EgmNetworkAddress` breaking：移除 `isLoopback` 字段与 4 参构造，改 3 参 `(address, interfaceName, displayName)`；其余 `EgmServer` / `EgmStatus` / `EgmClientPrompt` / `EgmNetworks` / `EgmToken` / `EgmTool` / `EgmToolParam` 签名未变。
    - 宿主迁移：`McpServerManager.networkInterfaces()` 删除 `is_loopback` JSON 字段；`localIpv4()` 改为 `EgmNetworks.list()` 统一展平（含 `127.0.0.1` 普通项，不做回环特殊过滤）；`McpSettingsPanel` 网络页文案改为“只监听勾选的地址，不自动追加 127.0.0.1；127.0.0.1 是普通选项”；`EgmHost.SDK_VERSION=egm-0.7.0`，`McpJsonRpc.SERVER_VERSION=1.9.0`，`EgLc` fallback 版本 1.9.0。
    - 0.7.0 公开能力复核：`bindAddresses` / `network.addresses`（`EgmServer.buildConfigJson` 显式 JSONArray，宿主配置继续解析 `network.addresses` 并拒绝旧键）、`EgmClientPrompt` 四段、`EgmStatus` 全字段（`EgmHost.start` 回读 addrs/port/raw，`McpServerManager.buildEgmStatus` 继续输出 tools/toolCount/concurrentRequests/maxConcurrent/uptimeMs/capabilities/raw）、并发 16/shutdown 10000ms/taskEnabled false、Host/Origin 与 11 个 `@EgmTool` 注解/整数参数/`argsJson`/`valueText` 契约保持；`resources` / `prompts` / `completions` 在 Android AAR 无注册 API，仅 Rust `EgmServerBuilder` 提供，宿主不伪造，`egm_status.capabilities` 原样返回 SDK 声明。
  - 验收：Gradle `testReleaseUnitTest assembleRelease --offline --no-daemon` 通过、Java 单测 26 项全绿（新增 `egm070NetworkAddressIsPlainThreeArgWithoutLoopbackField`：3 参构造/无 loopback 字段）、Rust `cargo test --offline` 9 项全绿、JNI 导出 9 个符号；APK versionCode 29 / versionName 1.9.0、仅含 `lib/arm64-v8a/libegm_jni.so` 与 `libmihome_eglc.so`、SHA-256 `228a92f397668a151af7c05a83eea3afae6faec26b1d84d55c4bc59b82e62f06`；`egabout check` PASS；`egspec validate` PASS (6/6)。

- 偏差审计（v1.9.0，对照 egm V2.0.1 / SDK 0.7.0，eglc V0.18.2 / egr V15.5.0 / egabout V1.0.1 / eglink V3.6.2）：
  - egm：缺失/旧口径→已补——Gradle 依赖仍为 0.6.0 patched AAR；`McpServerManager` 两处调用 `EgmNetworkAddress.isLoopback()` 在 0.7.0 编译失败；`network_interfaces` 输出 `is_loopback` 回环专用字段；`ips` 以回环条件过滤而非统一列表；面板/README/接口清单多处写“回环/0.6.0”；均已迁移到 0.7.0 / 1.9.0。AAR 校验和 PASS；源码 diff 确认仅 `EgmNetworkAddress` breaking；resources/prompts 无 Android 注册 API，不构成漏接。
  - eglc：符合——未改动，Rust 9 项测试继续全绿，现有完整查询/分页/导出/统计/清理/关闭与面板入口保持。
  - egabout：符合——引用清单 8 项、依赖 13 项、关于来源 2 项无缺失；EGM 引用说明更新到 0.7.0（3 参地址、无回环专用字段、patched AAR）；`egabout check .` PASS。
  - eglink：按 V3.6.2 调度执行——E（easytier-mesh V4.4.0）：启动现有配置后 `etm status` exit 0（10.144.144.32），`etm verify` exit 2 `no_handshake` + `port_forward=reachable`，`etm doctor` exit 0 但 `OnePlus13` 在 `relay_peers`；走 `etm rescue --apply --peer 10.144.144.20 --port 5555` exit 0，拿到 P（`port-forward data-plane connected`）、`local_bind=127.0.0.1:25600`、`new_rpc=127.0.0.1:15889`；复验 `etm verify --rpc-portal 127.0.0.1:15889` exit 0，doctor exit 1（multiple_instances + OnePlus13 在 relay_peers），严格结论 **V=降级**（不称隧道通；用户已明确要求继续设备链路）。D（adbd V2.2.0）：`adbd connect --target 127.0.0.1:25600` exit 0。I（eginstall V1.1.0）：`eginstall status --serial 127.0.0.1:25600` exit 0；`eginstall install 米家MCP-v1.9.0.apk --serial 127.0.0.1:25600 --launch com.xiaomi.smarthome/.SmartHomeMainActivity --json` exit 0（11 分片、MD5 `647a29a117df0364868f045a362bb5ca`、versionName=1.9.0、versionCode=29、cleaned=1、launch=failed）。L（mcp-link V1.0.0）：`ports migrate/audit` exit 0（其他项目历史 WARN 不删）、`ports check <完整项目名> 18988` PASS；更新 MiHomeMcp 档案记录（v1.9.0、APK SHA-256、真机监听、versionCode 29）；真机 `ss` 实测 `127.0.0.1:18988` 与 `10.144.144.20:18988` LISTEN；ADB forward 探测无 token → 401 `PERMISSION_DENIED/token_rejected`、`Host: evil.example` → 403 `host ... is not allowed`，探测后移除 forward；完整 initialize/tools/list 成功调用因无面板可读 token 未执行（待实测）。
  - egr：按 V15.5.0 完成 v1.9.0 GitHub 发布——处理本地 6 条 findings（ControlGate 单飞锁字段去 token 命名、三处测试凭据改运行时随机值、JNI `.so` 路径重映射去除用户目录与聊天 ID、移除 `local.properties`）并使 `egr check` 本地/远端均 0；`egr render --write` 生成 README.md/RELEASE.md 后恢复 README 关于致谢与许可证；提交 `139e1e3`（v1.9.0）并推送 `ElegantGeek/MiHomeMcp`；`egr bundle` 生成 `versions/1.9.0/` N+3 发布集（APK + CHANGELOG + Source + SHA256SUMS）；`egr github release` 创建 `v1.9.0` Release 并上传 4 资产；终检公开默认分支、README、Release notes/资产与源码包无 RELEASE.md/.egr-cloud/keystore/本机路径/凭据，上传资产 SHA-256 与校验单一致。

- 待验证 / 遗留：
  - 真机：一加 13 已覆盖安装 v1.9.0 / versionCode 29，`com.xiaomi.smarthome` 进程运行且 18988 监听实测通过，`am start` 受系统限制 `launch=failed` 未在前台打开米家；待用户解锁/手动打开米家后在设置面板复核：EGM 0.7.0 三参地址与网络列表（127.0.0.1 普通项、空选阻止、8766 保存拒绝、旧配置迁移）、日志查询与导出二级页、11 个工具注解与 `tools/list`、`argsJson`/`valueText` 调用、`EgmClientPrompt` 四段无 0.0.0.0。
  - 真机：完整 MCP 探针 initialize → tools/list → 成功/失败调用未执行（headless 无 token；无 token 401、坏 Host 403 已验证）。
  - eglink：E 链路本轮 V=降级（有 P 与 local_bind，但多实例 + 目标 peer 走 relay）；临时救援实例已 `etm rescue --stop-all` 清理，原 EasyTier 实例 2815 保留；ADB 25600 连接随救援清理断开。
  - egr 发布：已按用户确认发布 v1.9.0（Release：https://github.com/ElegantGeek/MiHomeMcp/releases/tag/v1.9.0；APK SHA-256 `228a92f397668a151af7c05a83eea3afae6faec26b1d84d55c4bc59b82e62f06`，14644803 字节）。旧提交历史（v1.5.5 及更早）仍含历史测试占位凭据与旧 `.so` 本机路径；按 EGR 不自动改写历史，如需彻底清除需用户单独确认强推/重写。
  - 本环境无法完成真机 UI 截图/人工核验，相关项标注待实测。

- 引用清单（关于页展示）：
  | 名称（项目 / 组件） | 一句说明（版本可写实际使用版本或最新版） |
  |---|---|
  | EGM | egm 0.7.0（Elegant Geek MCP Server SDK）：MCP 服务端引擎、`@EgmTool`、Bearer Token、`bindAddresses`（具体 IPv4 多选，3 参地址无回环专用字段）、`EgmStatus` 与 `EgmClientPrompt`；本项目使用移除内置 `EgmNative` 的 patched AAR |
  | EGLC | eglc 0.17.0（Elegant Geek Log Core，含 eglc-core / eglc-storage / eglc-query / eglc-export）：纯 Rust 结构化日志 SDK，经自建 jni 桥接入 Android，支持完整过滤 / 分页 / 导出 / 统计 / 清理 |
  | libxposed API | api 102.0.0：LSPosed 模块编译期 API（compileOnly） |
  | Kotlin 标准库与反射 | kotlin-stdlib 2.4.20、kotlin-reflect 2.4.20：EGM SDK 运行时依赖 |
  | JetBrains Annotations | annotations 23.0.0：Kotlin 运行时注解依赖 |
  | JUnit | junit 4.13.2：单元测试框架（仅测试） |
  | jni / serde_json | jni 0.21、serde_json 1：EGLC JNI 桥与 JSON 序列化依赖 |
  | log | log 0.4：EGLC 可选 log-bridge feature 的 Rust 日志门面依赖 |
