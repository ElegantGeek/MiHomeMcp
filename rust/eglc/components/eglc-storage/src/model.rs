//! Record model shared by EGLC writers, readers, queries and exports.

use std::fmt;

use crate::time::format_iso;

/// Severity. Numeric order matters: filters use `>=`.
#[repr(u8)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Default)]
pub enum Level {
    Trace = 0,
    #[default]
    Debug = 1,
    Info = 2,
    Warn = 3,
    Error = 4,
    Fatal = 5,
}

impl Level {
    pub fn from_u8(v: u8) -> Level {
        match v {
            0 => Level::Trace,
            1 => Level::Debug,
            2 => Level::Info,
            3 => Level::Warn,
            4 => Level::Error,
            _ => Level::Fatal,
        }
    }

    pub fn parse(s: &str) -> Option<Level> {
        match s.to_ascii_lowercase().as_str() {
            "trace" | "t" => Some(Level::Trace),
            "debug" | "d" => Some(Level::Debug),
            "info" | "i" => Some(Level::Info),
            "warn" | "warning" | "w" => Some(Level::Warn),
            "error" | "e" => Some(Level::Error),
            "fatal" | "f" => Some(Level::Fatal),
            _ => None,
        }
    }

    pub fn as_str(&self) -> &'static str {
        match self {
            Level::Trace => "trace",
            Level::Debug => "debug",
            Level::Info => "info",
            Level::Warn => "warn",
            Level::Error => "error",
            Level::Fatal => "fatal",
        }
    }

    /// Four-char label used by the optional stderr mirror.
    pub fn label(&self) -> &'static str {
        match self {
            Level::Trace => "TRACE",
            Level::Debug => "DEBUG",
            Level::Info => "INFO ",
            Level::Warn => "WARN ",
            Level::Error => "ERROR",
            Level::Fatal => "FATAL",
        }
    }
}

impl fmt::Display for Level {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// One stored log record. String fields are owned because a record may outlive
/// the call that produced it (background flush, FFI page, export).
#[derive(Clone, Debug)]
pub struct Record {
    pub seq: u64,
    pub ts_ns: u64,
    pub level: Level,
    pub target: String,
    pub message: String,
    /// Raw JSON object supplied by the caller. Stored verbatim; never parsed by the core.
    pub fields: String,
    pub file: String,
    pub line: u32,
    pub thread_id: u64,
}

impl Record {
    pub fn new(level: Level, target: &str, message: &str, fields: &str) -> Record {
        Record {
            seq: 0,
            ts_ns: 0,
            level,
            target: target.to_string(),
            message: message.to_string(),
            fields: if fields.is_empty() {
                "{}".to_string()
            } else {
                fields.to_string()
            },
            file: String::new(),
            line: 0,
            thread_id: 0,
        }
    }

    /// The record as one JSON object (no trailing newline), byte-for-byte the
    /// same encoding JSONL export writes.
    pub fn to_json_line(&self) -> String {
        let mut s = String::with_capacity(200);
        record_json(&mut s, self);
        s
    }
}

/// Appends one record as a JSON object. Shared by `Record::to_json_line`,
/// `Page::to_json*` and JSONL export so all three produce identical bytes.
pub fn record_json(s: &mut String, r: &Record) {
    s.push_str("{\"seq\":");
    s.push_str(&r.seq.to_string());
    s.push_str(",\"ts_ns\":");
    s.push_str(&r.ts_ns.to_string());
    s.push_str(",\"ts\":\"");
    s.push_str(&format_iso(r.ts_ns));
    s.push_str("\",\"level\":\"");
    s.push_str(r.level.as_str());
    s.push_str("\",\"target\":\"");
    crate::json::escape_into(s, &r.target);
    s.push_str("\",\"message\":\"");
    crate::json::escape_into(s, &r.message);
    s.push_str("\",\"fields\":");
    if crate::json::looks_like_object(&r.fields) {
        crate::json::push_object_single_line(s, &r.fields);
    } else {
        s.push_str("{\"_raw\":\"");
        crate::json::escape_into(s, &r.fields);
        s.push_str("\"}");
    }
    s.push_str(",\"file\":\"");
    crate::json::escape_into(s, &r.file);
    s.push_str("\",\"line\":");
    s.push_str(&r.line.to_string());
    s.push_str(",\"thread\":");
    s.push_str(&r.thread_id.to_string());
    s.push('}');
}
