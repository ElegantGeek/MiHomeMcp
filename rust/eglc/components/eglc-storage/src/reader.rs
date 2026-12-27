#![forbid(unsafe_code)]

//! Segment discovery and streaming reader.

use std::fs::{self, File};
use std::io::{self, Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

use crate::format::{decode, parse_header, HEADER_LEN};
use crate::model::Record;

/// One `.lgc` file. Names sort chronologically because they start with a
/// zero-padded millisecond timestamp.
#[derive(Clone, Debug)]
pub struct SegmentInfo {
    pub name: String,
    pub path: PathBuf,
    pub ts_ms: u64,
}

pub fn list_segments(dir: &Path) -> io::Result<Vec<SegmentInfo>> {
    let mut out = Vec::new();
    if !dir.exists() {
        return Ok(out);
    }
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let name = entry.file_name().to_string_lossy().into_owned();
        if !name.ends_with(".lgc") {
            continue;
        }
        let ts_ms = name
            .split('-')
            .next()
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(0);
        out.push(SegmentInfo {
            path: entry.path(),
            name,
            ts_ms,
        });
    }
    out.sort_by(|a, b| a.name.cmp(&b.name));
    Ok(out)
}

fn read_exact_opt<R: Read>(r: &mut R, buf: &mut [u8]) -> io::Result<bool> {
    let mut filled = 0;
    while filled < buf.len() {
        match r.read(&mut buf[filled..]) {
            Ok(0) => return Ok(false),
            Ok(n) => filled += n,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        }
    }
    Ok(true)
}

/// Cursor format: `"<file name>#<byte offset>"`; the offset points at the next
/// unread frame, so it stays valid while more frames are appended.
pub fn format_cursor(segment: &str, next_offset: u64) -> String {
    format!("{}#{}", segment, next_offset)
}

fn parse_cursor(cursor: &str, segs: &[SegmentInfo]) -> Option<(usize, u64)> {
    let (name, off) = cursor.rsplit_once('#')?;
    let idx = segs.iter().position(|s| s.name == name)?;
    Some((idx, off.parse::<u64>().ok()?))
}

/// Reads frames in `[start, end)` of one segment. Used by the indexed query path;
/// a frame that would cross `end` is ignored so block boundaries stay honest.
/// The callback receives the frame's starting byte offset in the segment.
pub fn read_block<F>(seg: &SegmentInfo, start: u64, end: u64, mut f: F) -> io::Result<()>
where
    F: FnMut(&Record, u64) -> bool,
{
    if end <= start {
        return Ok(());
    }
    let mut file = File::open(&seg.path)?;
    if start > 0 {
        file.seek(SeekFrom::Start(start))?;
    }
    let mut off = start;
    while off + HEADER_LEN as u64 <= end {
        let mut header = [0u8; HEADER_LEN];
        if !read_exact_opt(&mut file, &mut header)? {
            break;
        }
        let h = match parse_header(&header) {
            Some(h) => h,
            None => break,
        };
        let frame_len = HEADER_LEN as u64 + h.payload_len as u64;
        if off + frame_len > end {
            break;
        }
        let mut payload = vec![0u8; h.payload_len as usize];
        if !read_exact_opt(&mut file, &mut payload)? {
            break;
        }
        let rec = match decode(&header, &payload) {
            Some(r) => r,
            None => break,
        };
        let frame_off = off;
        off += frame_len;
        if !f(&rec, frame_off) {
            return Ok(());
        }
    }
    Ok(())
}

/// Stream every record from `cursor` onward. The callback returns `false` to stop.
/// Scanning stops at the first corrupt frame in a file: that is the crash tail.
pub fn visit<F>(dir: &Path, cursor: Option<&str>, mut f: F) -> io::Result<()>
where
    F: FnMut(&Record, &str, u64) -> bool,
{
    let segs = list_segments(dir)?;
    if segs.is_empty() {
        return Ok(());
    }
    let (start_idx, start_off) = match cursor {
        Some(c) => parse_cursor(c, &segs).unwrap_or((0, 0)),
        None => (0, 0),
    };

    for (i, seg) in segs.iter().enumerate().skip(start_idx) {
        let mut file = match File::open(&seg.path) {
            Ok(f) => f,
            Err(_) => continue,
        };
        let mut off = if i == start_idx { start_off } else { 0 };
        if off > 0 && file.seek(SeekFrom::Start(off)).is_err() {
            continue;
        }
        loop {
            let mut header = [0u8; HEADER_LEN];
            if !read_exact_opt(&mut file, &mut header)? {
                break;
            }
            let h = match parse_header(&header) {
                Some(h) => h,
                None => break,
            };
            let mut payload = vec![0u8; h.payload_len as usize];
            if !read_exact_opt(&mut file, &mut payload)? {
                break;
            }
            let rec = match decode(&header, &payload) {
                Some(r) => r,
                None => break,
            };
            off += HEADER_LEN as u64 + payload.len() as u64;
            if !f(&rec, &seg.name, off) {
                return Ok(());
            }
        }
    }
    Ok(())
}

#[derive(Clone, Copy, Debug, Default)]
pub struct Stats {
    pub records: u64,
    pub bytes: u64,
    pub segments: u64,
    pub dropped: u64,
    pub oldest_ns: u64,
    pub newest_ns: u64,
}

fn sum_bytes(segs: &[SegmentInfo]) -> u64 {
    segs.iter()
        .filter_map(|s| fs::metadata(&s.path).ok())
        .map(|m| m.len())
        .sum()
}

pub fn collect_stats(dir: &Path, dropped: u64) -> io::Result<Stats> {
    let segs = list_segments(dir)?;
    let bytes = sum_bytes(&segs);
    let mut stats = Stats {
        bytes,
        segments: segs.len() as u64,
        dropped,
        ..Stats::default()
    };
    visit(dir, None, |rec, _, _| {
        stats.records += 1;
        if stats.oldest_ns == 0 || rec.ts_ns < stats.oldest_ns {
            stats.oldest_ns = rec.ts_ns;
        }
        if rec.ts_ns > stats.newest_ns {
            stats.newest_ns = rec.ts_ns;
        }
        true
    })?;
    Ok(stats)
}
