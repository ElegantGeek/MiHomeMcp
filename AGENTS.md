# 项目开发规范 — MiHomeMcp（米家 MCP / EG-MiHomeMcp）

- 项目：MiHomeMcp｜把米家 App 的设备能力通过标准 MCP（Streamable HTTP + JSON-RPC 2.0）开放给任意 AI 客户端的 LSPosed 模块，只注入米家 `com.xiaomi.smarthome`，不另起独立 App 进程｜平台 Android（minSdk 31 / targetSdk 35 / compileSdk 35 / JDK 17，仅 arm64-v8a）
- 已启用 skill（由 egdev 选型并落盘，后续会话直接继承，不重复询问）：

  | skill | 版本 | 负责面 |
  |---|---|---|
  | egm | V1.5.5（SDK 0.5.3） | EGM MCP 服务端 SDK 接入：`app/libs/egm-0.5.3-patched.aar`（仅移除内置 `EgmNative`，改由宿主 `com.elegantgeek.egm.EgmNative` 提取加载 `libegm_jni.so`）、`EgmHost` / `EgmTools`、网络两模式（`Selected(ips)` 默认 `["127.0.0.1"]`，不自动叠加回环，空选报错；`All` 仅 `0.0.0.0`，带风险提示）、强制 Bearer Token、`@EgmTool` 工具、SDK 内置 `EgmClientPrompt` 极简四段提示词、状态与探针验收 |
  | egk | V4.1.1（SDK 4.0.1 / versionCode 11） | EGK 后台保活 SDK（LSPosed xposed 模式）：`app/libs/egk-4.0.1.jar` + `egk-xposed-4.0.1.jar`，只在米家主进程 `EgkBridge.install()` 里 `Egk.init` + `EgkXposed.installUniversal`，复用米家已有 FGS；固定通知模板 `projectName("米家")`；开关 `EgkConfig.EnabledController`（读写宿主持久化偏好）+ `enabledCallback` 接收通知「停止保活」；不引入 WebView 子项目；设置面板交付目标 App 的系统白名单（SYS）三步引导（`Egk.powerGuideSteps()` / `Egk.openPowerGuideStep()`），未完成前不判定保活失效 |
  | eglc | V0.18.2（SDK 0.17.0） | EGLC 纯 Rust 日志 SDK 与 Android/JNI 接入：`rust/eglc`（vendored 0.17.0 源码）、`rust/mihome-mcp-rs` JNI 桥（产物 `app/src/main/jniLibs/arm64-v8a/libmihome_eglc.so`）、Java 门面 `core/log/EgLc.java`；统一结构化日志、自动清理旧分段、JNI 全入口 `catch_unwind`、写入/查询/导出前 flush、导出路径由宿主指定 |

- 约定：
  - 目录：`app/src/main/java/...`（`core/` 业务与配置、`core/mcp/` EGM 宿主与工具、`core/log/` EGLC 门面、`hooks/` 米家进程内设置面板与 EGK 桥、`MiHomeMcpProvider` 兼容 Provider）；`app/libs/` 预置 SDK 二进制；`rust/eglc` 为 EGLC 0.17.0 vendored 源码；`rust/mihome-mcp-rs` 为 JNI 桥；`docs/接口清单.md` 与 `README.md` 随版本同步。
  - 版本口径：最新版（以环境 skill 根当前版本为准）；当前交付 v1.6.2 / versionCode 26。
  - 构建验证命令与环境：`JAVA_HOME=/home/user/jdk-17.0.13+11`、`ANDROID_HOME=/home/user/android-sdk`（platform 35 / build-tools 35.0.0）、Gradle 8.13+（本机缓存 `/home/user/.gradle/wrapper/dists/gradle-8.13-bin/*/gradle-8.13/bin/gradle`，8.7 不满足 AGP 8.9.2 最低 8.11.1）`assembleRelease` 与 `testReleaseUnitTest`；JNI 桥在 `rust/mihome-mcp-rs` 下 `cargo test --offline` 与 `ANDROID_NDK_HOME=/home/user/android-sdk/ndk/28.2.13676358 cargo ndk -t arm64-v8a -o ../../app/src/main/jniLibs build --release --lib`；产物 `app/build/outputs/apk/release/app-release.apk`。
  - SDK 源（本地最新）：EGK `/home/user/EGK-4.0.1`（4.0.1，skill V4.1.1，与 `/home/user/Doubao/chats/38437732503823618/EGK` 一致）；EGM 升级时以 GitHub `ElegantGeek/EGM` v0.5.3 Release 资产为准（本地参考 `/home/user/EGM-0.5.3-dl/EGM`，skill V1.5.5）；EGLC `/home/user/eglc`（SDK 0.17.0，skill V0.18.2）。升级时先对齐本地 SDK 源与 skill 最新版，再改宿主接入；未指定 `SRC` 不猜路径。
  - 禁区：不改 EGK / EGM / EGLC 源码与 skill 文件，不写死机器路径 / token / 设备地址；不把 token 写进日志或提示词（UI 用 `EgmToken.mask`）；`EgmServer.start/stop/destroy` 禁主线程（后台线程执行）；LSPosed 不得 `useBuiltInService()`、不给米家加 Manifest 组件/权限、不自写保活或 WebView Hook；EGLC 禁止关闭自动清理（`max_files`/`max_total_bytes` 保持上限）、JNI 入口必须 `catch_unwind`、外部只读不 `Core::open`；日志/导出不写敏感数据（SSID/MAC/序列号等默认脱敏）。
  - 本次决策（v1.6.2 / versionCode 26）：强制对齐最新版（egm V1.5.5 / SDK 0.5.3、egk V4.1.1 / SDK 4.0.1、eglc V0.18.2 / SDK 0.17.0）。EGM 网络改为两模式：`Selected(ips)`（默认 `["127.0.0.1"]`，只绑勾选 IPv4、不自动叠加回环，空 Selected 在 UI 阻止保存、HostApi/Provider 返回错误，EgmHost 按 SDK 规则报错）与 `All`（`0.0.0.0`，UI 风险提示并隐藏勾选列表）；配置 JSON 只写 `selected` / `all`；历史 `loopback` 与 `bind_all` 自动迁移为 `selected + 127.0.0.1` / 对应模式；AI 提示词改用 SDK 内置 `EgmClientPrompt` 极简四段（固定头 + 端点 + 单独一行 `端口：<port>` + `Authorization`，`All` 原样输出 `0.0.0.0`），删除宿主自拼提示词类。EGK 设置面板新增「后台保活 · 系统白名单（保活前置）」三步引导。UI 保持米家原生 1:1 样式（复刻「更多设置」二级页，不改整体视觉）。
  - 验收：Gradle `assembleRelease` 通过、`testReleaseUnitTest` 全绿（21 项，含网络模式配置规则）、`cargo test --offline` 全绿（EGLC 验收 7 项）、JNI `.so` 导出 8 个 `Java_com_elegantgeek_mihomemcp_core_log_EgLc_native*` 符号；APK versionCode 26 / versionName 1.6.2、仅含 `libegm_jni.so` 与 `libmihome_eglc.so`；真机项（两模式绑定/勾选/空选阻止、`All` 端点、通知「停止保活」同步停 MCP、SYS 三步引导跳转、日志面板与导出）无法在本环境执行时须在交付中标注待实测。

- 偏差审计（v1.6.2，对照 egm V1.5.5 / egk V4.1.1 / eglc V0.18.2）：
  - egm：偏差——宿主仍为 0.4.0 三模式（含已移除的 Loopback、Selected 叠加回环/空选退化、All 拼本机网卡端点）、自拼提示词且含模式/请求头等冗余文案、AAR 为 0.4.0。修复——升级 `egm-0.5.3-patched.aar`，移除主机自拼 `EgmClientPrompt`，改两模式 + 历史迁移 + 空 Selected 阻止/报错，状态与提示词改用 SDK 0.5.3 契约（`network.mode` 仅 selected/all、`EgmClientPrompt` 极简四段、All 原样 0.0.0.0）。
  - egk：偏差——jar 为 4.0.0，缺少 SYS 三步引导交付。修复——升级 `egk-4.0.1.jar` + `egk-xposed-4.0.1.jar`；设置面板新增三步引导（`powerGuideSteps/openPowerGuideStep`，失败显示 `Step.path`）并在 README/接口清单说明保活验证前置；`projectName("米家")`、`EnabledController`/`enabledCallback`、`autoServiceClass()`、无 `useBuiltInService()` 保持不变并复核符合。
  - eglc：符合——vendored `rust/eglc` 与上游 0.17.0 源码一致；JNI 桥全入口 `catch_unwind`、`panic=unwind`、flush、重复 init 幂等、自动清理（`max_files=8` / `max_total_bytes=32MiB`）、导出路径宿主指定；仅同步注释到 V0.18.2。

- 待验证 / 遗留：
  - 真机：Selected 仅勾选单个非回环地址时 127.0.0.1 不可达（符合不叠加回环契约）、只勾 127.0.0.1 仅本机、勾多地址/仅回环、空选阻止保存与 HostApi 报错、All 绑定 0.0.0.0 与风险提示、`EgmClientPrompt` 四段输出（含唯一端口行、All 为 0.0.0.0）。
  - 真机：EGK 4.0.1 在米家 Xposed 模式下安装/`resolvedServiceClass`、通知「停止保活」同步停 MCP、SYS 三步引导跳转与 ColorOS 回落路径、通知权限/息屏亮屏/最近任务清理/重启。
  - 真机：日志面板查询、JSONL 导出与旧分段自动清理。
  - 本环境无 adb 设备，以上未实测；未推 GitHub、未发 Release。

- 引用清单（关于页展示）：
  | 名称（项目 / 组件） | 一句说明（版本可写实际使用版本或最新版） |
  |---|---|
  | EGM | egm 0.5.3（Elegant Geek MCP Server SDK）：MCP 服务端引擎、`@EgmTool`、Bearer Token 与 `EgmClientPrompt`；本项目使用移除内置 `EgmNative` 的 patched AAR |
  | EGK | egk 4.0.1 / egk-xposed 4.0.1（Elegant Geek KeepAlive SDK）：LSPosed 模式复用宿主 FGS 保活、固定通知模板与 `EgkPowerGuide` 系统白名单引导 |
  | EGLC | eglc 0.17.0（Elegant Geek Log Core，含 eglc-core / eglc-storage / eglc-query / eglc-export）：纯 Rust 结构化日志 SDK，经自建 jni 桥接入 Android |
  | libxposed API | api 102.0.0：LSPosed 模块编译期 API（compileOnly） |
  | Kotlin 标准库与反射 | kotlin-stdlib 2.4.20、kotlin-reflect 2.4.20：EGM / EGK 运行时依赖 |
  | JetBrains Annotations | annotations 23.0.0：Kotlin 运行时注解依赖 |
  | JUnit | junit 4.13.2：单元测试框架（仅测试） |
  | jni / serde_json | jni 0.21、serde_json 1：EGLC JNI 桥与 JSON 序列化依赖 |
  | log | log 0.4：EGLC 可选 log-bridge feature 的 Rust 日志门面依赖 |