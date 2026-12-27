# EGLC SDK · Elegant Geek Log Core

<p align="center"><img src="assets/brand/eglc-icon-192.png" width="112" alt="EGLC logo"></p>

> 本目录是 EGLC 的 Rust SDK 产物；仓库首页见 [../README.md](../README.md)，AI 接入技能见 [../skill/README.md](../skill/README.md)。

**EGLC** 是给 Rust 宿主用的嵌入式全能日志 SDK：结构化记录、带 CRC32 的分段存储、稀疏索引、游标分页查询、统计与 JSONL 导出。纯 Rust、默认零依赖、`#![forbid(unsafe_code)]`。

只提供 Rust 接口：不内置 MCP 服务端、不带 Web Demo、不含平台适配层。界面、导出后的分享方式、是否对接 MCP，都由宿主自己决定。

## 特性

- **结构化日志**：`log(level, target, message, fields)` 与 `trace` / `debug` / `info` / `warn` / `error` / `fatal` 便捷方法；自动带上 `seq`、纳秒时间戳、源文件、行号与线程号。
- **崩溃安全**：每帧 CRC32；读取端在第一个损坏帧处停止，进程被杀只丢尾部未写完的帧。可选 feature `panic-hook` 提供 `install_panic_hook()`，panic 写入独立的 `*-crash-*.lgc` 分段（同一帧格式，仍可被正常查询/导出）。
- **分段与保留策略**：`max_file_bytes`、`max_files`、`max_age_days`、`max_total_bytes` 四重约束，打开和轮转时自动裁剪。
- **查询**：按级别区间、时间、target 前缀、关键字过滤；`OldestFirst` 文件偏移游标 / `NewestFirst` `rev:` 游标稳定分页，倒序查询走 `.idx` 稀疏索引。
- **导出**：`export(dir, query, out_path)` 流式写 JSONL；`export_new` 用 `create_new` 原子占名不覆盖；`Record::to_json_line()` / `Page::to_jsonl()` 提供同编码的内存文本。文件名和目录由宿主决定。
- **同步 / 异步写入**：`queue_capacity = 0` 默认同步；设为正数启用有界队列，队列满返回 `WouldBlock`，并用 `health()` 看排队、丢弃、写失败。
- **只读入口**：`eglc::query` / `eglc::export` / `eglc::collect_stats` 让外部进程直接读日志目录，不创建 Writer、不触发 retention。
- **可选 `log` 门面**：feature `log-bridge` + `install_log_bridge()`，第三方 crate 的 `log::info!` 等宏写入同一条日志流。
- **方便对接 MCP**：每个能力都是独立 Rust 接口；宿主可以自行包成 MCP 工具（映射表见 [docs/MCP.md](docs/MCP.md)）。

## 安装

```toml
[dependencies]
eglc = { path = "vendor/EGLC/SDK" }
# 或：eglc = { git = "https://github.com/ElegantGeek/eglc", branch = "main", package = "eglc" }
# 可选：eglc = { path = "vendor/EGLC/SDK", features = ["log-bridge", "panic-hook"] }
```

默认只依赖 `std`；`log-bridge` 额外引入 `log ^0.4`；`panic-hook` 无额外依赖。

## 快速开始

```rust
use eglc::{Config, Core, Level, Query};

let core = Core::open(Config {
    dir: "logs".into(),        // 宿主决定日志目录
    app_id: "my_app".into(),   // 宿主项目名，进入分段文件名，不要写 EGLC
    ..Config::default()
})?;
core.info("app", "cold start", r#"{"version":"0.17.0"}"#)?;
core.warn("net", "slow request", r#"{"ms":1200}"#)?;

let page = core.query(&Query {
    min_level: Some(Level::Warn),
    ..Query::default()
})?;
let out = core.dir().join("export.jsonl");
let count = core.export(&Query::default(), &out)?;
println!("{count} records -> {}", out.display());
# Ok::<(), std::io::Error>(())
```

导出文件是 JSON Lines（每行一个 JSON 对象），路径由宿主指定，不是 TXT。

## 配置（`Config` 默认值）

| 字段 | 默认 | 说明 |
|---|---|---|
| `dir` | `logs` | `.lgc` 分段所在目录，`open` 时创建 |
| `app_id` | `app` | 项目名，参与分段文件名清洗，保持稳定 |
| `process_tag` | `main` | 区分同项目多进程（`main`、`push`…） |
| `max_file_bytes` | 8 MiB | 单分段轮转阈值 |
| `max_files` | 8 | 保留分段数 |
| `max_age_days` | 0（关闭） | 按天清理 |
| `max_total_bytes` | 64 MiB（0 关闭） | 目录总字节预算 |
| `fsync` | `FsyncPolicy::Batched` | `Never` / `Batched`（≤500ms）/ `Always` |
| `min_level` | `Info` | 低于此级别的记录直接丢弃 |
| `console` | `false` | 镜像到 stderr，联调期使用 |
| `queue_capacity` | `0` | 0=同步；>0=有界异步队列 |

## 接口一览

| 能力 | 入口 |
|---|---|
| open | `eglc::Core::open` |
| 写入 | `eglc::Core::log` / `log_at` / `trace` / `debug` / `info` / `warn` / `error` / `fatal` / `write_record` |
| query | `eglc::Core::query`；只读进程 `eglc::query(dir, &q)` |
| export | `eglc::Core::export`；只读进程 `eglc::export(dir, &q, path)` / `eglc::export_new(dir, &q, path)` |
| stats | `eglc::Core::stats` / `eglc::Core::health`；只读进程 `eglc::collect_stats(dir, 0)` |
| clear / flush | `eglc::Core::clear` / `eglc::Core::flush` |
| panic / log | feature `panic-hook` + `install_panic_hook`；feature `log-bridge` + `install_log_bridge` |
| 编码 | `Record::to_json_line()`、`Page::to_json()` / `Page::to_jsonl()`、`eglc::record_json` |

完整签名、字段与语义见 [docs/API.md](docs/API.md)。

## 对接到 MCP（宿主自己做）

EGLC 不提供 MCP 服务端、二进制或 feature。日志写出、查询、导出、统计每个都是普通 Rust 接口，宿主（或宿主自己起的只读本地进程）可以把它们直接包成自己的 MCP 工具：

| 常见 MCP 工具 | 直接用 EGLC 的接口 |
|---|---|
| 现场诊断 triage | `query(Order::NewestFirst)` 取最新 error/fatal + `stats()` + `health()` |
| 查询 query_logs | `query(&Query)`，筛选字段与 `next_cursor` 一一透传；`Page::to_json()` 直接可返回 |
| 统计 stats | `stats()` |
| 分享 share_logs | `query(...)` + `Page::to_jsonl()`（内存 JSONL 文本），或 `export()` 落盘 |

细节、只读进程注意事项与字段对应见 [docs/MCP.md](docs/MCP.md)。

## 示例

每个示例都是独立小 crate，通过 `path = "../.."` 依赖本目录的 SDK crate：

```bash
cargo run --manifest-path examples/minimal/Cargo.toml          # 最小宿主
cargo run --manifest-path examples/full_flow/Cargo.toml        # 全流程
cargo run --manifest-path examples/log_bridge/Cargo.toml       # log 门面
cargo run --manifest-path examples/readonly_reader/Cargo.toml  # 只读进程
```

说明见 [examples/README.md](examples/README.md)。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/API.md](docs/API.md) | 全部公开符号、字段、默认值与语义 |
| [docs/ADOPT.md](docs/ADOPT.md) | 把 EGLC 接进宿主项目的必问项与验收 |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | 模块结构、写入/读取路径、可靠性保证 |
| [docs/LOGGING.md](docs/LOGGING.md) | target、message、fields 的命名与写法建议 |
| [docs/FORMAT.md](docs/FORMAT.md) | `.lgc` 分段、帧格式、CRC、恢复与清理 |
| [docs/EXPORT.md](docs/EXPORT.md) | JSONL 导出规则与路径约定 |
| [docs/MCP.md](docs/MCP.md) | 宿主自建 MCP 时的接口映射建议 |
| [docs/MIGRATION-0.17.md](docs/MIGRATION-0.17.md) | 0.16 → 0.17 精简变更记录 |
| [schema/eglc-log.schema.json](schema/eglc-log.schema.json) | JSONL 记录 JSON Schema |
| [meta/CHANGELOG.md](meta/CHANGELOG.md) | 版本历史 |
| [meta/AGENTS.md](meta/AGENTS.md) | 给 AI 的接入读序入口 |

## 开发与验证

在 `SDK/` 目录执行：

```bash
cargo fmt --all -- --check
cargo clippy --all-targets --all-features -- -D warnings
cargo test
cargo test --all-features
cargo doc --no-deps --all-features
```

一键门禁：在仓库根执行 `bash SDK/scripts/ci.sh`，或在 `SDK/` 下执行 `bash scripts/ci.sh`（fmt、clippy `-D warnings`、默认与全特性测试、跑全部示例、`cargo doc`）。

## 平台与兼容

纯 Rust 库（edition 2021），无平台相关代码：只要宿主能编译 Rust，就能嵌入。默认无第三方依赖；可选 `log-bridge` 依赖 `log 0.4`。不引入异步运行时，不依赖 serde。

## 版本与发布

- 当前版本：`0.17.0`
- 产物 / 下载：<https://github.com/ElegantGeek/eglc/releases>

## 许可

MIT License，见 [LICENSE](LICENSE)。作者 Elegant Geek（elegantgeek.cn）；仓库 <https://github.com/ElegantGeek/eglc>。
