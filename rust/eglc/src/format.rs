//! Binary frame format, CRC, and calendar helpers.
//!
//! Frame layout (all integers little-endian):
//!
//! ```text
//! off  size  field
//!   0     4  magic "LGC1"
//!   4     1  format version (2; version 1 is still readable)
//!   5     1  kind    (0=event, 1=diag)
//!   6     1  level   (0..5)
//!   7     1  phase   (0=start,1=end,2=fail,3=info,255=none)
//!   8     8  seq
//!  16     8  timestamp, unix nanoseconds
//!  24     8  thread id (core-local, stable for process lifetime)
//!  32     4  source line
//!  36     4  fields length
//!  40     8  duration, nanoseconds (0 when not an end event)
//!  48     4  payload length (includes the 8-byte string-length prefix)
//!  52     4  crc32 over header[0..52] then payload
//!  56     n  payload:
//!            u16 action_len, u16 message_len, u16 file_len, u16 session_len
//!            action bytes, message bytes, file bytes, session bytes, fields bytes
//! ```
//!
//! Version 2 makes the former reserved `u16` a `session_len` and appends the
//! session id after the file name. Version 1 frames have `session_len = 0`, so
//! the same decoder still reads old segments without migration.
//!
//! A reader that hits a magic/version/CRC mismatch stops at that offset: that is
//! exactly the "process was killed mid-write" case, and everything before it stays valid.

use crate::record::{Kind, Level, Phase, Record};

pub const MAGIC: [u8; 4] = *b"LGC1";
pub const VERSION: u8 = 2;
/// Version 1 remains readable; its fourth payload `u16` was reserved.
pub const LEGACY_VERSION: u8 = 1;
pub const HEADER_LEN: usize = 56;
pub const LEN_PREFIX: usize = 8;
/// Guard rail: a single record larger than this is treated as corruption.
pub const MAX_PAYLOAD: u32 = 4 * 1024 * 1024;

/// Reject records that the v1 frame cannot represent instead of writing a
/// frame that the reader will later stop at as corruption. The action,
/// message and file are length-prefixed with `u16`; the whole payload is
/// guarded by [`MAX_PAYLOAD`].
pub fn validate_record(rec: &Record) -> std::io::Result<()> {
    if rec.action.len() > u16::MAX as usize {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("action too long: {} bytes (max 65535)", rec.action.len()),
        ));
    }
    if rec.message.len() > u16::MAX as usize {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("message too long: {} bytes (max 65535)", rec.message.len()),
        ));
    }
    if rec.file.len() > u16::MAX as usize {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("file too long: {} bytes (max 65535)", rec.file.len()),
        ));
    }
    if rec.session.len() > u16::MAX as usize {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("session too long: {} bytes (max 65535)", rec.session.len()),
        ));
    }
    let payload = LEN_PREFIX
        .checked_add(rec.action.len())
        .and_then(|n| n.checked_add(rec.message.len()))
        .and_then(|n| n.checked_add(rec.file.len()))
        .and_then(|n| n.checked_add(rec.session.len()))
        .and_then(|n| n.checked_add(rec.fields.len()))
        .ok_or_else(|| {
            std::io::Error::new(std::io::ErrorKind::InvalidInput, "record length overflow")
        })?;
    if payload > MAX_PAYLOAD as usize {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("record payload too large: {payload} bytes (max {MAX_PAYLOAD})"),
        ));
    }
    Ok(())
}

const fn crc_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut i = 0usize;
    while i < 256 {
        let mut c = i as u32;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 != 0 {
                0xEDB8_8320 ^ (c >> 1)
            } else {
                c >> 1
            };
            k += 1;
        }
        table[i] = c;
        i += 1;
    }
    table
}

static CRC_TABLE: [u32; 256] = crc_table();

pub fn crc32_update(mut crc: u32, data: &[u8]) -> u32 {
    for &b in data {
        crc = CRC_TABLE[((crc ^ b as u32) & 0xFF) as usize] ^ (crc >> 8);
    }
    crc
}

#[allow(dead_code)]
pub fn crc32(data: &[u8]) -> u32 {
    crc32_update(0xFFFF_FFFF, data) ^ 0xFFFF_FFFF
}

/// Header fields decoded from the fixed part of a frame.
#[derive(Clone, Copy, Debug)]
pub struct Header {
    pub version: u8,
    pub kind: Kind,
    pub level: Level,
    pub phase: Phase,
    pub seq: u64,
    pub ts_ns: u64,
    pub thread_id: u64,
    pub line: u32,
    pub duration_ns: u64,
    pub payload_len: u32,
    pub crc: u32,
}

fn put_u16(out: &mut Vec<u8>, v: u16) {
    out.extend_from_slice(&v.to_le_bytes());
}

/// Encode one record into `out`, appending a complete frame.
pub fn encode(rec: &Record, out: &mut Vec<u8>) {
    let start = out.len();
    out.resize(start + HEADER_LEN, 0);

    let payload_start = out.len();
    let action_len = rec.action.len().min(u16::MAX as usize) as u16;
    let message_len = rec.message.len().min(u16::MAX as usize) as u16;
    let file_len = rec.file.len().min(u16::MAX as usize) as u16;
    let session_len = rec.session.len().min(u16::MAX as usize) as u16;
    put_u16(out, action_len);
    put_u16(out, message_len);
    put_u16(out, file_len);
    put_u16(out, session_len);
    out.extend_from_slice(rec.action.as_bytes());
    out.extend_from_slice(rec.message.as_bytes());
    out.extend_from_slice(rec.file.as_bytes());
    out.extend_from_slice(rec.session.as_bytes());
    out.extend_from_slice(rec.fields.as_bytes());
    let payload_len = (out.len() - payload_start) as u32;

    let mut header = [0u8; HEADER_LEN];
    header[0..4].copy_from_slice(&MAGIC);
    header[4] = VERSION;
    header[5] = rec.kind as u8;
    header[6] = rec.level as u8;
    header[7] = rec.phase as u8;
    header[8..16].copy_from_slice(&rec.seq.to_le_bytes());
    header[16..24].copy_from_slice(&rec.ts_ns.to_le_bytes());
    header[24..32].copy_from_slice(&rec.thread_id.to_le_bytes());
    header[32..36].copy_from_slice(&rec.line.to_le_bytes());
    header[36..40].copy_from_slice(&(rec.fields.len() as u32).to_le_bytes());
    header[40..48].copy_from_slice(&rec.duration_ns.to_le_bytes());
    header[48..52].copy_from_slice(&payload_len.to_le_bytes());

    let mut crc = crc32_update(0xFFFF_FFFF, &header[0..52]);
    crc = crc32_update(crc, &out[payload_start..]);
    let crc = crc ^ 0xFFFF_FFFF;
    header[52..56].copy_from_slice(&crc.to_le_bytes());

    out[start..start + HEADER_LEN].copy_from_slice(&header);
}

fn read_u16(b: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([b[off], b[off + 1]])
}

fn read_u32(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

fn read_u64(b: &[u8], off: usize) -> u64 {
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

/// Parse the fixed header. Returns `None` for magic/version/plausibility failures.
pub fn parse_header(h: &[u8]) -> Option<Header> {
    if h.len() < HEADER_LEN || h[0..4] != MAGIC {
        return None;
    }
    let version = h[4];
    if version != VERSION && version != LEGACY_VERSION {
        return None;
    }
    let kind = match h[5] {
        0 => Kind::Event,
        1 => Kind::Diag,
        _ => return None,
    };
    let payload_len = read_u32(h, 48);
    if payload_len < LEN_PREFIX as u32 || payload_len > MAX_PAYLOAD {
        return None;
    }
    Some(Header {
        version,
        kind,
        level: Level::from_u8(h[6]),
        phase: match h[7] {
            0 => Phase::Start,
            1 => Phase::End,
            2 => Phase::Fail,
            3 => Phase::Info,
            _ => Phase::None,
        },
        seq: read_u64(h, 8),
        ts_ns: read_u64(h, 16),
        thread_id: read_u64(h, 24),
        line: read_u32(h, 32),
        duration_ns: read_u64(h, 40),
        payload_len,
        crc: read_u32(h, 52),
    })
}

/// Decode a full frame from its header bytes and payload bytes, verifying CRC and lengths.
pub fn decode(header_bytes: &[u8], payload: &[u8]) -> Option<Record> {
    let h = parse_header(header_bytes)?;
    if payload.len() != h.payload_len as usize {
        return None;
    }
    let mut crc = crc32_update(0xFFFF_FFFF, &header_bytes[0..52]);
    crc = crc32_update(crc, payload);
    if (crc ^ 0xFFFF_FFFF) != h.crc {
        return None;
    }

    let action_len = read_u16(payload, 0) as usize;
    let message_len = read_u16(payload, 2) as usize;
    let file_len = read_u16(payload, 4) as usize;
    let session_len = if h.version >= VERSION {
        read_u16(payload, 6) as usize
    } else {
        0
    };
    let body = payload.len().saturating_sub(LEN_PREFIX);
    if action_len + message_len + file_len + session_len > body {
        return None;
    }
    let a0 = LEN_PREFIX;
    let a1 = a0 + action_len;
    let m1 = a1 + message_len;
    let f1 = m1 + file_len;
    let s1 = f1 + session_len;
    let fields_len = read_u32(header_bytes, 36) as usize;
    let f_end = s1 + fields_len.min(payload.len().saturating_sub(s1));

    Some(Record {
        seq: h.seq,
        ts_ns: h.ts_ns,
        kind: h.kind,
        level: h.level,
        phase: h.phase,
        thread_id: h.thread_id,
        line: h.line,
        duration_ns: h.duration_ns,
        action: String::from_utf8_lossy(&payload[a0..a1]).into_owned(),
        message: String::from_utf8_lossy(&payload[a1..m1]).into_owned(),
        fields: String::from_utf8_lossy(&payload[s1..f_end]).into_owned(),
        file: String::from_utf8_lossy(&payload[m1..f1]).into_owned(),
        session: String::from_utf8_lossy(&payload[f1..s1]).into_owned(),
    })
}

// ---------------------------------------------------------------- calendar ---

/// Howard Hinnant's `civil_from_days`: days since 1970-01-01 -> (year, month, day).
pub fn civil_from_days(z: i64) -> (i32, u32, u32) {
    let z = z + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y } as i32, m, d)
}

fn split_ts(ts_ns: u64) -> (i64, u32, u32, u32, u32, u32) {
    let secs = (ts_ns / 1_000_000_000) as i64;
    let days = secs.div_euclid(86_400);
    let sod = secs.rem_euclid(86_400) as u32;
    let (y, mo, d) = civil_from_days(days);
    (y as i64, mo, d, sod / 3600, (sod / 60) % 60, sod % 60)
}

/// `YYYYMMDD-HHMMSS` in the caller's local offset, used for export file names.
pub fn format_local_compact(ts_ns: u64, tz_offset_min: i32) -> String {
    let local_secs = (ts_ns / 1_000_000_000) as i64 + tz_offset_min as i64 * 60;
    let days = local_secs.div_euclid(86_400);
    let sod = local_secs.rem_euclid(86_400) as u32;
    let (y, mo, d) = civil_from_days(days);
    format!(
        "{:04}{:02}{:02}-{:02}{:02}{:02}",
        y,
        mo,
        d,
        sod / 3600,
        (sod / 60) % 60,
        sod % 60
    )
}

/// `2026-11-25T12:34:56.789Z`
pub fn format_iso(ts_ns: u64) -> String {
    let (y, mo, d, h, mi, s) = split_ts(ts_ns);
    let ms = ((ts_ns / 1_000_000) % 1000) as u32;
    format!(
        "{:04}-{:02}-{:02}T{:02}:{:02}:{:02}.{:03}Z",
        y, mo, d, h, mi, s, ms
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::record::{Phase, Record};

    #[test]
    fn round_trip() {
        let mut rec = Record::new_event(
            "screen.open",
            Phase::Start,
            "进入主界面",
            r#"{"from":"home"}"#,
        );
        rec.seq = 7;
        rec.ts_ns = 1_700_000_000_123_456_789;
        rec.thread_id = 3;
        rec.line = 42;
        rec.file = "Main.kt".into();
        rec.session = "s-test-1".into();
        rec.duration_ns = 9;

        let mut buf = Vec::new();
        encode(&rec, &mut buf);
        assert_eq!(
            buf.len(),
            HEADER_LEN
                + LEN_PREFIX
                + rec.action.len()
                + rec.message.len()
                + rec.file.len()
                + rec.session.len()
                + rec.fields.len()
        );
        let h = parse_header(&buf[..HEADER_LEN]).unwrap();
        assert_eq!(h.version, VERSION);
        let decoded = decode(&buf[..HEADER_LEN], &buf[HEADER_LEN..]).unwrap();
        assert_eq!(decoded.action, "screen.open");
        assert_eq!(decoded.message, "进入主界面");
        assert_eq!(decoded.fields, r#"{"from":"home"}"#);
        assert_eq!(decoded.session, "s-test-1");
        assert_eq!(decoded.seq, 7);
        assert_eq!(h.payload_len as usize, buf.len() - HEADER_LEN);
    }

    #[test]
    fn crc_catches_corruption() {
        let rec = Record::new_event("a.b", Phase::Info, "hello", "{}");
        let mut buf = Vec::new();
        encode(&rec, &mut buf);
        let last = buf.len() - 1;
        buf[last] ^= 0xFF;
        assert!(decode(&buf[..HEADER_LEN], &buf[HEADER_LEN..]).is_none());
    }

    #[test]
    fn iso_format() {
        assert_eq!(format_iso(0), "1970-01-01T00:00:00.000Z");
        assert_eq!(
            format_iso(1_700_000_000_123_000_000),
            "2023-11-14T22:13:20.123Z"
        );
    }
    #[test]
    fn legacy_v1_frame_still_decodes() {
        let mut rec = Record::new_event("old.event", Phase::Info, "legacy", r#"{"v":1}"#);
        rec.seq = 9;
        rec.ts_ns = 1;
        let mut buf = Vec::new();
        encode(&rec, &mut buf);
        buf[4] = LEGACY_VERSION;
        // A v1 frame had an empty reserved field; the encoder already wrote
        // session_len = 0 for an empty session, so only the version changes.
        // The CRC covers the version byte, so recompute it for the v1 header.
        let mut crc = crc32_update(0xFFFF_FFFF, &buf[..52]);
        crc = crc32_update(crc, &buf[HEADER_LEN..]);
        buf[52..56].copy_from_slice(&(crc ^ 0xFFFF_FFFF).to_le_bytes());
        let h = parse_header(&buf[..HEADER_LEN]).unwrap();
        assert_eq!(h.version, LEGACY_VERSION);
        let decoded = decode(&buf[..HEADER_LEN], &buf[HEADER_LEN..]).unwrap();
        assert_eq!(decoded.action, "old.event");
        assert_eq!(decoded.session, "");
        assert_eq!(decoded.fields, r#"{"v":1}"#);
    }
}
