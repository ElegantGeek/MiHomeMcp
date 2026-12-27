//! Binary frame format (LGC1 v2) and CRC32 helpers.
//!
//! Frame layout (all integers little-endian):
//!
//! ```text
//! off  size  field
//!   0     4  magic "LGC1"
//!   4     1  format version (2; version 1 is still readable)
//!   5     1  reserved (0)
//!   6     1  level   (0..5)
//!   7     1  reserved (0)
//!   8     8  seq
//!  16     8  timestamp, unix nanoseconds
//!  24     8  thread id (core-local, stable for process lifetime)
//!  32     4  source line
//!  36     4  fields length
//!  40     8  reserved (0)
//!  48     4  payload length (includes the 8-byte string-length prefix)
//!  52     4  crc32 over header[0..52] then payload
//!  56     n  payload:
//!            u16 target_len, u16 message_len, u16 file_len, u16 reserved
//!            target bytes, message bytes, file bytes, fields bytes
//! ```
//!
//! A reader that hits a magic/version/CRC mismatch stops at that offset: that is
//! exactly the "process was killed mid-write" case, and everything before it stays valid.

use crate::model::{Level, Record};

pub const MAGIC: [u8; 4] = *b"LGC1";
pub const VERSION: u8 = 2;
/// Version 1 remains readable; its fourth payload `u16` was reserved.
pub const LEGACY_VERSION: u8 = 1;
pub const HEADER_LEN: usize = 56;
pub const LEN_PREFIX: usize = 8;
/// Guard rail: a single record larger than this is treated as corruption.
pub const MAX_PAYLOAD: u32 = 4 * 1024 * 1024;

/// Reject records that the frame cannot represent instead of writing a frame
/// that the reader will later stop at as corruption. Strings are length-prefixed
/// with `u16`; the whole payload is guarded by [`MAX_PAYLOAD`].
pub fn validate_record(rec: &Record) -> std::io::Result<()> {
    if rec.target.len() > u16::MAX as usize {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            format!("target too long: {} bytes (max 65535)", rec.target.len()),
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
    let payload = LEN_PREFIX
        .checked_add(rec.target.len())
        .and_then(|n| n.checked_add(rec.message.len()))
        .and_then(|n| n.checked_add(rec.file.len()))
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
    pub level: Level,
    pub seq: u64,
    pub ts_ns: u64,
    pub thread_id: u64,
    pub line: u32,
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
    let target_len = rec.target.len().min(u16::MAX as usize) as u16;
    let message_len = rec.message.len().min(u16::MAX as usize) as u16;
    let file_len = rec.file.len().min(u16::MAX as usize) as u16;
    put_u16(out, target_len);
    put_u16(out, message_len);
    put_u16(out, file_len);
    put_u16(out, 0);
    out.extend_from_slice(rec.target.as_bytes());
    out.extend_from_slice(rec.message.as_bytes());
    out.extend_from_slice(rec.file.as_bytes());
    out.extend_from_slice(rec.fields.as_bytes());
    let payload_len = (out.len() - payload_start) as u32;

    let mut header = [0u8; HEADER_LEN];
    header[0..4].copy_from_slice(&MAGIC);
    header[4] = VERSION;
    header[6] = rec.level as u8;
    header[8..16].copy_from_slice(&rec.seq.to_le_bytes());
    header[16..24].copy_from_slice(&rec.ts_ns.to_le_bytes());
    header[24..32].copy_from_slice(&rec.thread_id.to_le_bytes());
    header[32..36].copy_from_slice(&rec.line.to_le_bytes());
    header[36..40].copy_from_slice(&(rec.fields.len() as u32).to_le_bytes());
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
    let payload_len = read_u32(h, 48);
    if payload_len < LEN_PREFIX as u32 || payload_len > MAX_PAYLOAD {
        return None;
    }
    Some(Header {
        version,
        level: Level::from_u8(h[6]),
        seq: read_u64(h, 8),
        ts_ns: read_u64(h, 16),
        thread_id: read_u64(h, 24),
        line: read_u32(h, 32),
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

    let target_len = read_u16(payload, 0) as usize;
    let message_len = read_u16(payload, 2) as usize;
    let file_len = read_u16(payload, 4) as usize;
    // v2 kept a fourth u16 after the file name; it is ignored by the log model.
    let extra_len = if h.version >= VERSION {
        read_u16(payload, 6) as usize
    } else {
        0
    };
    let body = payload.len().saturating_sub(LEN_PREFIX);
    if target_len + message_len + file_len + extra_len > body {
        return None;
    }
    let t0 = LEN_PREFIX;
    let t1 = t0 + target_len;
    let m1 = t1 + message_len;
    let f1 = m1 + file_len;
    let e1 = f1 + extra_len;
    let fields_len = read_u32(header_bytes, 36) as usize;
    let f_end = e1 + fields_len.min(payload.len().saturating_sub(e1));

    Some(Record {
        seq: h.seq,
        ts_ns: h.ts_ns,
        level: h.level,
        target: String::from_utf8_lossy(&payload[t0..t1]).into_owned(),
        message: String::from_utf8_lossy(&payload[t1..m1]).into_owned(),
        file: String::from_utf8_lossy(&payload[m1..f1]).into_owned(),
        fields: String::from_utf8_lossy(&payload[e1..f_end]).into_owned(),
        line: h.line,
        thread_id: h.thread_id,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn round_trip() {
        let mut rec = Record::new(
            Level::Info,
            "screen.open",
            "进入主界面",
            r#"{"from":"home"}"#,
        );
        rec.seq = 7;
        rec.ts_ns = 1_700_000_000_123_456_789;
        rec.thread_id = 3;
        rec.line = 42;
        rec.file = "Main.kt".into();

        let mut buf = Vec::new();
        encode(&rec, &mut buf);
        assert_eq!(
            buf.len(),
            HEADER_LEN
                + LEN_PREFIX
                + rec.target.len()
                + rec.message.len()
                + rec.file.len()
                + rec.fields.len()
        );
        let h = parse_header(&buf[..HEADER_LEN]).unwrap();
        assert_eq!(h.version, VERSION);
        let decoded = decode(&buf[..HEADER_LEN], &buf[HEADER_LEN..]).unwrap();
        assert_eq!(decoded.target, "screen.open");
        assert_eq!(decoded.message, "进入主界面");
        assert_eq!(decoded.fields, r#"{"from":"home"}"#);
        assert_eq!(decoded.level, Level::Info);
        assert_eq!(decoded.seq, 7);
        assert_eq!(h.payload_len as usize, buf.len() - HEADER_LEN);
    }

    #[test]
    fn crc_catches_corruption() {
        let rec = Record::new(Level::Info, "a.b", "hello", "{}");
        let mut buf = Vec::new();
        encode(&rec, &mut buf);
        let last = buf.len() - 1;
        buf[last] ^= 0xFF;
        assert!(decode(&buf[..HEADER_LEN], &buf[HEADER_LEN..]).is_none());
    }

    #[test]
    fn legacy_v1_frame_still_decodes() {
        let mut rec = Record::new(Level::Info, "old.target", "legacy", r#"{"v":1}"#);
        rec.seq = 9;
        rec.ts_ns = 1;
        let mut buf = Vec::new();
        encode(&rec, &mut buf);
        buf[4] = LEGACY_VERSION;
        // The CRC covers the version byte, so recompute it for the v1 header.
        let mut crc = crc32_update(0xFFFF_FFFF, &buf[..52]);
        crc = crc32_update(crc, &buf[HEADER_LEN..]);
        buf[52..56].copy_from_slice(&(crc ^ 0xFFFF_FFFF).to_le_bytes());
        let h = parse_header(&buf[..HEADER_LEN]).unwrap();
        assert_eq!(h.version, LEGACY_VERSION);
        let decoded = decode(&buf[..HEADER_LEN], &buf[HEADER_LEN..]).unwrap();
        assert_eq!(decoded.target, "old.target");
        assert_eq!(decoded.fields, r#"{"v":1}"#);
    }

    #[test]
    fn legacy_v2_frame_with_session_bytes_still_decodes() {
        let target = b"old.target";
        let message = b"legacy session";
        let file = b"old.rs";
        let session = b"s-123";
        let fields = br#"{"v":2}"#;
        let mut payload = Vec::new();
        payload.extend_from_slice(&(target.len() as u16).to_le_bytes());
        payload.extend_from_slice(&(message.len() as u16).to_le_bytes());
        payload.extend_from_slice(&(file.len() as u16).to_le_bytes());
        payload.extend_from_slice(&(session.len() as u16).to_le_bytes());
        payload.extend_from_slice(target);
        payload.extend_from_slice(message);
        payload.extend_from_slice(file);
        payload.extend_from_slice(session);
        payload.extend_from_slice(fields);

        let mut header = [0u8; HEADER_LEN];
        header[0..4].copy_from_slice(&MAGIC);
        header[4] = VERSION;
        header[5] = 1; // legacy kind byte (ignored)
        header[6] = Level::Warn as u8;
        header[7] = 3; // legacy phase byte (ignored)
        header[8..16].copy_from_slice(&11u64.to_le_bytes());
        header[16..24].copy_from_slice(&22u64.to_le_bytes());
        header[24..32].copy_from_slice(&33u64.to_le_bytes());
        header[32..36].copy_from_slice(&44u32.to_le_bytes());
        header[36..40].copy_from_slice(&(fields.len() as u32).to_le_bytes());
        header[48..52].copy_from_slice(&(payload.len() as u32).to_le_bytes());
        let mut crc = crc32_update(0xFFFF_FFFF, &header[0..52]);
        crc = crc32_update(crc, &payload);
        header[52..56].copy_from_slice(&(crc ^ 0xFFFF_FFFF).to_le_bytes());

        let decoded = decode(&header, &payload).expect("legacy v2 frame must decode");
        assert_eq!(decoded.target, "old.target");
        assert_eq!(decoded.message, "legacy session");
        assert_eq!(decoded.file, "old.rs");
        assert_eq!(decoded.fields, r#"{"v":2}"#);
        assert_eq!(decoded.level, Level::Warn);
        assert_eq!(decoded.seq, 11);
        assert_eq!(decoded.thread_id, 33);
        assert_eq!(decoded.line, 44);
    }
}
