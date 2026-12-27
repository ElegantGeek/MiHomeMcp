#![forbid(unsafe_code)]

//! Buffered, append-only segment writer with size rotation and retention.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::PathBuf;
use std::time::{Duration, Instant};

use crate::format::{encode, validate_record};
use crate::index;
use crate::model::Record;
use crate::reader::list_segments;
use crate::time::now_ns;

pub const FLUSH_THRESHOLD: usize = 32 * 1024;
const SYNC_INTERVAL: Duration = Duration::from_millis(500);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FsyncPolicy {
    /// Never call fsync. Fastest; the OS page cache still survives process death.
    Never,
    /// fsync at most every 500 ms on flush.
    Batched,
    /// fsync after every flush. Slowest, safest against power loss.
    Always,
}

impl FsyncPolicy {
    pub fn from_u8(v: u8) -> FsyncPolicy {
        match v {
            0 => FsyncPolicy::Never,
            2 => FsyncPolicy::Always,
            _ => FsyncPolicy::Batched,
        }
    }
}

pub fn sanitize(s: &str) -> String {
    let mut out = String::with_capacity(24);
    for c in s.chars() {
        if out.len() >= 24 {
            break;
        }
        if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
            out.push(c);
        } else {
            out.push('_');
        }
    }
    if out.is_empty() {
        "app".to_string()
    } else {
        out
    }
}

pub struct Writer {
    dir: PathBuf,
    app_id: String,
    process_tag: String,
    buf: Vec<u8>,
    file: Option<File>,
    cur_name: Option<String>,
    seg_bytes: u64,
    seg: u32,
    max_file_bytes: u64,
    max_files: usize,
    max_age_days: u32,
    max_total_bytes: u64,
    fsync: FsyncPolicy,
    last_sync: Instant,
    index_file: Option<File>,
    index_buf: Vec<u8>,
    frames_in_block: u32,
}

impl Writer {
    #[allow(clippy::too_many_arguments)]
    pub fn new(
        dir: PathBuf,
        app_id: String,
        process_tag: String,
        max_file_bytes: u64,
        max_files: usize,
        max_age_days: u32,
        max_total_bytes: u64,
        fsync: FsyncPolicy,
    ) -> io::Result<Writer> {
        fs::create_dir_all(&dir)?;
        let w = Writer {
            dir,
            app_id,
            process_tag,
            buf: Vec::with_capacity(FLUSH_THRESHOLD + 4096),
            file: None,
            cur_name: None,
            seg_bytes: 0,
            seg: 0,
            max_file_bytes: max_file_bytes.max(4 * 1024),
            max_files: max_files.max(1),
            max_age_days,
            max_total_bytes,
            fsync,
            last_sync: Instant::now(),
            index_file: None,
            index_buf: Vec::new(),
            frames_in_block: 0,
        };
        // Apply retention to existing segments at open, then leave the new
        // segment lazy: a read-only open must not leave an empty .lgc behind.
        w.prune()?;
        Ok(w)
    }

    fn open_segment(&mut self, reset_index: bool) -> io::Result<()> {
        self.file = None;
        if reset_index {
            self.index_file = None;
            self.index_buf.clear();
            self.frames_in_block = 0;
        }
        let ts_ms = now_ns() / 1_000_000;
        for _ in 0..200 {
            let name = format!(
                "{:013}-{:04}-{}-{}-{}.lgc",
                ts_ms,
                self.seg,
                sanitize(&self.app_id),
                sanitize(&self.process_tag),
                std::process::id()
            );
            let path = self.dir.join(&name);
            match OpenOptions::new().create_new(true).append(true).open(&path) {
                Ok(f) => {
                    // The .lgc file is brand new, so any leftover .idx is stale.
                    let idx = index::path_for(&path);
                    let index_file = match File::create(&idx) {
                        Ok(mut i) => {
                            let ok = i.write_all(&index::header()).is_ok();
                            if ok {
                                Some(i)
                            } else {
                                None
                            }
                        }
                        Err(_) => None,
                    };
                    self.index_file = index_file;
                    self.file = Some(f);
                    self.cur_name = Some(name);
                    self.seg_bytes = 0;
                    self.seg = self.seg.wrapping_add(1);
                    self.last_sync = Instant::now();
                    self.prune()?;
                    return Ok(());
                }
                Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
                    self.seg = self.seg.wrapping_add(1);
                }
                Err(e) => return Err(e),
            }
        }
        Err(io::Error::new(
            io::ErrorKind::AlreadyExists,
            "no free segment name",
        ))
    }

    fn prune(&self) -> io::Result<()> {
        let segs = list_segments(&self.dir)?;
        // Saturating on purpose: a huge max_age_days (e.g. "keep forever")
        // yields cutoff 0, which never matches, instead of underflowing into
        // a panic (debug) or a wrapped cutoff that deletes every old segment.
        let cutoff_ms = if self.max_age_days > 0 {
            (now_ns() / 1_000_000)
                .saturating_sub((self.max_age_days as u64).saturating_mul(86_400_000))
        } else {
            0
        };
        let mut remaining = segs.len();
        let mut total: u64 = segs
            .iter()
            .filter_map(|s| fs::metadata(&s.path).ok())
            .map(|m| m.len())
            .sum();

        // Iterate oldest-first. Deleting an older segment can never touch the
        // active segment, and recomputing `remaining` respects failed deletes.
        for s in &segs {
            if Some(&s.name) == self.cur_name.as_ref() {
                continue;
            }
            let too_many = remaining > self.max_files;
            let too_old = self.max_age_days > 0 && s.ts_ms < cutoff_ms;
            let too_large = self.max_total_bytes > 0 && total > self.max_total_bytes;
            if !(too_many || too_old || too_large) {
                continue;
            }
            let len = fs::metadata(&s.path).map(|m| m.len()).unwrap_or(0);
            if fs::remove_file(&s.path).is_ok() {
                remaining = remaining.saturating_sub(1);
                total = total.saturating_sub(len);
            }
            let _ = fs::remove_file(index::path_for(&s.path));
        }
        Ok(())
    }

    fn maybe_sync(&mut self) -> io::Result<()> {
        match self.fsync {
            FsyncPolicy::Never => Ok(()),
            FsyncPolicy::Always => {
                if let Some(f) = self.file.as_mut() {
                    f.sync_data()?;
                }
                if let Some(i) = self.index_file.as_mut() {
                    i.sync_data()?;
                }
                self.last_sync = Instant::now();
                Ok(())
            }
            FsyncPolicy::Batched => {
                if self.last_sync.elapsed() >= SYNC_INTERVAL {
                    if let Some(f) = self.file.as_mut() {
                        f.sync_data()?;
                    }
                    if let Some(i) = self.index_file.as_mut() {
                        i.sync_data()?;
                    }
                    self.last_sync = Instant::now();
                }
                Ok(())
            }
        }
    }

    fn flush_index(&mut self) -> io::Result<()> {
        if self.index_buf.is_empty() {
            return Ok(());
        }
        if let Some(i) = self.index_file.as_mut() {
            i.write_all(&self.index_buf)?;
        }
        self.index_buf.clear();
        Ok(())
    }

    pub fn write(&mut self, rec: &Record) -> io::Result<()> {
        validate_record(rec)?;
        if self.frames_in_block == 0 {
            let offset = self.seg_bytes + self.buf.len() as u64;
            let entry = index::Entry {
                ts_ns: rec.ts_ns,
                seq: rec.seq,
                offset,
            };
            self.index_buf.extend_from_slice(&index::encode(&entry));
        }
        self.frames_in_block = (self.frames_in_block + 1) % index::INDEX_STRIDE;
        encode(rec, &mut self.buf);
        let flush_at = self.max_file_bytes.saturating_sub(self.seg_bytes).max(1) as usize;
        if self.buf.len() >= FLUSH_THRESHOLD || self.buf.len() >= flush_at {
            self.flush_buffer()?;
        }
        Ok(())
    }

    pub fn flush_buffer(&mut self) -> io::Result<()> {
        if !self.buf.is_empty() {
            if self.file.is_none() {
                self.open_segment(false)?;
            }
            let len = self.buf.len() as u64;
            if let Some(f) = self.file.as_mut() {
                f.write_all(&self.buf)?;
            }
            self.buf.clear();
            self.seg_bytes += len;
        }
        self.flush_index()?;
        self.maybe_sync()?;
        if self.seg_bytes >= self.max_file_bytes {
            self.flush_index()?;
            self.index_file = None;
            self.open_segment(true)?;
        }
        Ok(())
    }

    /// Deletes whole segments whose start timestamp is older than `before_ns`.
    /// The currently open segment is never deleted. Returns the removed file count.
    pub fn clear_before(&mut self, before_ns: u64) -> io::Result<u64> {
        let before_ms = before_ns / 1_000_000;
        let segs = list_segments(&self.dir)?;
        let mut removed = 0u64;
        for s in segs {
            if s.ts_ms < before_ms && Some(&s.name) != self.cur_name.as_ref() {
                if fs::remove_file(&s.path).is_ok() {
                    removed += 1;
                }
                let _ = fs::remove_file(index::path_for(&s.path));
            }
        }
        Ok(removed)
    }

    /// Removes every segment, including the active one, and leaves the writer
    /// closed. The next write lazily creates a fresh segment with a fresh index.
    pub fn clear_all(&mut self) -> io::Result<u64> {
        self.buf.clear();
        self.file = None;
        self.index_file = None;
        self.index_buf.clear();
        self.frames_in_block = 0;
        self.cur_name = None;
        self.seg_bytes = 0;

        let segs = list_segments(&self.dir)?;
        let mut removed = 0u64;
        for s in segs {
            if fs::remove_file(&s.path).is_ok() {
                removed += 1;
            }
            let _ = fs::remove_file(index::path_for(&s.path));
        }
        Ok(removed)
    }
}

impl Drop for Writer {
    fn drop(&mut self) {
        let _ = self.flush_buffer();
        if self.fsync == FsyncPolicy::Never {
            return;
        }
        if let Some(f) = self.file.as_mut() {
            let _ = f.sync_data();
        }
        if let Some(i) = self.index_file.as_mut() {
            let _ = i.sync_data();
        }
    }
}
