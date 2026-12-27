#![forbid(unsafe_code)]
//! EGLC storage engine: record model, frame codec, sparse index, segmented
//! reader/writer and sync/async sink.

pub mod format;
pub mod index;
pub mod json;
pub mod model;
pub mod reader;
pub mod sink;
pub mod time;
pub mod writer;

pub use model::{record_json, Level, Record};
pub use reader::{collect_stats, Stats};
pub use time::now_ns;
pub use writer::FsyncPolicy;
