# 米家 MCP（EG-MiHomeMcp）
> 把米家 App 的设备能力通过标准 MCP 开放给任意 AI 客户端的 LSPosed 模块

## 功能
- 标准 MCP（Streamable HTTP + JSON-RPC 2.0）：EGM 0.7.0 服务端、bindAddresses / network.addresses 多选具体 IPv4（默认 127.0.0.1，不自动追加任何地址、无 0.0.0.0 通配；EgmNetworkAddress 3 参构造、无 isLoopback 回环专用字段，127.0.0.1 仅为普通可选项；旧 network.mode/selectedIps/bind.address 迁移报错）、强制 Bearer Token、11 个 @EgmTool（完整 readOnly/destructive/idempotent/openWorld 注解与整数参数契约）、EgmStatus 全量状态、EgmClientPrompt 四段接入提示词；Android AAR 仅开放 @EgmTool 注册，resources/prompts/completions 仅 Rust EgmServerBuilder 提供、status.capabilities 原样返回
- 米家设备能力开放：仅注入米家宿主进程，复用原生 DeviceController 与能力树，支持设备列表/状态查询、开关与属性读写、音箱播放、设备属性刷新等 MCP 工具；list_scenes/run_scene 当前未接入并返回不支持
- 设置面板保持米家原生样式：启用/停服务、端口（默认 18988）与 Token 管理、监听地址多选（127.0.0.1 为普通项，文案不称回环专用；network_interfaces 不输出 is_loopback）、AI 接入提示词、日志查询与导出二级页（过滤/游标分页/统计/JSONL 导出/清空）
- EGLC 0.17.0 纯 Rust 结构化日志：JNI 加载、Trace 级存储、完整过滤与游标分页、按条件 JSONL 导出、统计、clear(before_ns)、幂等 nativeClose、自动分段与旧分段清理、JNI 全入口 catch_unwind
- 彻底移除 EGK 后台保活集成：无 EGK 依赖 jar/桥接类/调用点，设置面板无保活/系统白名单入口，Manifest 不新增保活组件

## 技术栈 / 目录
- 技术栈：Android（Java，minSdk 31 / targetSdk 35，arm64-v8a）、LSPosed / libxposed API 102、EGM 0.7.0（Kotlin MCP 服务端 SDK，egm V2.0.1）、EGLC 0.17.0（Rust JNI 结构化日志，eglc V0.18.2）、Gradle 8.13
- 关键目录：app/src/main/java/com/elegantgeek/mihomemcp、app/libs、rust/eglc、rust/mihome-mcp-rs、docs

## 构建与运行
```bash
# 安装依赖
Android 设备已启用 LSPosed，作用域勾选「米家」；按 Release 安装 APK 后强行停止并重新打开米家

# 构建
JAVA_HOME=<JDK 17> ANDROID_HOME=<Android SDK 35> gradle assembleRelease --offline --no-daemon

# 运行
米家「我的 → 设置 → 米家 MCP」启用服务并复制 AI 接入提示词

# 测试 / 校验
gradle testReleaseUnitTest --offline --no-daemon；cd rust/mihome-mcp-rs && cargo test --offline
```

## 使用
安装 MiHomeMcp APK 后在 LSPosed 中启用模块并勾选作用域「米家」，强行停止并重开米家；进入「我的 → 设置 → 米家 MCP」启用服务，默认端点为 http://127.0.0.1:18988/mcp（仅监听勾选的具体 IPv4 地址，127.0.0.1 为普通可选项，需要本机访问请勾选），复制 AI 接入提示词或使用 Bearer Token 接入任意 MCP 客户端；端口档案固定 ~/.mcp/mcp-ports.md 并由 mcp-link 治理。

## 版本与发布
- 当前版本：1.9.0
- 产物 / 下载：GitHub Releases：https://github.com/ElegantGeek/MiHomeMcp/releases

## 关于与致谢

本项目使用了以下作者组件与开源软件，感谢各项目的作者与贡献者：

- **EGM**（egm 0.7.0，Elegant Geek MCP Server SDK）：提供 Streamable HTTP MCP 服务端引擎、`@EgmTool` 注册、Bearer Token、`bindAddresses` 具体 IPv4 多选（3 参地址、无回环专用字段）、`EgmStatus` 与 `EgmClientPrompt` 接入提示词；本项目使用移除内置 `EgmNative` 的 patched AAR，由宿主模块按需提取加载 `libegm_jni.so`。
- **EGLC**（eglc 0.17.0，Elegant Geek Log Core）：纯 Rust 结构化日志 SDK，含 `eglc-core`、`eglc-storage`、`eglc-query`、`eglc-export` 组件；本项目通过自建 `jni` 桥 crate 接入 Android 进程。
- **libxposed API**（api 102.0.0）：LSPosed 模块编译期 API（`compileOnly`）。
- **Kotlin 标准库与反射**（kotlin-stdlib 2.4.20、kotlin-reflect 2.4.20）：EGM SDK 运行时依赖。
- **JetBrains Annotations**（annotations 23.0.0）：Kotlin 运行时注解依赖。
- **JUnit**（junit 4.13.2）：单元测试框架（仅测试使用）。
- **jni**（jni 0.21）与 **serde_json**（1）：EGLC JNI 桥与 JSON 序列化依赖。
- **log**（log 0.4）：EGLC 可选 `log-bridge` feature 的 Rust 日志门面依赖。

## 许可证

Copyright (c) 2026 ElegantGeek (Elegant Geek)

本仓库除第三方组件外，原创代码与文档均以 **GNU Affero General Public License v3.0 or later（AGPL-3.0-or-later）** 授权发布，完整条款见根目录 [`LICENSE`](LICENSE)（GNU AGPL v3 全文）。

**双授权说明**：如需闭源使用或商业授权（包含但不限于不希望公开修改源码的商业产品、闭源分发、商业服务），请通过 GitHub（[@ElegantGeek](https://github.com/ElegantGeek)）或本仓库 Issues 联系作者另行取得书面授权。
