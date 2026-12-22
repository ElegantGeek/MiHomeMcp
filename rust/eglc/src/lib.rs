#![forbid(unsafe_code)]
//! # eglc
//!
//! EGLC: an embeddable Rust log core for host projects.
//! It owns three things that are painful to redo per platform:
//!
//! 1. **Two streams, one file format.** Business/audit events (`screen.open`,
//!    `file.save`) and diagnostic lines (`level/target/message`) are stored in the
//!    same append-only segment, distinguished by a `kind` byte.
//! 2. **A read side.** Query with a stable cursor, count, stats and export to
//!    JSONL. UI layers never parse the binary format themselves.
//! 3. **Crash tolerance.** Every frame carries a CRC32; a reader stops at the first
//!    damaged frame, so a killed process loses only the tail it was writing.
//!
//! The component is dependency-free by default (the optional `log-bridge` feature adds
//! the `log` facade so third-party Rust libraries can flow into the same pipeline).
//!
//! AI agents integrating this component should read `meta/AGENTS.md` and
//! `docs/ADOPT.md` before writing host-project code.
//!
//! ```no_run
//! use eglc::{Config, Core, Phase, Query};
//!
//! let core = Core::open(Config { dir: "/tmp/app-logs".into(), app_id: "demo".into(), ..Config::default() })?;
//! core.event("app.start", Phase::Start, "cold start", r#"{"version":"1.0"}"#)?;
//! let op = core.begin("screen.open", r#"{"screen":"Main"}"#);
//! op.finish();
//! let page = core.query(&Query { action_prefix: "screen.".into(), ..Query::default() })?;
//! println!("{}", page.to_json());
//! # Ok::<(), std::io::Error>(())
//! ```

mod crash;
mod export;
mod export_name;
mod format;
mod index;
mod json;
pub mod privacy;
mod query;
mod reader;
mod record;
mod sink;
mod writer;

use crash::CrashWriter;
pub use export::export;
pub use export_name::{export_file_name, sanitize_project};
pub use privacy::filter_fields;
pub use query::{query, Order, Page, Query};
pub use reader::{collect_stats, Stats};
pub use record::{Kind, Level, Phase, Record};
use sink::{Counters, Sink};
pub use writer::FsyncPolicy;
use writer::Writer;

use std::borrow::Cow;
use std::cell::RefCell;
use std::fs;
use std::io;
use std::panic::Location;
use std::path::PathBuf;
use std::rc::Rc;
use std::sync::atomic::{AtomicU64, AtomicU8, Ordering};
use std::sync::Once;
use std::sync::{Arc, Mutex};

/// Nanoseconds since the Unix epoch. Single clock source for every record,
/// so timestamps merge cleanly across platforms.
pub fn now_ns() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0)
}

static NEXT_TID: AtomicU64 = AtomicU64::new(1);
thread_local! {
    static TID: u64 = NEXT_TID.fetch_add(1, Ordering::Relaxed);
}

fn thread_id() -> u64 {
    TID.with(|v| *v)
}

static NEXT_SESSION: AtomicU64 = AtomicU64::new(1);
thread_local! {
    static SESSION_STACK: RefCell<Vec<String>> = const { RefCell::new(Vec::new()) };
}

fn current_session() -> Option<String> {
    SESSION_STACK.with(|stack| stack.borrow().last().cloned())
}

fn push_session(id: &str) {
    SESSION_STACK.with(|stack| stack.borrow_mut().push(id.to_string()));
}

fn pop_session(id: &str) {
    SESSION_STACK.with(|stack| {
        let mut stack = stack.borrow_mut();
        if let Some(pos) = stack.iter().rposition(|item| item == id) {
            stack.remove(pos);
        }
    });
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

/// Stable error taxonomy for diagnostics. Never includes the error message,
/// which can contain user data, URLs, or credentials.
pub fn error_reason(error: &(dyn std::error::Error + 'static)) -> &'static str {
    let mut current: Option<&(dyn std::error::Error + 'static)> = Some(error);
    while let Some(err) = current {
        if let Some(io_error) = err.downcast_ref::<io::Error>() {
            return match io_error.kind() {
                io::ErrorKind::NotFound => "not_found",
                io::ErrorKind::PermissionDenied => "permission_denied",
                io::ErrorKind::ConnectionRefused => "connection_refused",
                io::ErrorKind::ConnectionReset => "connection_reset",
                io::ErrorKind::ConnectionAborted => "connection_aborted",
                io::ErrorKind::NotConnected => "not_connected",
                io::ErrorKind::AddrInUse => "addr_in_use",
                io::ErrorKind::AddrNotAvailable => "addr_not_available",
                io::ErrorKind::BrokenPipe => "broken_pipe",
                io::ErrorKind::AlreadyExists => "already_exists",
                io::ErrorKind::WouldBlock => "would_block",
                io::ErrorKind::InvalidInput => "invalid_input",
                io::ErrorKind::InvalidData => "invalid_data",
                io::ErrorKind::TimedOut => "timed_out",
                io::ErrorKind::WriteZero => "write_zero",
                io::ErrorKind::Interrupted => "interrupted",
                io::ErrorKind::Unsupported => "unsupported",
                io::ErrorKind::UnexpectedEof => "unexpected_eof",
                io::ErrorKind::OutOfMemory => "out_of_memory",
                _ => "io_error",
            };
        }
        current = err.source();
    }
    "error"
}

#[derive(Clone, Debug)]
pub struct SupportBundle {
    pub dir: PathBuf,
    pub log_path: PathBuf,
    pub environment_path: PathBuf,
    pub scope_path: PathBuf,
    pub records: u64,
}

/// Everything the core needs to know about where and how to store logs.
#[derive(Clone, Debug)]
pub struct Config {
    /// Directory that owns the `.lgc` segments. Created on open.
    pub dir: PathBuf,
    /// Short identifier, sanitised into the file name. Keep it stable per app.
    pub app_id: String,
    /// Host application version, included only in the support environment report.
    pub app_version: String,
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
    /// Diagnostics below this level are dropped before formatting.
    pub min_diag_level: Level,
    /// Master switches, useful when an SDK user wants audit-only mode.
    pub enable_event: bool,
    pub enable_diag: bool,
    /// Mirror records to stderr. Handy during integration, off in production.
    pub console: bool,
    /// Local UTC offset hint for the platform UI. Exports stay UTC ISO-8601.
    pub tz_offset_min: i32,
    /// Bounded writer queue. 0 = write on the caller thread synchronously
    /// (the default, so audit records are never silently dropped). Set a
    /// positive capacity to opt into background writing; overflow is counted
    /// in `Core::health()`.
    pub queue_capacity: usize,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            dir: PathBuf::from("logs"),
            app_id: "app".to_string(),
            app_version: "unknown".to_string(),
            process_tag: "main".to_string(),
            max_file_bytes: 8 * 1024 * 1024,
            max_files: 8,
            max_age_days: 0,
            max_total_bytes: 64 * 1024 * 1024,
            fsync: FsyncPolicy::Batched,
            min_diag_level: Level::Info,
            enable_event: true,
            enable_diag: true,
            console: false,
            tz_offset_min: 480,
            queue_capacity: 0,
        }
    }
}

struct Inner {
    cfg: Config,
    sink: Sink,
    counters: Arc<Counters>,
    crash: Mutex<CrashWriter>,
    seq: AtomicU64,
    min_diag: AtomicU8,
}

impl Inner {
    fn next_seq(&self) -> u64 {
        self.seq.fetch_add(1, Ordering::Relaxed)
    }

    fn write(&self, rec: &Record) -> io::Result<()> {
        if self.cfg.console {
            eprintln!(
                "[{}] {}{} {} {}",
                rec.level.label().trim(),
                rec.kind.as_str(),
                if rec.phase == Phase::None {
                    String::new()
                } else {
                    format!("/{}", rec.phase)
                },
                rec.action,
                rec.message
            );
        }
        // Reject records that the v2 frame cannot represent before enqueueing;
        // async callers must get the same InvalidInput result as sync callers.
        if let Err(error) = crate::format::validate_record(rec) {
            self.counters.reject(sink::Failure::Rejected);
            return Err(error);
        }
        // Fill the correlation id from the current thread's session guard.
        // Explicit ids (session start/end and caller-built records) win.
        let rec = if rec.session.is_empty() {
            match current_session() {
                Some(session) => Cow::Owned(Record {
                    session,
                    ..rec.clone()
                }),
                None => Cow::Borrowed(rec),
            }
        } else {
            Cow::Borrowed(rec)
        };
        self.sink.write(&rec, &self.counters)
    }

    fn flush(&self) -> io::Result<()> {
        self.sink.flush()
    }

    fn crash_write(&self, rec: &Record) {
        let mut crash = self.crash.lock().unwrap_or_else(|e| e.into_inner());
        if crash.write(rec).is_err() {
            self.counters.reject(sink::Failure::Io);
        }
    }

    fn diag_at(
        &self,
        level: Level,
        target: &str,
        message: &str,
        fields: &str,
        file: &str,
        line: u32,
    ) -> io::Result<()> {
        if !self.cfg.enable_diag || (level as u8) < self.min_diag.load(Ordering::Relaxed) {
            return Ok(());
        }
        let rec = Record {
            seq: self.next_seq(),
            ts_ns: now_ns(),
            kind: Kind::Diag,
            level,
            phase: Phase::None,
            thread_id: thread_id(),
            line,
            duration_ns: 0,
            action: target.to_string(),
            message: message.to_string(),
            fields: if fields.is_empty() {
                "{}".to_string()
            } else {
                fields.to_string()
            },
            file: file.to_string(),
            session: String::new(),
        };
        self.write(&rec)
    }
}

/// Candidate `n` for a same-second export (`n == 1` is the canonical name,
/// `n >= 2` appends `-<n>`). The name is only a proposal: callers must claim
/// it atomically (`create_new` / `create_dir`) and move to the next candidate
/// on `AlreadyExists`, so concurrent exports never share a path.
pub(crate) fn export_candidate(dir: &std::path::Path, base: &str, n: u64) -> PathBuf {
    if n <= 1 {
        return dir.join(base);
    }
    let stem = base.strip_suffix(".jsonl").unwrap_or(base);
    dir.join(format!("{stem}-{n}.jsonl"))
}

fn bundle_candidate(dir: &std::path::Path, base: &str, n: u64) -> PathBuf {
    if n <= 1 {
        dir.join(base)
    } else {
        dir.join(format!("{base}-{n}"))
    }
}

/// Cheap to clone; all clones share the same writer and sequence.
#[derive(Clone)]
pub struct Core {
    inner: Arc<Inner>,
}

/// Thread-bound diagnostic session. While it is alive, every event/diag written
/// on this thread carries a stable `session` id. Drop logs `session.end`; use
/// `finish()` when the caller wants the write result.
///
/// A session is deliberately not `Send`: it lives on the thread whose stack it
/// updates, matching the thread-local scope.
pub struct Session {
    core: Core,
    id: String,
    start_ns: u64,
    file: &'static str,
    line: u32,
    done: bool,
    _not_send: std::marker::PhantomData<Rc<()>>,
}

impl Session {
    fn new(core: Core, label: &str, file: &'static str, line: u32) -> Session {
        let id = format!(
            "s-{:x}-{:x}",
            now_ns(),
            NEXT_SESSION.fetch_add(1, Ordering::Relaxed)
        );
        push_session(&id);
        let start_ns = now_ns();
        if core.inner.cfg.enable_event {
            let mut rec = Record::new_event("session.start", Phase::Start, label, "{}");
            rec.session = id.clone();
            rec.ts_ns = start_ns;
            rec.seq = core.inner.next_seq();
            rec.thread_id = thread_id();
            rec.file = file.to_string();
            rec.line = line;
            let _ = core.inner.write(&rec);
        }
        Session {
            core,
            id,
            start_ns,
            file,
            line,
            done: false,
            _not_send: std::marker::PhantomData,
        }
    }

    pub fn id(&self) -> &str {
        &self.id
    }

    /// Writes `session.end` and returns the write result. Dropping without
    /// calling this still writes the record best-effort.
    pub fn finish(mut self) -> io::Result<()> {
        self.end("ok")
    }

    fn end(&mut self, reason: &str) -> io::Result<()> {
        if self.done {
            return Ok(());
        }
        self.done = true;
        if !self.core.inner.cfg.enable_event {
            pop_session(&self.id);
            return Ok(());
        }
        let mut rec = Record::new_event("session.end", Phase::End, reason, "{}");
        rec.session = self.id.clone();
        rec.ts_ns = now_ns();
        rec.seq = self.core.inner.next_seq();
        rec.thread_id = thread_id();
        rec.file = self.file.to_string();
        rec.line = self.line;
        rec.duration_ns = rec.ts_ns.saturating_sub(self.start_ns);
        let result = self.core.inner.write(&rec);
        pop_session(&self.id);
        result
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        if !self.done {
            let _ = self.end("auto");
        }
    }
}

// Weak, not Arc: installing a panic hook must not keep the writer and its
// background thread alive after the host drops the last Core.
static PANIC_SINK: Mutex<Option<std::sync::Weak<Inner>>> = Mutex::new(None);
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
        let crash = CrashWriter::new(cfg.dir.clone(), cfg.app_id.clone(), cfg.process_tag.clone());
        let min = cfg.min_diag_level as u8;
        Ok(Core {
            inner: Arc::new(Inner {
                cfg,
                sink,
                counters,
                crash: Mutex::new(crash),
                seq: AtomicU64::new(now_ns() / 1000),
                min_diag: AtomicU8::new(min),
            }),
        })
    }

    pub fn dir(&self) -> &std::path::Path {
        &self.inner.cfg.dir
    }

    pub fn config(&self) -> &Config {
        &self.inner.cfg
    }

    /// Opens a thread-local diagnostic session. All records written on this
    /// thread while the guard is alive carry the same `session` id.
    #[track_caller]
    pub fn start_session(&self, label: &str) -> Session {
        let loc = Location::caller();
        Session::new(self.clone(), label, loc.file(), loc.line())
    }

    /// The active session id on the calling thread, if any.
    pub fn current_session(&self) -> Option<String> {
        current_session()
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

    /// A plain-text host report suitable for a support ticket. Contains no
    /// record contents and no caller field values.
    pub fn environment(&self) -> io::Result<String> {
        let stats = self.stats()?;
        let health = self.health();
        let mut out = String::new();
        out.push_str(&format!(
            "EGLC {}\napp: {} {}\nprocess: {}\nhost: {} {}\nos: {} {}\npid: {}\n",
            env!("CARGO_PKG_VERSION"),
            self.inner.cfg.app_id,
            self.inner.cfg.app_version,
            self.inner.cfg.process_tag,
            std::env::consts::OS,
            std::env::consts::ARCH,
            std::env::consts::FAMILY,
            std::env::consts::ARCH,
            std::process::id()
        ));
        out.push_str(&format!(
            "dir: {}\nmax_file_bytes: {}\nmax_files: {}\nmax_age_days: {}\nmax_total_bytes: {}\nqueue_capacity: {}\nwriter: {}\n",
            self.inner.cfg.dir.display(),
            self.inner.cfg.max_file_bytes,
            self.inner.cfg.max_files,
            self.inner.cfg.max_age_days,
            self.inner.cfg.max_total_bytes,
            self.inner.cfg.queue_capacity,
            if self.inner.sink.is_async() { "async" } else { "sync" }
        ));
        out.push_str(&format!(
            "records: {}\nbytes: {}\nsegments: {}\noldest_ns: {}\nnewest_ns: {}\n",
            stats.records, stats.bytes, stats.segments, stats.oldest_ns, stats.newest_ns
        ));
        out.push_str(&format!(
            "health: queued={} dropped={} failed_writes={} last_failure={} last_failure_ns={}\n",
            health.queued,
            health.dropped,
            health.failed_writes,
            health.last_failure,
            health.last_failure_ns
        ));
        Ok(out)
    }

    /// Records a business/audit event. `fields` must be a JSON object string
    /// (`"{}"` when there is nothing extra); the core stores it verbatim.
    #[track_caller]
    pub fn event(&self, action: &str, phase: Phase, message: &str, fields: &str) -> io::Result<()> {
        if !self.inner.cfg.enable_event {
            return Ok(());
        }
        let loc = Location::caller();
        self.event_at(action, phase, message, fields, loc.file(), loc.line())
    }

    pub fn event_at(
        &self,
        action: &str,
        phase: Phase,
        message: &str,
        fields: &str,
        file: &str,
        line: u32,
    ) -> io::Result<()> {
        if !self.inner.cfg.enable_event {
            return Ok(());
        }
        let mut rec = Record::new_event(action, phase, message, fields);
        rec.seq = self.inner.next_seq();
        rec.ts_ns = now_ns();
        rec.thread_id = thread_id();
        rec.file = file.to_string();
        rec.line = line;
        self.inner.write(&rec)
    }

    /// Starts a paired operation. The returned guard logs `end` on `finish()`
    /// or on drop, including the measured duration.
    #[track_caller]
    pub fn begin(&self, action: &str, fields: &str) -> Op {
        let loc = Location::caller();
        let start_ns = now_ns();
        if self.inner.cfg.enable_event {
            let mut rec = Record::new_event(action, Phase::Start, "", fields);
            rec.seq = self.inner.next_seq();
            rec.ts_ns = start_ns;
            rec.thread_id = thread_id();
            rec.file = loc.file().to_string();
            rec.line = loc.line();
            let _ = self.inner.write(&rec);
        }
        Op {
            inner: Arc::clone(&self.inner),
            action: action.to_string(),
            session: current_session().unwrap_or_default(),
            start_ns,
            file: loc.file(),
            line: loc.line(),
            done: false,
        }
    }

    #[track_caller]
    pub fn diag(&self, level: Level, target: &str, message: &str, fields: &str) -> io::Result<()> {
        let loc = Location::caller();
        self.inner
            .diag_at(level, target, message, fields, loc.file(), loc.line())
    }

    pub fn diag_at(
        &self,
        level: Level,
        target: &str,
        message: &str,
        fields: &str,
        file: &str,
        line: u32,
    ) -> io::Result<()> {
        self.inner
            .diag_at(level, target, message, fields, file, line)
    }

    /// Writes a diagnostic with a stable error taxonomy instead of the error's
    /// message. Hosts can log failures without leaking URLs or credentials.
    pub fn diag_error(
        &self,
        level: Level,
        target: &str,
        message: &str,
        error: &(dyn std::error::Error + 'static),
    ) -> io::Result<()> {
        let fields = format!(r#"{{"reason":"{}"}}"#, error_reason(error));
        self.diag(level, target, message, &fields)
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
        query::query(&self.inner.cfg.dir, q)
    }

    pub fn export(&self, q: &Query, out_path: &std::path::Path) -> io::Result<u64> {
        self.inner.flush()?;
        export::export(&self.inner.cfg.dir, q, out_path)
    }

    /// Exports JSONL into the component default: `<Config.dir>/exports`, using
    /// the canonical `<host>-<YYYYMMDD>-<HHMMSS>.jsonl` name.
    pub fn export_default(&self, q: &Query, host: &str) -> io::Result<(PathBuf, u64)> {
        let export_dir = self.inner.cfg.dir.join("exports");
        self.export_named(q, &export_dir, host)
    }

    /// Exports JSONL into `export_dir` using the canonical
    /// `<host>-<YYYYMMDD>-<HHMMSS>.jsonl` name. Returns the written path and
    /// record count. The directory is created if missing.
    pub fn export_named(
        &self,
        q: &Query,
        export_dir: &std::path::Path,
        host: &str,
    ) -> io::Result<(PathBuf, u64)> {
        fs::create_dir_all(export_dir)?;
        self.inner.flush()?;
        let base = export_file_name(host, now_ns(), self.inner.cfg.tz_offset_min);
        for n in 1u64.. {
            let path = export_candidate(export_dir, &base, n);
            match export::export_new(&self.inner.cfg.dir, q, &path) {
                Ok(count) => return Ok((path, count)),
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
                Err(e) => return Err(e),
            }
        }
        unreachable!("u64 candidate names are never exhausted")
    }

    /// Creates a support directory with `logs.jsonl`, `environment.txt` and a
    /// privacy-safe `scope.txt`. The directory layout mirrors a support archive
    /// without adding a zip dependency to the crate.
    pub fn export_bundle(
        &self,
        q: &Query,
        out_dir: &std::path::Path,
        host: &str,
    ) -> io::Result<SupportBundle> {
        fs::create_dir_all(out_dir)?;
        let stamp = format::format_local_compact(now_ns(), self.inner.cfg.tz_offset_min);
        let base = format!("{}-support-{}", sanitize_project(host), stamp);
        let mut n = 1u64;
        let dir = loop {
            let candidate = bundle_candidate(out_dir, &base, n);
            match fs::create_dir(&candidate) {
                Ok(()) => break candidate,
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => n += 1,
                Err(e) => return Err(e),
            }
        };

        let log_path = dir.join("logs.jsonl");
        let records = self.export(q, &log_path)?;

        let environment_path = dir.join("environment.txt");
        fs::write(&environment_path, self.environment()?)?;

        let scope_path = dir.join("scope.txt");
        fs::write(
            &scope_path,
            format!(
                "since: {}\nuntil: {}\nkind: {}\nlevel_min: {}\nlevel_max: {}\naction_prefix: {}\nkeyword_filter: {}\nsession: {}\norder: {}\n",
                if q.from_ns == 0 { "all".to_string() } else { q.from_ns.to_string() },
                if q.to_ns == 0 { "all".to_string() } else { q.to_ns.to_string() },
                q.kind.map(|k| k.as_str()).unwrap_or("all"),
                q.min_level.map(|l| l.as_str()).unwrap_or("all"),
                q.max_level.map(|l| l.as_str()).unwrap_or("all"),
                if q.action_prefix.is_empty() { "all" } else { q.action_prefix.as_str() },
                !q.keyword.is_empty(),
                q.session.as_deref().unwrap_or("all"),
                match q.order { Order::OldestFirst => "oldest", Order::NewestFirst => "newest" }
            ),
        )?;

        Ok(SupportBundle {
            dir,
            log_path,
            environment_path,
            scope_path,
            records,
        })
    }

    pub fn stats(&self) -> io::Result<Stats> {
        self.inner.flush()?;
        query::stats(&self.inner.cfg.dir, self.inner.counters.dropped())
    }

    /// Deletes segments that start before `before_ns`. `before_ns = 0` clears
    /// every segment including the active one. Returns removed file count.
    pub fn clear(&self, before_ns: u64) -> io::Result<u64> {
        let removed = if before_ns == 0 {
            self.inner.sink.clear_all()?
        } else {
            self.inner.sink.clear_before(before_ns)?
        };
        // The crash sink must not keep writing to an inode that was just
        // unlinked by clear_all().
        self.inner
            .crash
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .reset();
        Ok(removed)
    }

    /// Installs a process-wide panic hook that writes a `panic` diagnostic at
    /// Fatal level before delegating to the previous hook. The most recent core
    /// wins; calling it twice does not stack hooks. It never waits on the normal
    /// writer: fatal records go through a dedicated crash sink.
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
                    let rec = Record {
                        seq: inner.next_seq(),
                        ts_ns: now_ns(),
                        kind: Kind::Diag,
                        level: Level::Fatal,
                        phase: Phase::None,
                        thread_id: thread_id(),
                        line: loc.map(|l| l.line()).unwrap_or(0),
                        duration_ns: 0,
                        action: "panic".to_string(),
                        message: msg,
                        fields: "{}".to_string(),
                        file: loc.map(|l| l.file().to_string()).unwrap_or_default(),
                        session: current_session().unwrap_or_default(),
                    };
                    inner.crash_write(&rec);
                }
                prev(info);
            }));
        });
    }

    pub fn set_min_diag_level(&self, level: Level) {
        self.inner.min_diag.store(level as u8, Ordering::Relaxed);
    }

    pub fn min_diag_level(&self) -> Level {
        Level::from_u8(self.inner.min_diag.load(Ordering::Relaxed))
    }

    /// Installs a `log` facade bridge so third-party Rust crates write into the
    /// diagnostic stream. Fails if the host process already installed a logger —
    /// callers should treat that as "degrade to own sinks", not as fatal.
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
                self.inner.cfg.enable_diag
                    && (level as u8) >= self.inner.min_diag.load(Ordering::Relaxed)
            }
            fn log(&self, record: &log::Record<'_>) {
                if !self.enabled(record.metadata()) {
                    return;
                }
                let level = bridge_level(record.level());
                let message = record.args().to_string();
                let _ = self.inner.diag_at(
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

/// Paired-operation guard. Dropping it without calling `finish()` still writes
/// an `end` record, so a forgotten call cannot produce an orphaned `start`.
pub struct Op {
    inner: Arc<Inner>,
    action: String,
    session: String,
    start_ns: u64,
    file: &'static str,
    line: u32,
    done: bool,
}

impl Op {
    pub fn action(&self) -> &str {
        &self.action
    }

    pub fn finish(mut self) {
        self.end(Phase::End, "ok", "{}");
    }

    pub fn finish_with(mut self, message: &str, fields: &str) {
        self.end(Phase::End, message, fields);
    }

    pub fn fail(mut self, message: &str) {
        self.end(Phase::Fail, message, "{}");
    }

    fn end(&mut self, phase: Phase, message: &str, fields: &str) {
        if self.done {
            return;
        }
        self.done = true;
        if !self.inner.cfg.enable_event {
            return;
        }
        let mut rec = Record::new_event(&self.action, phase, message, fields);
        rec.ts_ns = now_ns();
        rec.seq = self.inner.next_seq();
        rec.thread_id = thread_id();
        rec.file = self.file.to_string();
        rec.line = self.line;
        rec.session = self.session.clone();
        rec.duration_ns = rec.ts_ns.saturating_sub(self.start_ns);
        let _ = self.inner.write(&rec);
    }
}

impl Drop for Op {
    fn drop(&mut self) {
        if !self.done {
            self.end(Phase::End, "auto", "{}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tmp(name: &str) -> PathBuf {
        let p = std::env::temp_dir().join(format!("eglc-test-{}-{}", name, std::process::id()));
        let _ = fs::remove_dir_all(&p);
        p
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
        core.event("app.start", Phase::Start, "boot", "{}").unwrap();
        core.event(
            "screen.open",
            Phase::Start,
            "主界面",
            r#"{"screen":"Main"}"#,
        )
        .unwrap();
        core.event("screen.close", Phase::End, "主界面", r#"{"screen":"Main"}"#)
            .unwrap();
        core.event("app.exit", Phase::End, "bye", "{}").unwrap();
        core.flush().unwrap();

        let page = core.query(&Query::default()).unwrap();
        assert_eq!(page.items.len(), 4);
        assert_eq!(page.items[1].action, "screen.open");
        assert_eq!(page.items[1].fields, r#"{"screen":"Main"}"#);

        let page = core
            .query(&Query {
                action_prefix: "screen.".into(),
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
            core.event("item.click", Phase::Info, &format!("item {}", i), "{}")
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
    fn op_guard_records_duration() {
        let dir = tmp("op");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        {
            let op = core.begin("file.save", r#"{"path":"/a"}"#);
            std::thread::sleep(std::time::Duration::from_millis(5));
            op.finish();
        }
        core.flush().unwrap();
        let page = core
            .query(&Query {
                action_prefix: "file.save".into(),
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 2);
        assert_eq!(page.items[0].phase, Phase::Start);
        assert_eq!(page.items[1].phase, Phase::End);
        assert!(page.items[1].duration_ns >= 5_000_000);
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
        core.event("a", Phase::Info, "one", "{}").unwrap();
        core.flush().unwrap();
        drop(core);

        // Append a truncated garbage frame, simulating a kill mid-write.
        let seg = reader::list_segments(&dir).unwrap().pop().unwrap();
        use std::io::Write;
        let mut f = fs::OpenOptions::new().append(true).open(&seg.path).unwrap();
        f.write_all(&[0x4C, 0x47, 0x43, 0x31, 1]).unwrap();

        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        core.event("b", Phase::Info, "two", "{}").unwrap();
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
            core.event("item.click", Phase::Info, &format!("item {}", i), "{}")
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
            core.event(
                "pad",
                Phase::Info,
                &format!("{i} {}", "x".repeat(120)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();
        drop(core);

        let segs = reader::list_segments(&dir).unwrap();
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
            core.event(
                "pad",
                Phase::Info,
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
        core.event("bad.fields", Phase::Info, "truncated", "{oops")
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
                kind: Some(Kind::Diag),
                limit: 5,
                ..Query::default()
            })
            .unwrap();
        assert!(page
            .items
            .iter()
            .any(|r| r.action == "panic" && r.message.contains("boom-42")));
        assert!(page.items.iter().any(|r| r.level == Level::Fatal));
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
            core.event(
                "item",
                Phase::Info,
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
            core.event("item", Phase::Info, &format!("r{i}"), "{}")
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
            core.event("item", Phase::Info, &format!("r{i}"), "{}")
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
            core.event("item", Phase::Info, &format!("r{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();
        assert!(!reader::list_segments(&dir).unwrap().is_empty());
        assert!(std::fs::read_dir(&dir).unwrap().flatten().any(|e| e
            .path()
            .extension()
            .map(|x| x == "idx")
            .unwrap_or(false)));

        core.clear(0).unwrap();
        assert!(reader::list_segments(&dir).unwrap().is_empty());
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
                core.diag(Level::Info, "tick", &format!("d{i}"), "{}")
                    .unwrap();
            }
            core.event("item", Phase::Info, &format!("e{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();

        let page = core
            .query(&Query {
                kind: Some(Kind::Diag),
                limit: 50,
                order: Order::NewestFirst,
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 50);
        assert!(page.items.iter().all(|r| r.kind == Kind::Diag));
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
            core.event(
                "item",
                Phase::Info,
                &format!("{i} {}", "z".repeat(80)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();

        let segs = reader::list_segments(&dir).unwrap();
        assert_eq!(segs.len(), 3, "max_files must cap segments");
        let idx_count = std::fs::read_dir(&dir)
            .unwrap()
            .flatten()
            .filter(|e| e.path().extension().map(|x| x == "idx").unwrap_or(false))
            .count();
        assert_eq!(idx_count, 3, "every retained segment keeps its index");
    }
    #[test]
    fn session_correlates_events_and_filters() {
        let dir = tmp("session");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();

        let session_id = {
            let session = core.start_session("checkout");
            let id = session.id().to_string();
            core.event("cart.open", Phase::Start, "open", "{}").unwrap();
            core.diag(Level::Info, "cart", "line", "{}").unwrap();
            session.finish().unwrap();
            id
        };
        core.event("cart.closed", Phase::Info, "outside", "{}")
            .unwrap();
        core.flush().unwrap();

        let page = core
            .query(&Query {
                session: Some(session_id.clone()),
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 4, "start + event + diag + end");
        assert!(page.items.iter().all(|r| r.session == session_id));
        assert!(page.items.iter().any(|r| r.action == "session.start"));
        assert!(page.items.iter().any(|r| r.action == "session.end"));

        let outside = core
            .query(&Query {
                action_prefix: "cart.closed".into(),
                ..Query::default()
            })
            .unwrap();
        assert_eq!(outside.items.len(), 1);
        assert!(outside.items[0].session.is_empty());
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
            core.event("async.item", Phase::Info, &format!("{i}"), "{}")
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
        core.event("sync.item", Phase::Info, "one", "{}").unwrap();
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
            core.event(
                "pad",
                Phase::Info,
                &format!("{i} {}", "x".repeat(120)),
                "{}",
            )
            .unwrap();
        }
        core.flush().unwrap();
        let segs = reader::list_segments(&dir).unwrap();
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
    fn support_bundle_contains_scope_and_environment() {
        let dir = tmp("bundle");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            app_version: "1.2.3".into(),
            queue_capacity: 32,
            ..Config::default()
        })
        .unwrap();
        core.event("bundle.event", Phase::Info, "visible", "{}")
            .unwrap();
        core.flush().unwrap();
        let bundle = core
            .export_bundle(&Query::default(), &dir.join("support"), "HostApp")
            .unwrap();
        assert!(bundle.dir.exists());
        assert!(bundle.log_path.exists());
        assert!(bundle.environment_path.exists());
        assert!(bundle.scope_path.exists());
        assert_eq!(bundle.records, 1);
        let env = fs::read_to_string(&bundle.environment_path).unwrap();
        assert!(env.contains("app: t 1.2.3"));
        assert!(env.contains("writer: async"));
        let scope = fs::read_to_string(&bundle.scope_path).unwrap();
        assert!(scope.contains("keyword_filter: false"));
        assert!(
            !scope.contains("visible"),
            "scope must not leak record contents"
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
        core.event("a.one", Phase::Start, "first", r#"{"n":1}"#)
            .unwrap();
        core.event("a.two", Phase::End, "second", "{}").unwrap();
        let page = core.query(&Query::default()).unwrap();
        let jsonl = page.to_jsonl();
        assert_eq!(jsonl.lines().count(), 2);
        let first = page.items[0].to_json_line();
        assert_eq!(jsonl.lines().next().unwrap(), first);
        let (path, count) = core.export_default(&Query::default(), "MyApp").unwrap();
        assert_eq!(count, 2);
        assert_eq!(fs::read_to_string(path).unwrap(), jsonl);
    }

    #[test]
    fn concurrent_exports_never_share_a_path() {
        let dir = tmp("export-race");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        for i in 0..20 {
            core.event("probe", Phase::Info, &format!("m{i}"), "{}")
                .unwrap();
        }
        core.flush().unwrap();
        let handles: Vec<_> = (0..8)
            .map(|_| {
                let core = core.clone();
                std::thread::spawn(move || {
                    let mut paths = Vec::new();
                    for _ in 0..40 {
                        let (p, count) = core.export_default(&Query::default(), "Race").unwrap();
                        assert_eq!(count, 20);
                        paths.push(p);
                    }
                    paths
                })
            })
            .collect();
        let mut paths: Vec<PathBuf> = handles
            .into_iter()
            .flat_map(|h| h.join().unwrap())
            .collect();
        let total = paths.len();
        assert_eq!(total, 8 * 40);
        for p in &paths {
            assert!(p.exists());
            let lines = fs::read_to_string(p).unwrap().lines().count();
            assert_eq!(lines, 20, "{} was overwritten", p.display());
        }
        paths.sort();
        paths.dedup();
        assert_eq!(paths.len(), total, "two exports returned the same path");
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
                core.event(
                    "pad",
                    Phase::Info,
                    &format!("{i} {}", "x".repeat(100)),
                    "{}",
                )
                .unwrap();
            }
            core.flush().unwrap();
        }
        let before = reader::list_segments(&dir).unwrap().len();
        assert!(before >= 2, "expected multiple segments, got {before}");
        let core = Core::open(Config {
            max_age_days: u32::MAX,
            ..cfg
        })
        .unwrap();
        core.flush().unwrap();
        let after = reader::list_segments(&dir).unwrap().len();
        assert_eq!(
            before, after,
            "a huge max_age_days must not delete segments"
        );
    }

    #[test]
    fn error_diagnostic_uses_taxonomy_not_message() {
        let dir = tmp("error-taxonomy");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            ..Config::default()
        })
        .unwrap();
        let error = io::Error::new(
            io::ErrorKind::PermissionDenied,
            "secret /tmp/alice_token.txt",
        );
        core.diag_error(Level::Error, "fs", "read failed", &error)
            .unwrap();
        core.flush().unwrap();
        let page = core
            .query(&Query {
                kind: Some(Kind::Diag),
                ..Query::default()
            })
            .unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].fields, r#"{"reason":"permission_denied"}"#);
        assert!(!page.items[0].fields.contains("alice"));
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
                core.event("drop.item", Phase::Info, &format!("{i}"), "{}")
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
        let mut first = Record::new_event("replay.first", Phase::Info, "newer-ts", "{}");
        first.ts_ns = base + 200;
        let mut second = Record::new_event("replay.second", Phase::Info, "older-ts", "{}");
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
            core.event("order.item", Phase::Info, &format!("m{i}"), "{}")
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

        let bundle = core
            .export_bundle(&q, &dir.join("support"), "HostApp")
            .unwrap();
        let scope = fs::read_to_string(&bundle.scope_path).unwrap();
        assert!(scope.contains("order: newest"));
        let logs = fs::read_to_string(&bundle.log_path).unwrap();
        let first = logs.lines().next().unwrap();
        assert!(first.contains("\"message\":\"m2\""));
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
        core.event(
            "pretty",
            Phase::Info,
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
    fn disabled_events_skip_session_start_and_end_but_keep_diag_session() {
        let dir = tmp("no-events-session");
        let core = Core::open(Config {
            dir: dir.clone(),
            app_id: "t".into(),
            enable_event: false,
            enable_diag: true,
            ..Config::default()
        })
        .unwrap();
        let session = core.start_session("diag-only");
        let id = session.id().to_string();
        core.diag(Level::Info, "diag-only", "kept", "{}").unwrap();
        session.finish().unwrap();
        core.flush().unwrap();

        let page = core.query(&Query::default()).unwrap();
        assert_eq!(page.items.len(), 1);
        assert_eq!(page.items[0].kind, Kind::Diag);
        assert_eq!(page.items[0].session, id);
        assert!(core.current_session().is_none());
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
        let result = core.event("sync.io", Phase::Info, "fail", &big);
        assert!(result.is_err());
        let health = core.health();
        assert_eq!(health.failed_writes, 1);
        assert_eq!(health.last_failure, "io_error");
        let _ = fs::remove_file(&dir);
    }
}
