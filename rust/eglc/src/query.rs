//! Query filter and page encoding. The page is returned as JSON so every
//! platform binding can decode it with its own native JSON parser.

use std::path::Path;

use crate::format::format_iso;
use crate::index;
use crate::reader::{format_cursor, list_segments, read_block, visit, Stats};
use crate::record::{Kind, Level, Record};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum Order {
    /// Oldest first; cursor is a byte offset. Best for export and chronological views.
    #[default]
    OldestFirst,
    /// Newest first; cursor is `rev:<segment>#<frame offset>`. Best for a log viewer's first screen.
    NewestFirst,
}

#[derive(Clone, Debug)]
pub struct Query {
    /// `None` = both streams.
    pub kind: Option<Kind>,
    pub min_level: Option<Level>,
    pub max_level: Option<Level>,
    /// 0 = unbounded.
    pub from_ns: u64,
    /// 0 = unbounded.
    pub to_ns: u64,
    /// Case-sensitive prefix match on the action name (`screen.` catches the whole screen lifecycle).
    pub action_prefix: String,
    /// Case-insensitive substring over action, message, fields and file.
    pub keyword: String,
    /// Exact session correlation id. `None` = all sessions.
    pub session: Option<String>,
    pub cursor: Option<String>,
    pub limit: usize,
    /// Page direction. Default oldest-first.
    pub order: Order,
}

impl Default for Query {
    fn default() -> Self {
        Query {
            kind: None,
            min_level: None,
            max_level: None,
            from_ns: 0,
            to_ns: 0,
            action_prefix: String::new(),
            keyword: String::new(),
            session: None,
            cursor: None,
            limit: 200,
            order: Order::OldestFirst,
        }
    }
}

pub struct Page {
    pub items: Vec<Record>,
    pub next_cursor: Option<String>,
    pub has_more: bool,
}

impl Page {
    pub fn to_json(&self) -> String {
        let mut s = String::with_capacity(64 + self.items.len() * 160);
        s.push_str("{\"items\":[");
        for (i, r) in self.items.iter().enumerate() {
            if i > 0 {
                s.push(',');
            }
            record_json(&mut s, r);
        }
        s.push_str("],\"has_more\":");
        s.push_str(if self.has_more { "true" } else { "false" });
        s.push_str(",\"next_cursor\":");
        match &self.next_cursor {
            Some(c) => {
                s.push('"');
                crate::json::escape_into(&mut s, c);
                s.push('"');
            }
            None => s.push_str("null"),
        }
        s.push_str(",\"count\":");
        s.push_str(&self.items.len().to_string());
        s.push('}');
        s
    }

    /// The page as JSON Lines: one `Record::to_json_line()` per line, trailing
    /// newline included, same encoding as the JSONL export file.
    pub fn to_jsonl(&self) -> String {
        let mut s = String::with_capacity(self.items.len() * 192);
        for r in &self.items {
            record_json(&mut s, r);
            s.push('\n');
        }
        s
    }
}

pub(crate) fn record_json(s: &mut String, r: &Record) {
    s.push_str("{\"seq\":");
    s.push_str(&r.seq.to_string());
    s.push_str(",\"ts_ns\":");
    s.push_str(&r.ts_ns.to_string());
    s.push_str(",\"ts\":\"");
    s.push_str(&format_iso(r.ts_ns));
    s.push_str("\",\"kind\":\"");
    s.push_str(r.kind.as_str());
    s.push_str("\",\"level\":\"");
    s.push_str(r.level.as_str());
    s.push_str("\",\"phase\":\"");
    s.push_str(r.phase.as_str());
    s.push_str("\",\"action\":\"");
    crate::json::escape_into(s, &r.action);
    s.push_str("\",\"message\":\"");
    crate::json::escape_into(s, &r.message);
    s.push_str("\",\"fields\":");
    if crate::json::looks_like_object(&r.fields) {
        crate::json::push_object_single_line(s, &r.fields);
    } else {
        s.push_str("{\"_raw\":\"");
        crate::json::escape_into(s, &r.fields);
        s.push_str("\"}");
    }
    s.push_str(",\"session\":\"");
    crate::json::escape_into(s, &r.session);
    s.push_str("\",\"file\":\"");
    crate::json::escape_into(s, &r.file);
    s.push_str("\",\"line\":");
    s.push_str(&r.line.to_string());
    s.push_str(",\"thread\":");
    s.push_str(&r.thread_id.to_string());
    s.push_str(",\"duration_ns\":");
    s.push_str(&r.duration_ns.to_string());
    s.push('}');
}

fn contains_ci(hay: &str, needle: &str) -> bool {
    let h = hay.as_bytes();
    let n = needle.as_bytes();
    if n.is_empty() {
        return true;
    }
    if n.len() > h.len() {
        return false;
    }
    'outer: for i in 0..=(h.len() - n.len()) {
        for j in 0..n.len() {
            if h[i + j].to_ascii_lowercase() != n[j] {
                continue 'outer;
            }
        }
        return true;
    }
    false
}

pub(crate) struct Matcher<'a> {
    q: &'a Query,
    needle: String,
}

impl<'a> Matcher<'a> {
    pub(crate) fn new(q: &'a Query) -> Self {
        Matcher {
            q,
            needle: q.keyword.to_ascii_lowercase(),
        }
    }

    pub(crate) fn matches(&self, r: &Record) -> bool {
        if let Some(k) = self.q.kind {
            if r.kind != k {
                return false;
            }
        }
        if let Some(min) = self.q.min_level {
            if r.level < min {
                return false;
            }
        }
        if let Some(max) = self.q.max_level {
            if r.level > max {
                return false;
            }
        }
        if self.q.from_ns > 0 && r.ts_ns < self.q.from_ns {
            return false;
        }
        if self.q.to_ns > 0 && r.ts_ns > self.q.to_ns {
            return false;
        }
        if !self.q.action_prefix.is_empty() && !r.action.starts_with(&self.q.action_prefix) {
            return false;
        }
        if let Some(ref session) = self.q.session {
            if &r.session != session {
                return false;
            }
        }
        if self.needle.is_empty() {
            return true;
        }
        contains_ci(&r.action, &self.needle)
            || contains_ci(&r.message, &self.needle)
            || contains_ci(&r.fields, &self.needle)
            || contains_ci(&r.file, &self.needle)
    }
}

/// Hard cap on records decoded for one page. MCP `triage` scans up to 10000.
pub(crate) const MAX_PAGE_LIMIT: usize = 10_000;

pub fn query(dir: &Path, q: &Query) -> std::io::Result<Page> {
    match q.order {
        Order::OldestFirst => query_oldest(dir, q),
        Order::NewestFirst => query_newest(dir, q),
    }
}

fn query_oldest(dir: &Path, q: &Query) -> std::io::Result<Page> {
    let limit = q.limit.clamp(1, MAX_PAGE_LIMIT);
    let matcher = Matcher::new(q);
    let mut items: Vec<Record> = Vec::with_capacity(limit);
    let mut last_cursor: Option<String> = None;
    let mut has_more = false;

    visit(dir, q.cursor.as_deref(), |rec, segment, next_off| {
        if !matcher.matches(rec) {
            return true;
        }
        if items.len() < limit {
            items.push(rec.clone());
            last_cursor = Some(format_cursor(segment, next_off));
            true
        } else {
            has_more = true;
            false
        }
    })?;

    Ok(Page {
        items,
        next_cursor: last_cursor,
        has_more,
    })
}

enum RevBound {
    /// Current cursor: `rev:<segment name>#<frame start offset>`; only records
    /// strictly before this file position are returned on the next page.
    Position { segment: String, offset: u64 },
    /// Legacy `rev:<ts_ns>:<seq>` cursor from 0.15.0.
    Timestamp { ts_ns: u64, seq: u64 },
}

fn parse_rev_cursor(c: &str) -> Option<RevBound> {
    let rest = c.strip_prefix("rev:")?;
    if let Some((segment, offset)) = rest.rsplit_once('#') {
        if !segment.is_empty() {
            return Some(RevBound::Position {
                segment: segment.to_string(),
                offset: offset.parse().ok()?,
            });
        }
    }
    let (ts, seq) = rest.split_once(':')?;
    Some(RevBound::Timestamp {
        ts_ns: ts.parse().ok()?,
        seq: seq.parse().ok()?,
    })
}

struct Hit {
    record: Record,
    segment: String,
    offset: u64,
}

fn position_allows(segment: &str, offset: u64, bound: Option<&RevBound>) -> bool {
    match bound {
        None => true,
        Some(RevBound::Position {
            segment: bound_segment,
            offset: bound_offset,
        }) => {
            segment < bound_segment.as_str()
                || (segment == bound_segment.as_str() && offset < *bound_offset)
        }
        Some(RevBound::Timestamp { .. }) => true,
    }
}

fn cursor_allows(segment: &str, offset: u64, rec: &Record, bound: Option<&RevBound>) -> bool {
    position_allows(segment, offset, bound)
        && match bound {
            Some(RevBound::Timestamp { ts_ns, seq }) => {
                rec.ts_ns < *ts_ns || (rec.ts_ns == *ts_ns && rec.seq < *seq)
            }
            _ => true,
        }
}

/// Newest-first with the sparse index: walk blocks from the newest segment
/// backwards, and only decode the block(s) needed to fill one page. A missing
/// or corrupt index degrades to one block per segment, which is still correct.
///
/// Pagination is ordered strictly by append position (segment name + frame
/// offset), not by `(ts_ns, seq)`, so concurrent writers and caller-supplied
/// timestamps cannot make records disappear between pages.
fn query_newest(dir: &Path, q: &Query) -> std::io::Result<Page> {
    let limit = q.limit.clamp(1, MAX_PAGE_LIMIT);
    let matcher = Matcher::new(q);
    let bound = q.cursor.as_deref().and_then(parse_rev_cursor);
    let mut items: Vec<Hit> = Vec::with_capacity(limit + 1);

    'segments: for seg in list_segments(dir)?.iter().rev() {
        if let Some(RevBound::Position {
            segment: bound_segment,
            ..
        }) = bound.as_ref()
        {
            if seg.name.as_str() > bound_segment.as_str() {
                continue;
            }
        }
        let len = match std::fs::metadata(&seg.path) {
            Ok(m) if m.len() > 0 => m.len(),
            _ => continue,
        };
        let blocks = index::blocks(&seg.path, len);
        let before_segment = items.len();

        for (start, end) in blocks.iter().rev() {
            if let Some(RevBound::Position {
                segment: bound_segment,
                offset: bound_offset,
            }) = bound.as_ref()
            {
                if seg.name == *bound_segment && start >= bound_offset {
                    continue;
                }
            }
            let mut chunk = Vec::new();
            if read_block(seg, *start, *end, |rec, offset| {
                if matcher.matches(rec) && cursor_allows(&seg.name, offset, rec, bound.as_ref()) {
                    chunk.push(Hit {
                        record: rec.clone(),
                        segment: seg.name.clone(),
                        offset,
                    });
                }
                true
            })
            .is_err()
            {
                // A damaged index can point into the middle of a frame. Drop this
                // segment's partial result and rescan it linearly.
                items.truncate(before_segment);
                for hit in scan_segment(seg, len, &matcher, bound.as_ref())?
                    .into_iter()
                    .rev()
                {
                    items.push(hit);
                    if items.len() > limit {
                        break 'segments;
                    }
                }
                continue 'segments;
            }
            // read_block walks forward; the page needs newest first.
            for hit in chunk.into_iter().rev() {
                items.push(hit);
                if items.len() > limit {
                    break 'segments;
                }
            }
        }
    }

    let has_more = items.len() > limit;
    items.truncate(limit);
    let next_cursor = if has_more {
        items
            .last()
            .map(|hit| format!("rev:{}#{}", hit.segment, hit.offset))
    } else {
        None
    };
    let items = items.into_iter().map(|hit| hit.record).collect();
    Ok(Page {
        items,
        next_cursor,
        has_more,
    })
}

fn scan_segment(
    seg: &crate::reader::SegmentInfo,
    len: u64,
    matcher: &Matcher,
    bound: Option<&RevBound>,
) -> std::io::Result<Vec<Hit>> {
    let mut chunk = Vec::new();
    read_block(seg, 0, len, |rec, offset| {
        if matcher.matches(rec) && cursor_allows(&seg.name, offset, rec, bound) {
            chunk.push(Hit {
                record: rec.clone(),
                segment: seg.name.clone(),
                offset,
            });
        }
        true
    })?;
    Ok(chunk)
}

pub fn stats(dir: &Path, dropped: u64) -> std::io::Result<Stats> {
    crate::reader::collect_stats(dir, dropped)
}
