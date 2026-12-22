//! Independent fatal/crash sink.
//!
//! A panic can happen while the normal writer lock is held, or while a bounded
//! async queue is full. The crash sink therefore has its own file and its own
//! mutex; it never waits behind the normal writer. Its files use the same
//! `LGC1` frame format and are found by the normal reader, so a fatal record is
//! still visible through `Core::query`.

use std::fs::{self, File, OpenOptions};
use std::io::{self, Write};
use std::path::PathBuf;

use crate::format::{encode, validate_record};
use crate::record::Record;
use crate::writer::sanitize;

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
        let ts_ms = crate::now_ns() / 1_000_000;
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
        // Fatal records are rare; pay for durability here instead of batching.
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
