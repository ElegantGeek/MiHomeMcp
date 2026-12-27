#![forbid(unsafe_code)]

//! Sparse per-segment index.
//!
//! Every `INDEX_STRIDE` frames the writer appends a 32-byte checkpoint to
//! `<segment>.idx`:
//!
//! ```text
//!   0  8  timestamp (unix ns)
//!   8  8  sequence
//!  16  8  byte offset of the frame in the `.lgc` file
//!  24  4  crc32 over bytes 0..24
//!  28  4  reserved (0)
//! ```
//!
//! The file starts with an 8-byte header (`LGCI`, version, entry size).
//! A truncated or corrupt index is safe: [`load`] stops at the first bad entry
//! and [`blocks`] always covers the whole segment, so a missing tail only makes
//! the last block larger.

use std::fs;
use std::path::{Path, PathBuf};

use crate::format::crc32;

pub const INDEX_STRIDE: u32 = 64;
const MAGIC: [u8; 4] = *b"LGCI";
const VERSION: u8 = 1;
const ENTRY_LEN: usize = 32;
const HEADER_LEN: usize = 8;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Entry {
    pub ts_ns: u64,
    pub seq: u64,
    pub offset: u64,
}

pub fn path_for(segment: &Path) -> PathBuf {
    segment.with_extension("idx")
}

pub fn header() -> [u8; HEADER_LEN] {
    let mut h = [0u8; HEADER_LEN];
    h[0..4].copy_from_slice(&MAGIC);
    h[4] = VERSION;
    h[5] = ENTRY_LEN as u8;
    h
}

pub fn encode(entry: &Entry) -> [u8; ENTRY_LEN] {
    let mut b = [0u8; ENTRY_LEN];
    b[0..8].copy_from_slice(&entry.ts_ns.to_le_bytes());
    b[8..16].copy_from_slice(&entry.seq.to_le_bytes());
    b[16..24].copy_from_slice(&entry.offset.to_le_bytes());
    let crc = crc32(&b[0..24]);
    b[24..28].copy_from_slice(&crc.to_le_bytes());
    b
}

fn u32_at(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

fn u64_at(b: &[u8], off: usize) -> u64 {
    u64::from_le_bytes([
        b[off],
        b[off + 1],
        b[off + 2],
        b[off + 3],
        b[off + 4],
        b[off + 5],
        b[off + 6],
        b[off + 7],
    ])
}

/// Loads the valid prefix of an index. Missing file, wrong magic, truncated
/// entries and CRC failures all degrade to "fewer checkpoints", never to an error.
pub fn load(segment: &Path, segment_len: u64) -> Vec<Entry> {
    let bytes = match fs::read(path_for(segment)) {
        Ok(b) => b,
        Err(_) => return Vec::new(),
    };
    if bytes.len() < HEADER_LEN
        || bytes[0..4] != MAGIC
        || bytes[4] != VERSION
        || bytes[5] as usize != ENTRY_LEN
    {
        return Vec::new();
    }

    let mut out = Vec::with_capacity((bytes.len() - HEADER_LEN) / ENTRY_LEN);
    let mut last_offset = 0u64;
    let mut offset = HEADER_LEN;
    while offset + ENTRY_LEN <= bytes.len() {
        let chunk = &bytes[offset..offset + ENTRY_LEN];
        offset += ENTRY_LEN;
        let crc = u32_at(chunk, 24);
        if crc32(&chunk[0..24]) != crc {
            break;
        }
        let entry = Entry {
            ts_ns: u64_at(chunk, 0),
            seq: u64_at(chunk, 8),
            offset: u64_at(chunk, 16),
        };
        // Offsets must point inside the segment and move forward.
        if entry.offset >= segment_len || (entry.offset > 0 && entry.offset < last_offset) {
            break;
        }
        if entry.offset > 0 {
            last_offset = entry.offset;
        }
        out.push(entry);
    }
    out
}

/// Byte ranges `(start, end)` covering the segment, newest block last.
/// Always starts at 0 and ends at `segment_len`, with or without an index.
pub fn blocks(segment: &Path, segment_len: u64) -> Vec<(u64, u64)> {
    if segment_len == 0 {
        return Vec::new();
    }
    let entries = load(segment, segment_len);
    let mut starts = Vec::with_capacity(entries.len() + 1);
    starts.push(0u64);
    for e in entries {
        if e.offset == 0 {
            continue;
        }
        if starts.last() != Some(&e.offset) {
            starts.push(e.offset);
        }
    }
    starts.sort_unstable();
    starts.dedup();

    let mut out = Vec::with_capacity(starts.len());
    for (i, start) in starts.iter().enumerate() {
        let end = starts.get(i + 1).copied().unwrap_or(segment_len);
        if end > *start {
            out.push((*start, end));
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs::File;
    use std::io::Write;

    #[test]
    fn truncated_tail_is_ignored() {
        let dir = std::env::temp_dir().join(format!("logcore-idx-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let seg = dir.join("0000000000001-0000-app-main-1.lgc");
        File::create(&seg).unwrap().write_all(&[0u8; 128]).unwrap();

        let idx = path_for(&seg);
        let mut f = File::create(&idx).unwrap();
        f.write_all(&header()).unwrap();
        for i in 0..3 {
            let e = Entry {
                ts_ns: i,
                seq: i,
                offset: i * 40,
            };
            f.write_all(&encode(&e)).unwrap();
        }
        // A partial trailing entry must not hide the valid prefix.
        f.write_all(&[1, 2, 3]).unwrap();
        drop(f);

        let entries = load(&seg, 128);
        assert_eq!(entries.len(), 3);
        let blocks = blocks(&seg, 128);
        assert_eq!(blocks, vec![(0, 40), (40, 80), (80, 128)]);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn bad_crc_stops_the_prefix() {
        let dir = std::env::temp_dir().join(format!("logcore-idxcrc-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let seg = dir.join("0000000000001-0000-app-main-1.lgc");
        File::create(&seg).unwrap().write_all(&[0u8; 64]).unwrap();

        let mut b = encode(&Entry {
            ts_ns: 1,
            seq: 1,
            offset: 0,
        });
        b[0] ^= 0xFF; // corrupt the timestamp, CRC no longer matches
        let mut f = File::create(path_for(&seg)).unwrap();
        f.write_all(&header()).unwrap();
        f.write_all(&b).unwrap();
        f.write_all(&encode(&Entry {
            ts_ns: 2,
            seq: 2,
            offset: 32,
        }))
        .unwrap();
        drop(f);

        assert!(load(&seg, 64).is_empty());
        assert_eq!(blocks(&seg, 64), vec![(0, 64)]);
        let _ = fs::remove_dir_all(&dir);
    }
}
