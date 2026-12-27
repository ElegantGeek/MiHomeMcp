//! JSON Lines exporter: one UTF-8 JSON object per line.
//! JSONL is the only external format; every binding writes the same bytes.

use std::fs::File;
use std::io::{self, BufWriter, Write};
use std::path::Path;

use eglc_query::{Matcher, Order, Query, MAX_PAGE_LIMIT};
use eglc_storage::reader::visit;
use eglc_storage::{record_json, Record};

/// Streams matches into `out_path` as JSONL. Returns the number of records.
/// The file is created/truncated; parent directories must already exist.
pub fn export(dir: &Path, q: &Query, out_path: &Path) -> io::Result<u64> {
    let file = File::create(out_path)?;
    stream(dir, q, file)
}

/// Like `export`, but claims `out_path` atomically: an existing file yields
/// `ErrorKind::AlreadyExists` instead of being truncated, so same-second
/// callers racing for a name never overwrite each other.
pub fn export_new(dir: &Path, q: &Query, out_path: &Path) -> io::Result<u64> {
    let file = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(out_path)?;
    stream(dir, q, file)
}

fn write_line<W: Write>(w: &mut W, rec: &Record) -> io::Result<()> {
    let mut line = String::with_capacity(200);
    record_json(&mut line, rec);
    writeln!(w, "{}", line)
}

fn stream(dir: &Path, q: &Query, file: File) -> io::Result<u64> {
    let mut w = BufWriter::with_capacity(64 * 1024, file);
    match q.order {
        Order::OldestFirst => {
            let matcher = Matcher::new(q);
            let mut count: u64 = 0;
            let mut write_err: Option<io::Error> = None;

            visit(dir, None, |rec, _, _| {
                if !matcher.matches(rec) {
                    return true;
                }
                if let Err(e) = write_line(&mut w, rec) {
                    write_err = Some(e);
                    return false;
                }
                count += 1;
                true
            })?;

            if let Some(e) = write_err {
                return Err(e);
            }
            w.flush()?;
            Ok(count)
        }
        Order::NewestFirst => {
            let mut page_q = q.clone();
            page_q.order = Order::NewestFirst;
            page_q.cursor = None;
            page_q.limit = MAX_PAGE_LIMIT;
            let mut count: u64 = 0;
            loop {
                let page = eglc_query::query(dir, &page_q)?;
                for rec in &page.items {
                    write_line(&mut w, rec)?;
                    count += 1;
                }
                if !page.has_more {
                    break;
                }
                match page.next_cursor {
                    Some(cursor) => page_q.cursor = Some(cursor),
                    None => break,
                }
            }
            w.flush()?;
            Ok(count)
        }
    }
}
