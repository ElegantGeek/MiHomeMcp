//! Optional panic sink. Uses its own file and mutex so a panic while the normal
//! writer lock is held (or the async queue is full) can still persist a Fatal
//! record in the same LGC1 format.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::PathBuf;

use eglc_storage::format::{encode, validate_record};
use eglc_storage::time::now_ns;
use eglc_storage::writer::sanitize;
use eglc_storage::Record;

const CRASH_SEGMENT_BYTES: u64 = 256 * 1024;

pub(crate) struct CrashWriter {
    dir: PathBuf,
    app_id: String,
    process_tag: String,
    file: Option<File>,
    path: Option<PathBuf>,
    bytes: u64,
    seg: u64,
}

impl CrashWriter {
    pub(crate) fn new(dir: PathBuf, app_id: String, process_tag: String) -> CrashWriter {
        CrashWriter {
            dir,
            app_id,
            process_tag,
            file: None,
            path: None,
            bytes: 0,
            seg: 0,
        }
    }

    fn open(&mut self) -> io::Result<()> {
        self.file = None;
        self.path = None;
        self.bytes = 0;
        let ts_ms = now_ns() / 1_000_000;
        for _ in 0..200 {
            let name = format!(
                "{:013}-crash-{:04}-{}-{}-{}.lgc",
                ts_ms,
                self.seg,
                sanitize(&self.app_id),
                sanitize(&self.process_tag),
                std::process::id()
            );
            let path = self.dir.join(name);
            match OpenOptions::new().create_new(true).append(true).open(&path) {
                Ok(f) => {
                    self.file = Some(f);
                    self.path = Some(path);
                    self.seg = self.seg.wrapping_add(1);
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
            "no free crash segment name",
        ))
    }

    pub(crate) fn write(&mut self, rec: &Record) -> io::Result<()> {
        validate_record(rec)?;
        fs::create_dir_all(&self.dir)?;
        // The active file may have been removed by `clear` or retention since
        // the last panic. Reopen instead of writing to a deleted inode.
        if let Some(path) = self.path.as_ref() {
            if !path.exists() {
                self.file = None;
                self.path = None;
            }
        }
        let mut frame = Vec::new();
        encode(rec, &mut frame);
        if self.file.is_none() || self.bytes + frame.len() as u64 > CRASH_SEGMENT_BYTES {
            self.open()?;
        }
        let file = self
            .file
            .as_mut()
            .ok_or_else(|| io::Error::new(io::ErrorKind::BrokenPipe, "crash sink is not open"))?;
        file.write_all(&frame)?;
        file.sync_data()?;
        self.bytes += frame.len() as u64;
        Ok(())
    }

    pub(crate) fn reset(&mut self) {
        self.file = None;
        self.path = None;
        self.bytes = 0;
    }
}
