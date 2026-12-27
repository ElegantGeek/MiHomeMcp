# 项目开发规范 — MiHomeMcp（米家 MCP / EG-MiHomeMcp）

- 项目：MiHomeMcp｜把米家 App 的设备能力通过标准 MCP（Streamable HTTP + JSON-RPC 2.0）开放给任意 AI 客户端的 LSPosed 模块，只注入米家 `com.xiaomi.smarthome`，不另起独立 App 进程｜平台 Android（minSdk 31 / targetSdk 35 / compileSdk 35 / JDK 17，仅 arm64-v8a）
- 已启用 skill（由 egdev V1.1.1 选型并落盘，后续会话直接继承，不重复询问）：

  | skill | 版本 | 负责面 |
  |---|---|---|
  | egm | V1.4.4（SDK 0.4.0） | EGM MCP 服务端 SDK 接入：`app/libs/egm-0.4.0-patched.aar`（移除内置 `EgmNative` 以使用宿主的 `com.elegantgeek.egm.EgmNative` 提取加载）、`EgmHost` / `EgmTools` / `EgmClientPrompt`、网络三模式（Loopback / Selected(ips) / All）、强制 Bearer Token、`@EgmTool` 工具、状态与探针验收 |
  | egk | V4.0.2（SDK 4.0.0） | EGK 后台保活 SDK（LSPosed xposed 模式）：`app/libs/egk-4.0.0.jar` + `egk-xposed-4.0.0.jar`，只在米家主进程 `EgkBridge.install()` 里 `Egk.init` + `EgkXposed.installUniversal`，复用米家已有 FGS；固定通知模板 `projectName("米家")`；开关 `EgkConfig.EnabledController`（读写宿主持久化偏好）+ `enabledCallback` 接收通知「停止保活」；不引入 WebView 子项目 |
  | eglc | V0.18.0（SDK 0.17.0） | EGLC 纯 Rust 日志 SDK 与 Android/JNI 接入：`rust/eglc`（vendored 0.17.0 源码）、`rust/mihome-mcp-rs` JNI 桥（产物 `app/src/main/jniLibs/arm64-v8a/libmihome_eglc.so`）、Java 门面 `core/log/EgLc.java`；统一结构化日志、自动清理旧分段、JNI 入口 `catch_unwind`、导出路径由宿主指定 |

- 约定：
  - 目录：`app/src/main/java/...`（`core/` 业务与配置、`core/mcp/` EGM 宿主与工具、`core/log/` EGLC 门面、`hooks/` 米家进程内设置面板与 EGK 桥、`MiHomeMcpProvider` 兼容 Provider）；`app/libs/` 预置 SDK 二进制；`rust/eglc` 为 EGLC 0.17.0 vendored 源码；`rust/mihome-mcp-rs` 为 JNI 桥；`docs/接口清单.md` 与 `README.md` 随版本同步。
  - 构建：`JAVA_HOME=/home/user/jdk-17.0.13+11`、`ANDROID_HOME=/home/user/android-sdk`（platform 35 / build-tools 35.0.0）、Gradle 8.13+（本机缓存 `/home/user/.gradle/wrapper/dists/gradle-8.13-bin/*/gradle-8.13/bin/gradle`，8.7 不满足 AGP 8.9.2 最低 8.11.1）`assembleRelease`；JNI 桥在 `rust/mihome-mcp-rs` 下 `cargo test --offline` 与 `ANDROID_NDK_HOME=/home/user/android-sdk/ndk/28.2.13676358 cargo ndk -t arm64-v8a -o ../../app/src/main/jniLibs build --release --lib`；产物 `app/build/outputs/apk/release/app-release.apk`。
  - SDK 源（本地最新）：EGK `/home/user/EGK`（4.0.0，skill V4.0.2）；EGM `/home/user/EGM`（0.4.0，skill V1.4.4）；EGLC `/home/user/eglc`（SDK 0.17.0，skill V0.18.0）。升级时先对齐本地 SDK 源与 skill 最新版，再改宿主接入；未指定 `SRC` 不猜路径。
  - 禁区：不改 EGK / EGM / EGLC 源码与 skill 文件，不写死机器路径 / token / 设备地址；不把 token 写进日志或提示词（UI 用 `EgmToken.mask`）；`EgmServer.start/stop/destroy` 禁主线程（后台线程执行）；LSPosed 不得 `useBuiltInService()`、不给米家加 Manifest 组件/权限、不自写保活或 WebView Hook；EGLC 禁止关闭自动清理（`max_files`/`max_total_bytes` 保持上限）、JNI 入口必须 `catch_unwind`、外部只读不 `Core::open`；日志/导出不写敏感数据（SSID/MAC/序列号等默认脱敏）。
  - 本次决策（v1.6.1 / versionCode 25）：强制对齐最新版（EGK 4.0.0 + skill V4.0.2、EGM 0.4.0 + skill V1.4.4、EGLC 0.17.0 + skill V0.18.0）；补齐 EGM 0.4.0 网络三模式：设置面板「网络访问」可选 仅本机回环 / 仅所选地址（`EgmNetworks.list()` 勾选 + `EgmNetworks.validateIpLiteral()` 校验，空选退化为仅回环）/ 全部网卡（UI 与文档带风险提示），配置键 `network_mode` + `selected_ips`（兼容旧 `bind_all` 迁移）；UI 保持米家原生 1:1 样式（复刻「更多设置」二级页，不改整体视觉）。
  - 验收：Gradle `assembleRelease` 通过、`cargo test --offline` 全绿、JNI `.so` 导出 8 个 `Java_com_elegantgeek_mihomemcp_core_log_EgLc_native*` 符号；真机项（三模式绑定/勾选/退化回环、通知「停止保活」同步停 MCP、日志面板与导出）无法在本环境执行时须在交付中标注待实测。