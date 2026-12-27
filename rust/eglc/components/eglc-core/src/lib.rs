#![forbid(unsafe_code)]
//! EGLC core runtime: `Config`, `Core`, logging methods, health, query/export
//! entry points and optional `log` / panic hooks.

use eglc_export::export as export_to_file;
use eglc_query::{Page, Query};
use eglc_storage::format::validate_record;
use eglc_storage::reader::Stats;
use eglc_storage::sink::{Counters, Failure, Sink};
use eglc_storage::time::now_ns;
use eglc_storage::writer::{FsyncPolicy, Writer};
use eglc_storage::{Level, Record};

use std::fs;
use std::io;
use std::panic::Location;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, AtomicU8, Ordering};
use std::sync::Arc;
#[cfg(feature = "panic-hook")]
use std::sync::{Mutex, Once};

#[cfg(feature = "panic-hook")]
mod panic_sink;
#[cfg(feature = "panic-hook")]
use panic_sink::CrashWriter;

static NEXT_TID: AtomicU64 = AtomicU64::new(1);
thread_local! {
    static TID: u64 = NEXT_TID.fetch_add(1, Ordering::Relaxed);
}

fn thread_id() -> u64 {
    TID.with(|v| *v)
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Health {
    /// Records currently waiting in the async writer queue (0 in sync mode).
    pub queued: usize,
    /// Records lost because the queue was full or the writer rejected them.
    pub dropped: u64,
    /// Write attempts that returned an I/O or validation error.
    pub failed_writes: u64,
    /// Stable label: `none`, `queue_full`, `io_error`, `worker_gone`, `write_rejected`.
    pub last_failure: &'static str,
    /// Unix nanoseconds when `last_failure` last changed.
    pub last_failure_ns: u64,
}

/// Everything the core needs to know about where and how to store logs.
#[derive(Clone, Debug)]
pub struct Config {
    /// Directory that owns the `.lgc` segments. Created on open.
    pub dir: PathBuf,
    /// Short identifier, sanitised into the file name. Keep it stable per app.
    pub app_id: String,
    /// Distinguishes processes of the same app (`main`, `push`, `:remote`).
    pub process_tag: String,
    /// Rotate when a segment grows past this size. Default 8 MiB.
    pub max_file_bytes: u64,
    /// Segments to keep before deleting the oldest. Default 8.
    pub max_files: usize,
    /// Delete segments older than this many days. 0 = disabled (default).
    pub max_age_days: u32,
    /// Total byte budget across segments. 0 = disabled. Default 64 MiB.
    pub max_total_bytes: u64,
    pub fsync: FsyncPolicy,
    /// Records below this level are dropped before writing.
    pub min_level: Level,
    /// Mirror records to stderr. Handy during integration, off in production.
    pub console: bool,
    /// Bounded writer queue. 0 = write on the caller thread synchronously
    /// (the default, so records are never silently dropped). Set a positive
    /// capacity to opt into background writing; overflow is counted in
    /// `Core::health()`.
    pub queue_capacity: usize,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            dir: PathBuf::from("logs"),
            app_id: "app".to_string(),
            process_tag: "main".to_string(),
            max_file_bytes: 8 * 1024 * 1024,
            max_files: 8,
            max_age_days: 0,
            max_total_bytes: 64 * 1024 * 1024,
            fsync: FsyncPolicy::Batched,
            min_level: Level::Info,
            console: false,
            queue_capacity: 0,
        }
    }
}

struct Inner {
    cfg: Config,
    sink: Sink,
    counters: Arc<Counters>,
    #[cfg(feature = "panic-hook")]
    crash: Mutex<CrashWriter>,
    seq: AtomicU64,
    min_level: AtomicU8,
}

impl Inner {
    fn next_seq(&self) -> u64 {
        self.seq.fetch_add(1, Ordering::Relaxed)
    }

    fn write(&self, rec: &Record) -> io::Result<()> {
        if self.cfg.console {
            eprintln!(
                "[{}] {} {}",
                rec.level.label().trim(),
                rec.target,
                rec.message
            );
        }
        // Reject records that the frame cannot represent before enqueueing;
        // async callers must get the same InvalidInput result as sync callers.
        if let Err(error) = validate_record(rec) {
            self.counters.reject(Failure::Rejected);
            return Err(error);
        }
        self.sink.write(rec, &self.counters)
    }

    fn flush(&self) -> io::Result<()> {
        self.sink.flush()
    }

    #[cfg(feature = "panic-hook")]
    fn crash_write(&self, rec: &Record) {
        let mut crash = self.crash.lock().unwrap_or_else(|e| e.into_inner());
        if crash.write(rec).is_err() {
            self.counters.reject(Failure::Io);
        }
    }

    fn log_at(
        &self,
        level: Level,
        target: &str,
        message: &str,
        fields: &str,
        file: &str,
        line: u32,
    ) -> io::Result<()> {
        if (level as u8) < self.min_level.load(Ordering::Relaxed) {
            return Ok(());
        }
        let rec = Record {
            seq: self.next_seq(),
            ts_ns: now_ns(),
            level,
            target: target.to_string(),
            message: message.to_string(),
            fields: if fields.is_empty() {
                "{}".to_string()
            } else {
                fields.to_string()
            },
            file: file.to_string(),
            line,
            thread_id: thread_id(),
        };
        self.write(&rec)
    }
}

/// Cheap to clone; all clones share the same writer and sequence.
#[derive(Clone)]
pub struct Core {
    inner: Arc<Inner>,
}

#[cfg(feature = "panic-hook")]
static PANIC_SINK: Mutex<Option<std::sync::Weak<Inner>>> = Mutex::new(None);
#[cfg(feature = "panic-hook")]
static PANIC_HOOK: Once = Once::new();

impl Core {
    pub fn open(cfg: Config) -> io::Result<Core> {
        fs::create_dir_all(&cfg.dir)?;
        let writer = Writer::new(
            cfg.dir.clone(),
            cfg.app_id.clone(),
            cfg.process_tag.clone(),
            cfg.max_file_bytes,
            cfg.max_files,
            cfg.max_age_days,
            cfg.max_total_bytes,
            cfg.fsync,
        )?;
        let counters = Arc::new(Counters::new());
        let sink = Sink::new(writer, cfg.queue_capacity, Arc::clone(&counters))?;
        #[cfg(feature = "panic-hook")]
        let crash = CrashWriter::new(cfg.dir.clone(), cfg.app_id.clone(), cfg.process_tag.clone());
        let min = cfg.min_level as u8;
        Ok(Core {
            inner: Arc::new(Inner {
                cfg,
                sink,
                counters,
                #[cfg(feature = "panic-hook")]
                crash: Mutex::new(crash),
                seq: AtomicU64::new(now_ns() / 1000),
                min_level: AtomicU8::new(min),
            }),
        })
    }

    pub fn dir(&self) -> &std::path::Path {
        &self.inner.cfg.dir
    }

    pub fn config(&self) -> &Config {
        &self.inner.cfg
    }

    pub fn health(&self) -> Health {
        Health {
            queued: self.inner.counters.queued(),
            dropped: self.inner.counters.dropped(),
            failed_writes: self.inner.counters.failed_writes(),
            last_failure: self.inner.counters.last_failure(),
            last_failure_ns: self.inner.counters.last_failure_ns(),
        }
    }

    /// Logs a structured record. `fields` must be a JSON object string
    /// (`"{}"` when there is nothing extra); the core stores it verbatim.
    #[track_caller]
    pub fn log(&self, level: Level, target: &str, message: &str, fields: &str) -> io::Result<()> {
        let loc = Location::caller();
        self.log_at(level, target, message, fields, loc.file(), loc.line())
    }

    pub fn log_at(
        &self,
        level: Level,
        target: &str,
        message: &str,
        fields: &str,
        file: &str,
        line: u32,
    ) -> io::Result<()> {
        self.inner
            .log_at(level, target, message, fields, file, line)
    }

    #[track_caller]
    pub fn trace(&self, target: &str, message: &str, fields: &str) -> io::Result<()> {
        self.log(Level::Trace, target, message, fields)
    }

    #[track_caller]
    pub fn debug(&self, target: &str, message: &str, fields: &str) -> io::Result<()> {
        self.log(Level::Debug, target, message, fields)
    }

    #[track_caller]
    pub fn info(&self, target: &str, message: &str, fields: &str) -> io::Result<()> {
        self.log(Level::Info, target, message, fields)
    }

    #[track_caller]
    pub fn warn(&self, target: &str, message: &str, fields: &str) -> io::Result<()> {
        self.log(Level::Warn, target, message, fields)
    }

    #[track_caller]
    pub fn error(&self, target: &str, message: &str, fields: &str) -> io::Result<()> {
        self.log(Level::Error, target, message, fields)
    }

    #[track_caller]
    pub fn fatal(&self, target: &str, message: &str, fields: &str) -> io::Result<()> {
        self.log(Level::Fatal, target, message, fields)
    }

    pub fn flush(&self) -> io::Result<()> {
        self.inner.flush()
    }

    /// Writes a caller-built record, filling in sequence, timestamp and thread id.
    /// Hosts use it to replay or forward records they built themselves.
    pub fn write_record(&self, mut rec: Record) -> io::Result<()> {
        rec.seq = self.inner.next_seq();
        if rec.ts_ns == 0 {
            rec.ts_ns = now_ns();
        }
        rec.thread_id = thread_id();
        self.inner.write(&rec)
    }

    pub fn query(&self, q: &Query) -> io::Result<Page> {
        // Reads must see writes that are still in the 32 KiB buffer.
        self.inner.flush()?;
        eglc_query::query(&self.inner.cfg.dir, q)
    }

    /// Streams matches to `out_path` as JSONL.
    pub fn export(&self, q: &Query, out_path: &std::path::Path) -> io::Result<u64> {
        self.inner.flush()?;
        export_to_file(&self.inner.cfg.dir, q, out_path)
    }

    pub fn stats(&self) -> io::Result<Stats> {
        self.inner.flush()?;
        eglc_query::stats(&self.inner.cfg.dir, self.inner.counters.dropped())
    }

    /// Deletes segments that start before `before_ns`. `before_ns = 0` clears
    /// every segment including the active one. Returns removed segment file
    /// count (not record count).
    pub fn clear(&self, before_ns: u64) -> io::Result<u64> {
        let removed = if before_ns == 0 {
            self.inner.sink.clear_all()?
        } else {
            self.inner.sink.clear_before(before_ns)?
        };
        // The crash sink must not keep writing to an inode that was just
        // unlinked by clear_all().
        #[cfg(feature = "panic-hook")]
        self.inner
            .crash
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .reset();
        Ok(removed)
    }

    /// Installs a process-wide panic hook that writes a `panic` record at Fatal
    /// level before delegating to the previous hook. Requires feature `panic-hook`.
    #[cfg(feature = "panic-hook")]
    pub fn install_panic_hook(&self) {
        *PANIC_SINK.lock().unwrap_or_else(|e| e.into_inner()) = Some(Arc::downgrade(&self.inner));
        PANIC_HOOK.call_once(|| {
            let prev = std::panic::take_hook();
            std::panic::set_hook(Box::new(move |info| {
                let sink = PANIC_SINK
                    .lock()
                    .unwrap_or_else(|e| e.into_inner())
                    .as_ref()
                    .and_then(|weak| weak.upgrade());
                if let Some(inner) = sink {
                    let msg = info
                        .payload()
                        .downcast_ref::<&str>()
                        .map(|s| s.to_string())
                        .or_else(|| info.payload().downcast_ref::<String>().cloned())
                        .unwrap_or_else(|| "panic".to_string());
                    let loc = info.location();
                    let mut rec = Record::new(Level::Fatal, "panic", &msg, "{}");
                    rec.seq = inner.next_seq();
                    rec.ts_ns = now_ns();
                    rec.thread_id = thread_id();
                    rec.file = loc.map(|l| l.file().to_string()).unwrap_or_default();
                    rec.line = loc.map(|l| l.line()).unwrap_or(0);
                    inner.crash_write(&rec);
                }
                prev(info);
            }));
        });
    }

    pub fn set_min_level(&self, level: Level) {
        self.inner.min_level.store(level as u8, Ordering::Relaxed);
    }

    pub fn min_level(&self) -> Level {
        Level::from_u8(self.inner.min_level.load(Ordering::Relaxed))
    }

    /// Installs a `log` facade bridge so third-party Rust crates write into the
    /// same stream. Requires feature `log-bridge`.
    #[cfg(feature = "log-bridge")]
    pub fn install_log_bridge(&self) -> Result<(), log::SetLoggerError> {
        fn bridge_level(level: log::Level) -> Level {
            match level {
                log::Level::Trace => Level::Trace,
                log::Level::Debug => Level::Debug,
                log::Level::Info => Level::Info,
                log::Level::Warn => Level::Warn,
                log::Level::Error => Level::Error,
            }
        }
        struct Bridge {
            inner: Arc<Inner>,
        }
        impl log::Log for Bridge {
            fn enabled(&self, metadata: &log::Metadata<'_>) -> bool {
                let level = bridge_level(metadata.level());
                (level as u8) >= self.inner.min_level.load(Ordering::Relaxed)
            }
            fn log(&self, record: &log::Record<'_>) {
                if !self.enabled(record.metadata()) {
                    return;
                }
                let level = bridge_level(record.level());
                let message = record.args().to_string();
                let _ = self.inner.log_at(
                    level,
                    record.target(),
                    &message,
                    "{}",
                    record.file().unwrap_or(""),
                    record.line().unwrap_or(0),
                );
            }
            fn flush(&self) {
                let _ = self.inner.flush();
            }
        }
        log::set_boxed_logger(Box::new(Bridge {
            inner: Arc::clone(&self.inner),
        }))?;
        log::set_max_level(log::LevelFilter::Trace);
        Ok(())
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use eglc_query::Order;

    fn tmp(name: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!("eglc-test-{}-{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&p);
        p
    }

    fn newest_pages(core: &Core, page: usize) -> Vec<String> {
        let mut out = Vec::new();
        let mut cursor = None;
        loop {
            let p = core
                .query(&Query {
                    limit: page,
                    order: Order::NewestFirst,
                    cursor,
                    ..Query::default()
                })
                .unwrap();
            if p.items.is_empty() {
                break;
            }
            for r in &p.items {
                out.push(r.message.clone());
            }
            if !p.has_more {
                break;
            }
            cursor = p.next_cursor;
        }
        out
    }

    #[test]
    fn write_query_export() {
        let dir = tmp("wqe");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.log(Level::Info, "app.start", "boot", "{}").unwrap();
        core.log(Level::Info, "screen.open", "主界面", r#"{"screen":"Main"}"#)
            .unwrap();
        core.log(
            Level::Info,
            "screen.close",
            "主界面",
            r#"{"screen":"Main"}"#,
        )
        .unwrap();
        core.log(Level::Info, "app.exit", "bye", "{}").unwrap();
        core.flush().unwrap();

        let page = core.query(&Query::default()).unwrap();
        assert_eq!(page.items.len(), 4);
        assert_eq!(page.items[1].target, "screen.open");
        assert_eq!(page.items[1].fields, r#"{"screen":"Main"}"#);

        let page = core
            .query(&Query {
                target_prefix: "screen.".into(),
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 2);
        assert!(!page.has_more);

        let out = dir.join("all.jsonl");
        let n = core.export(&Query::default(), &out).unwrap();
        assert_eq!(n, 4);
        let text = fs::read_to_string(&out).unwrap();
        assert_eq!(text.lines().count(), 4);
        assert!(text.lines().all(|line| line.starts_with('{')));
        assert!(text.contains("\"screen.open\""));

        let stats = core.stats().unwrap();
        assert_eq!(stats.records, 4);
        assert!(stats.bytes > 0);
    }

    #[test]
    fn cursor_pagination() {
        let dir = tmp("page");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        for i in 0..25 {
            core.log(Level::Info, "item.click", &format!("item {}", i), "{}")
                .unwrap();
        }
        core.flush().unwrap();

        let mut q = Query {
            limit: 10,
            ..Query::default()
        };
        let p1 = core.query(&q).unwrap();
        assert_eq!(p1.items.len(), 10);
        assert!(p1.has_more);
        q.cursor = p1.next_cursor.clone();

        let p2 = core.query(&q).unwrap();
        assert_eq!(p2.items.len(), 10);
        assert!(p2.has_more);
        assert_ne!(p1.items[0].seq, p2.items[0].seq);
        q.cursor = p2.next_cursor.clone();

        let p3 = core.query(&q).unwrap();
        assert_eq!(p3.items.len(), 5);
        assert!(!p3.has_more);
        assert_eq!(p3.items[4].message, "item 24");
    }

    #[test]
    fn crash_tail_is_ignored() {
        let dir = tmp("tail");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.log(Level::Info, "a", "one", "{}").unwrap();
        core.flush().unwrap();
        drop(core);

        // Append a truncated garbage frame, simulating a kill mid-write.
        let seg = eglc_storage::reader::list_segments(&dir)
            .unwrap()
            .pop()
            .unwrap();
        use std::io::Write;
        let mut f = fs::OpenOptions::new().append(true).open(&seg.path).unwrap();
        f.write_all(&[0x4C, 0x47, 0x43, 0x31, 1]).unwrap();

        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.log(Level::Info, "b", "two", "{}").unwrap();
        core.flush().unwrap();
        assert_eq!(core.query(&Query::default()).unwrap().items.len(), 2);
    }

    #[test]
    fn newest_first_pagination() {
        let dir = tmp("newest");
        let core = Core::open(Config {
            dir,
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        for i in 0..25 {
            core.log(Level::Info, "item.click", &format!("item {}", i), "{}")
                .unwrap();
        }
        core.flush().unwrap();

        let q = Query {
            limit: 10,
            order: Order::NewestFirst,
            ..Query::default()
        };
        let p1 = core.query(&q).unwrap();
        assert_eq!(p1.items.len(), 10);
        assert_eq!(p1.items[0].message, "item 24");
        assert_eq!(p1.items[9].message, "item 15");
        assert!(p1.has_more);
        assert!(p1.next_cursor.as_deref().unwrap().starts_with("rev:"));

        let q2 = Query {
            limit: 10,
            order: Order::NewestFirst,
            cursor: p1.next_cursor,
            ..Query::default()
        };
        let p2 = core.query(&q2).unwrap();
        assert_eq!(p2.items[0].message, "item 14");
        assert_eq!(p2.items[9].message, "item 5");

        let q3 = Query {
            limit: 10,
            order: Order::NewestFirst,
            cursor: p2.next_cursor,
            ..Query::default()
        };
        let p3 = core.query(&q3).unwrap();
        assert_eq!(p3.items.len(), 5);
        assert_eq!(p3.items[0].message, "item 4");
        assert_eq!(p3.items[4].message, "item 0");
        assert!(!p3.has_more);
        assert!(p3.next_cursor.is_none());
    }

    #[test]
    fn retention_by_age() {
        let dir = tmp("age");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            max_file_bytes: 64 * 1024,
            max_age_days: 1,
            ..Config::default()
        })
        .unwrap();
        for i in 0..600 {
            core.log(
                Level::Info,
                "pad",
                &format!("{i} {}", "x".repeat(120)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();
        drop(core);

        let segs = eglc_storage::reader::list_segments(&dir).unwrap();
        assert!(
            segs.len() >= 2,
            "expected at least 2 segments, got {}",
            segs.len()
        );
        let oldest = &segs[0];
        let suffix = oldest.name.split_once('-').unwrap().1.to_string();
        let old_name = format!("{:013}-{}", now_ns() / 1_000_000 - 30 * 86_400_000, suffix);
        fs::rename(&oldest.path, dir.join(&old_name)).unwrap();

        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            max_file_bytes: 64 * 1024,
            max_age_days: 1,
            ..Config::default()
        })
        .unwrap();
        for i in 0..600 {
            core.log(
                Level::Info,
                "pad",
                &format!("{i} {}", "y".repeat(120)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();
        assert!(
            !dir.join(&old_name).exists(),
            "30-day-old segment should be pruned"
        );
    }

    #[test]
    fn invalid_fields_are_wrapped() {
        let dir = tmp("fields");
        let core = Core::open(Config {
            dir,
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.log(Level::Info, "bad.fields", "truncated", "{oops")
            .unwrap();
        core.flush().unwrap();
        let page = core.query(&Query::default()).unwrap();
        let json = page.to_json();
        assert!(
            json.contains("\"_raw\""),
            "invalid fields must be wrapped: {}",
            json
        );
        assert!(!json.contains("\"fields\":{oops"));
    }

    #[cfg(feature = "panic-hook")]
    #[test]
    fn panic_hook_records_fatal() {
        let dir = tmp("panic");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.install_panic_hook();
        let r = std::panic::catch_unwind(|| panic!("boom-42"));
        assert!(r.is_err());
        core.flush().unwrap();
        let page = core
            .query(&Query {
                limit: 5,
                ..Query::default()
            })
            .unwrap();
        assert!(page
            .items
            .iter()
            .any(|r| r.target == "panic" && r.message.contains("boom-42")));
        assert!(page.items.iter().any(|r| r.level == Level::Fatal));
    }

    #[test]
    fn newest_indexed_matches_bruteforce() {
        let dir = tmp("indexed");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            max_file_bytes: 64 * 1024,
            ..Config::default()
        })
        .unwrap();
        for i in 0..2000 {
            core.log(
                Level::Info,
                "item",
                &format!("record {i} {}", "x".repeat(20)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();

        let indexed = newest_pages(&core, 25);
        assert_eq!(indexed.len(), 2000);
        assert_eq!(indexed[0], format!("record 1999 {}", "x".repeat(20)));

        // Drop every index file: the same query must fall back to linear scans
        // and return exactly the same order.
        for entry in std::fs::read_dir(&dir).unwrap().flatten() {
            if entry
                .path()
                .extension()
                .map(|e| e == "idx")
                .unwrap_or(false)
            {
                std::fs::remove_file(entry.path()).unwrap();
            }
        }
        let brute = newest_pages(&core, 25);
        assert_eq!(indexed, brute);
    }

    #[test]
    fn newest_order_is_exact_reverse_of_oldest() {
        let dir = tmp("order");
        let core = Core::open(Config {
            dir,
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        for i in 0..300 {
            core.log(Level::Info, "item", &format!("r{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();

        let oldest = core
            .query(&Query {
                limit: 300,
                ..Query::default()
            })
            .unwrap();
        let mut expected: Vec<String> = oldest.items.iter().map(|r| r.message.clone()).collect();
        expected.reverse();
        let newest = newest_pages(&core, 40);
        assert_eq!(newest, expected);
    }

    #[test]
    fn truncated_index_still_answers() {
        let dir = tmp("idx-tail");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            max_file_bytes: 64 * 1024,
            ..Config::default()
        })
        .unwrap();
        for i in 0..900 {
            core.log(Level::Info, "item", &format!("r{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();

        let idx: Vec<_> = std::fs::read_dir(&dir)
            .unwrap()
            .flatten()
            .filter(|e| e.path().extension().map(|x| x == "idx").unwrap_or(false))
            .map(|e| e.path())
            .collect();
        assert!(!idx.is_empty(), "index files must exist");
        // Keep the header and one full entry, then cut the rest: the reader must
        // use the valid prefix and still cover the segment with a tail block.
        let bytes = std::fs::read(&idx[0]).unwrap();
        std::fs::write(&idx[0], &bytes[..8 + 32]).unwrap();

        let page = core
            .query(&Query {
                limit: 10,
                order: Order::NewestFirst,
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 10);
        assert_eq!(page.items[0].message, "r899");
    }

    #[test]
    fn clear_removes_segments_and_indexes() {
        let dir = tmp("clear");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        for i in 0..100 {
            core.log(Level::Info, "item", &format!("r{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();
        assert!(!eglc_storage::reader::list_segments(&dir)
            .unwrap()
            .is_empty());
        assert!(std::fs::read_dir(&dir).unwrap().flatten().any(|e| e
            .path()
            .extension()
            .map(|x| x == "idx")
            .unwrap_or(false)));

        core.clear(0).unwrap();
        assert!(eglc_storage::reader::list_segments(&dir)
            .unwrap()
            .is_empty());
        assert!(!std::fs::read_dir(&dir).unwrap().flatten().any(|e| {
            matches!(
                e.path().extension().and_then(|x| x.to_str()),
                Some("lgc" | "idx")
            )
        }));
        assert_eq!(core.query(&Query::default()).unwrap().items.len(), 0);
        assert_eq!(core.stats().unwrap().records, 0);
    }

    #[test]
    fn newest_filtered_across_segments() {
        let dir = tmp("filtered");
        let core = Core::open(Config {
            dir,
            app_id: "t".into(),
            max_file_bytes: 32 * 1024,
            max_files: 8,
            ..Config::default()
        })
        .unwrap();
        for i in 0..800 {
            if i % 5 == 0 {
                core.log(Level::Info, "tick", &format!("d{i}"), "{}")
                    .unwrap();
            }
            core.log(Level::Info, "item", &format!("e{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();

        let page = core
            .query(&Query {
                target_prefix: "tick".into(),
                limit: 50,
                order: Order::NewestFirst,
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 50);
        assert!(page.items.iter().all(|r| r.target == "tick"));
        assert_eq!(page.items[0].message, "d795");
        assert_eq!(page.items[49].message, "d550");
    }

    #[test]
    fn max_files_keeps_segments_and_indexes_in_step() {
        let dir = tmp("maxfiles");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            max_file_bytes: 64 * 1024,
            max_files: 3,
            ..Config::default()
        })
        .unwrap();
        for i in 0..2000 {
            core.log(
                Level::Info,
                "item",
                &format!("{i} {}", "z".repeat(80)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();

        let segs = eglc_storage::reader::list_segments(&dir).unwrap();
        assert_eq!(segs.len(), 3, "max_files must cap segments");
        let idx_count = std::fs::read_dir(&dir)
            .unwrap()
            .flatten()
            .filter(|e| e.path().extension().map(|x| x == "idx").unwrap_or(false))
            .count();
        assert_eq!(idx_count, 3, "every retained segment keeps its index");
    }
    #[test]
    fn async_writer_flushes_all_records() {
        let dir = tmp("async");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            queue_capacity: 32,
            ..Config::default()
        })
        .unwrap();
        for i in 0..20 {
            core.log(Level::Info, "async.item", &format!("{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();
        let page = core
            .query(&Query {
                limit: 500,
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 20);
        let health = core.health();
        assert_eq!(health.queued, 0);
        assert_eq!(health.dropped, 0);
        assert_eq!(health.last_failure, "none");
    }

    #[test]
    fn sync_writer_mode_still_works() {
        let dir = tmp("sync-mode");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            queue_capacity: 0,
            ..Config::default()
        })
        .unwrap();
        core.log(Level::Info, "sync.item", "one", "{}").unwrap();
        core.flush().unwrap();
        assert_eq!(core.query(&Query::default()).unwrap().items.len(), 1);
        assert_eq!(core.health().queued, 0);
    }

    #[test]
    fn total_byte_budget_prunes_old_segments() {
        let dir = tmp("total-budget");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            max_file_bytes: 16 * 1024,
            max_files: 50,
            max_total_bytes: 48 * 1024,
            ..Config::default()
        })
        .unwrap();
        for i in 0..1000 {
            core.log(
                Level::Info,
                "pad",
                &format!("{i} {}", "x".repeat(120)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();
        let segs = eglc_storage::reader::list_segments(&dir).unwrap();
        let total: u64 = segs
            .iter()
            .filter_map(|s| fs::metadata(&s.path).ok())
            .map(|m| m.len())
            .sum();
        // The active segment may overshoot the budget by one record; closed
        // segments must still be pruned down to the configured ceiling.
        assert!(
            total <= 48 * 1024 + 16 * 1024,
            "total bytes {total} exceeded budget + one segment"
        );
        assert!(
            segs.len() <= 4,
            "expected budget pruning, got {} segments",
            segs.len()
        );
    }

    #[test]
    fn page_jsonl_matches_export_file() {
        let dir = tmp("jsonl");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.log(Level::Info, "a.one", "first", r#"{"n":1}"#)
            .unwrap();
        core.log(Level::Info, "a.two", "second", "{}").unwrap();
        let page = core.query(&Query::default()).unwrap();
        let jsonl = page.to_jsonl();
        assert_eq!(jsonl.lines().count(), 2);
        let first = page.items[0].to_json_line();
        assert_eq!(jsonl.lines().next().unwrap(), first);
        let path = dir.join("out.jsonl");
        let count = core.export(&Query::default(), &path).unwrap();
        assert_eq!(count, 2);
        assert_eq!(fs::read_to_string(path).unwrap(), jsonl);
    }

    #[test]
    fn huge_max_age_days_never_panics_or_prunes() {
        let dir = tmp("huge-age");
        let cfg = Config {
            dir: dir.clone(),
            app_id: "t".into(),
            max_file_bytes: 4096,
            max_files: 64,
            ..Config::default()
        };
        {
            let core = Core::open(cfg.clone()).unwrap();
            for i in 0..80 {
                core.log(
                    Level::Info,
                    "pad",
                    &format!("{i} {}", "x".repeat(100)),
                    "{}",
                )
                .unwrap();
            }
            core.flush().unwrap();
        }
        let before = eglc_storage::reader::list_segments(&dir).unwrap().len();
        assert!(before >= 2, "expected multiple segments, got {before}");
        let core = Core::open(Config {
            max_age_days: u32::MAX,
            ..cfg
        })
        .unwrap();
        core.flush().unwrap();
        let after = eglc_storage::reader::list_segments(&dir).unwrap().len();
        assert_eq!(
            before, after,
            "a huge max_age_days must not delete segments"
        );
    }

    #[test]
    fn async_drop_drains_queue_and_clear_works() {
        let dir = tmp("async-drop");
        {
            let core = Core::open(Config {
                dir: dir.clone(),
                app_id: "t".into(),
                queue_capacity: 32,
                ..Config::default()
            })
            .unwrap();
            for i in 0..20 {
                core.log(Level::Info, "drop.item", &format!("{i}"), "{}")
                    .unwrap();
            }
            // No explicit flush: Drop must drain the queue and close the writer.
        }
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            queue_capacity: 32,
            ..Config::default()
        })
        .unwrap();
        assert_eq!(core.query(&Query::default()).unwrap().items.len(), 20);
        core.clear(0).unwrap();
        assert_eq!(core.query(&Query::default()).unwrap().items.len(), 0);
    }

    #[test]
    fn newest_first_pagination_uses_append_order_not_timestamps() {
        let dir = tmp("newest-order");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        let base = now_ns();
        let mut first = Record::new(Level::Info, "replay.first", "newer-ts", "{}");
        first.ts_ns = base + 200;
        let mut second = Record::new(Level::Info, "replay.second", "older-ts", "{}");
        second.ts_ns = base + 100;
        core.write_record(first).unwrap();
        core.write_record(second).unwrap();
        core.flush().unwrap();

        let p1 = core
            .query(&Query {
                order: Order::NewestFirst,
                limit: 1,
                ..Query::default()
            })
            .unwrap();
        assert_eq!(p1.items[0].message, "older-ts");
        assert!(p1.has_more);
        let p2 = core
            .query(&Query {
                order: Order::NewestFirst,
                limit: 1,
                cursor: p1.next_cursor,
                ..Query::default()
            })
            .unwrap();
        assert_eq!(p2.items[0].message, "newer-ts");
        assert!(!p2.has_more);
    }

    #[test]
    fn export_respects_newest_first_order() {
        let dir = tmp("export-order");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        for i in 0..3 {
            core.log(Level::Info, "order.item", &format!("m{i}"), "{}")
                .unwrap();
        }
        let out = dir.join("newest.jsonl");
        let q = Query {
            order: Order::NewestFirst,
            ..Query::default()
        };
        assert_eq!(core.export(&q, &out).unwrap(), 3);
        let text = fs::read_to_string(&out).unwrap();
        let messages: Vec<&str> = text
            .lines()
            .map(|line| {
                if line.contains("\"message\":\"m2\"") {
                    "m2"
                } else if line.contains("\"message\":\"m1\"") {
                    "m1"
                } else {
                    "m0"
                }
            })
            .collect();
        assert_eq!(messages, vec!["m2", "m1", "m0"]);
    }

    #[test]
    fn pretty_fields_stay_single_line_in_jsonl() {
        let dir = tmp("pretty-fields");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.log(
            Level::Info,
            "pretty",
            "multi-line fields",
            " {\n  \"a\": 1,\n  \"s\": \"line\\nkeep\"\n} ",
        )
        .unwrap();
        let page = core.query(&Query::default()).unwrap();
        let jsonl = page.to_jsonl();
        assert_eq!(jsonl.lines().count(), 1);
        assert!(jsonl.contains("\"fields\":{\"a\":1,\"s\":\"line\\nkeep\"}"));
        let out = dir.join("pretty.jsonl");
        core.export(&Query::default(), &out).unwrap();
        assert_eq!(fs::read_to_string(&out).unwrap(), jsonl);
    }

    #[test]
    fn sync_io_error_is_labelled_io_error() {
        let dir = tmp("sync-io-label");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        // Replace the log directory with a regular file so the lazy segment
        // open fails with an I/O error on the first flush-sized write.
        fs::remove_dir_all(&dir).unwrap();
        fs::write(&dir, b"not a directory").unwrap();
        let big = format!("{{\"pad\":\"{}\"}}", "x".repeat(40_000));
        let result = core.log(Level::Info, "sync.io", "fail", &big);
        assert!(result.is_err());
        let health = core.health();
        assert_eq!(health.failed_writes, 1);
        assert_eq!(health.last_failure, "io_error");
        let _ = fs::remove_file(&dir);
    }
}
