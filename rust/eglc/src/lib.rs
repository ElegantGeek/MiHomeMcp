#![forbid(unsafe_code)]
//! # eglc
//!
//! EGLC: an embeddable Rust structured logging SDK. One append-only segmented
//! stream carries every record (`seq`, timestamp, level, target, message,
//! fields, source location, thread), with CRC-protected frames, a sparse index,
//! cursor-based query, stats and JSONL export.
//!
//! The SDK is dependency-free by default. Optional features add the `log`
//! facade bridge (`log-bridge`) and a crash-safe panic hook (`panic-hook`).
//!
//! ```no_run
//! use eglc::{Config, Core, Level, Query};
//!
//! let core = Core::open(Config { dir: "/tmp/app-logs".into(), app_id: "demo".into(), ..Config::default() })?;
//! core.info("app.start", "cold start", r#"{"version":"1.0"}"#)?;
//! let page = core.query(&Query { min_level: Some(Level::Warn), target_prefix: "net.".into(), ..Query::default() })?;
//! println!("{}", page.to_json());
//! # Ok::<(), std::io::Error>(())
//! ```

pub use eglc_core::{Config, Core, Health};
pub use eglc_export::{export, export_new};
pub use eglc_query::{query, Order, Page, Query};
pub use eglc_storage::{collect_stats, now_ns, record_json, FsyncPolicy, Level, Record, Stats};
