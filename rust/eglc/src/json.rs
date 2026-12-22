//! Minimal JSON string escaping and object validation so the core needs no
//! serde dependency.

pub fn escape_into(out: &mut String, s: &str) {
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{08}' => out.push_str("\\b"),
            '\u{0c}' => out.push_str("\\f"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
}

struct Parser<'a> {
    b: &'a [u8],
    i: usize,
}

impl<'a> Parser<'a> {
    fn ws(&mut self) {
        while let Some(&c) = self.b.get(self.i) {
            if matches!(c, b' ' | b'\n' | b'\r' | b'\t') {
                self.i += 1;
            } else {
                break;
            }
        }
    }

    fn string(&mut self) -> bool {
        if self.b.get(self.i) != Some(&b'"') {
            return false;
        }
        self.i += 1;
        while let Some(&c) = self.b.get(self.i) {
            match c {
                b'"' => {
                    self.i += 1;
                    return true;
                }
                b'\\' => {
                    self.i += 1;
                    match self.b.get(self.i) {
                        Some(b'"' | b'\\' | b'/' | b'b' | b'f' | b'n' | b'r' | b't') => {
                            self.i += 1;
                        }
                        Some(b'u') => {
                            self.i += 1;
                            for _ in 0..4 {
                                match self.b.get(self.i) {
                                    Some(c) if c.is_ascii_hexdigit() => self.i += 1,
                                    _ => return false,
                                }
                            }
                        }
                        _ => return false,
                    }
                }
                0x00..=0x1f => return false,
                _ => self.i += 1,
            }
        }
        false
    }

    fn number(&mut self) -> bool {
        if self.b.get(self.i) == Some(&b'-') {
            self.i += 1;
        }
        match self.b.get(self.i) {
            Some(b'0') => self.i += 1,
            Some(b'1'..=b'9') => {
                self.i += 1;
                while matches!(self.b.get(self.i), Some(b'0'..=b'9')) {
                    self.i += 1;
                }
            }
            _ => return false,
        }
        if self.b.get(self.i) == Some(&b'.') {
            self.i += 1;
            let start = self.i;
            while matches!(self.b.get(self.i), Some(b'0'..=b'9')) {
                self.i += 1;
            }
            if self.i == start {
                return false;
            }
        }
        if matches!(self.b.get(self.i), Some(b'e' | b'E')) {
            self.i += 1;
            if matches!(self.b.get(self.i), Some(b'+' | b'-')) {
                self.i += 1;
            }
            let start = self.i;
            while matches!(self.b.get(self.i), Some(b'0'..=b'9')) {
                self.i += 1;
            }
            if self.i == start {
                return false;
            }
        }
        true
    }

    fn value(&mut self, depth: u8) -> bool {
        if depth > 64 {
            return false;
        }
        match self.b.get(self.i) {
            Some(b'"') => self.string(),
            Some(b'{') => self.object(depth + 1),
            Some(b'[') => self.array(depth + 1),
            Some(b't') => self.literal(b"true"),
            Some(b'f') => self.literal(b"false"),
            Some(b'n') => self.literal(b"null"),
            Some(b'-' | b'0'..=b'9') => self.number(),
            _ => false,
        }
    }

    fn literal(&mut self, word: &[u8]) -> bool {
        if self.b.get(self.i..self.i + word.len()) == Some(word) {
            self.i += word.len();
            true
        } else {
            false
        }
    }

    fn array(&mut self, depth: u8) -> bool {
        if self.b.get(self.i) != Some(&b'[') {
            return false;
        }
        self.i += 1;
        self.ws();
        if self.b.get(self.i) == Some(&b']') {
            self.i += 1;
            return true;
        }
        loop {
            if !self.value(depth) {
                return false;
            }
            self.ws();
            match self.b.get(self.i) {
                Some(b',') => {
                    self.i += 1;
                    self.ws();
                    if self.b.get(self.i) == Some(&b']') {
                        return false;
                    }
                }
                Some(b']') => {
                    self.i += 1;
                    return true;
                }
                _ => return false,
            }
        }
    }

    fn object(&mut self, depth: u8) -> bool {
        if self.b.get(self.i) != Some(&b'{') {
            return false;
        }
        self.i += 1;
        self.ws();
        if self.b.get(self.i) == Some(&b'}') {
            self.i += 1;
            return true;
        }
        loop {
            if !self.string() {
                return false;
            }
            self.ws();
            if self.b.get(self.i) != Some(&b':') {
                return false;
            }
            self.i += 1;
            self.ws();
            if !self.value(depth) {
                return false;
            }
            self.ws();
            match self.b.get(self.i) {
                Some(b',') => {
                    self.i += 1;
                    self.ws();
                    if self.b.get(self.i) == Some(&b'}') {
                        return false;
                    }
                }
                Some(b'}') => {
                    self.i += 1;
                    return true;
                }
                _ => return false,
            }
        }
    }
}

/// Ranges of top-level object values plus their decoded keys. Used by the
/// privacy allowlist; `None` means the whole object is invalid.
pub(crate) fn object_entries(s: &str) -> Option<Vec<(String, std::ops::Range<usize>)>> {
    let s = s.trim();
    let mut p = Parser {
        b: s.as_bytes(),
        i: 0,
    };
    if p.b.get(p.i) != Some(&b'{') {
        return None;
    }
    p.i += 1;
    p.ws();
    let mut out = Vec::new();
    if p.b.get(p.i) == Some(&b'}') {
        p.i += 1;
        p.ws();
        return if p.i == p.b.len() { Some(out) } else { None };
    }
    loop {
        let key_start = p.i;
        if !p.string() {
            return None;
        }
        let key_end = p.i;
        let key = decode_string(&s.as_bytes()[key_start..key_end])?;
        p.ws();
        if p.b.get(p.i) != Some(&b':') {
            return None;
        }
        p.i += 1;
        p.ws();
        let value_start = p.i;
        if !p.value(1) {
            return None;
        }
        let value_end = p.i;
        out.push((key, value_start..value_end));
        p.ws();
        match p.b.get(p.i) {
            Some(b',') => {
                p.i += 1;
                p.ws();
                if p.b.get(p.i) == Some(&b'}') {
                    return None;
                }
            }
            Some(b'}') => {
                p.i += 1;
                p.ws();
                return if p.i == p.b.len() { Some(out) } else { None };
            }
            _ => return None,
        }
    }
}

fn decode_string(raw: &[u8]) -> Option<String> {
    if raw.first() != Some(&b'"') || raw.last() != Some(&b'"') || raw.len() < 2 {
        return None;
    }
    let text = std::str::from_utf8(&raw[1..raw.len() - 1]).ok()?;
    let bytes = text.as_bytes();
    let mut out = String::new();
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'\\' {
            match *bytes.get(i + 1)? {
                b'"' => out.push('"'),
                b'\\' => out.push('\\'),
                b'/' => out.push('/'),
                b'b' => out.push('\u{08}'),
                b'f' => out.push('\u{0c}'),
                b'n' => out.push('\n'),
                b'r' => out.push('\r'),
                b't' => out.push('\t'),
                b'u' => {
                    let hex = text.get(i + 2..i + 6)?;
                    let code = u16::from_str_radix(hex, 16).ok()?;
                    if (0xD800..=0xDBFF).contains(&code) {
                        let low_escape = text.get(i + 6..i + 12)?;
                        if !low_escape.starts_with("\\u") {
                            return None;
                        }
                        let low = u16::from_str_radix(&low_escape[2..], 16).ok()?;
                        if !(0xDC00..=0xDFFF).contains(&low) {
                            return None;
                        }
                        let combined =
                            0x10000 + (((code as u32) - 0xD800) << 10) + ((low as u32) - 0xDC00);
                        out.push(char::from_u32(combined)?);
                        i += 12;
                        continue;
                    }
                    if (0xDC00..=0xDFFF).contains(&code) {
                        return None;
                    }
                    out.push(char::from_u32(code as u32)?);
                    i += 6;
                    continue;
                }
                _ => return None,
            }
            i += 2;
        } else {
            let ch = text[i..].chars().next()?;
            out.push(ch);
            i += ch.len_utf8();
        }
    }
    Some(out)
}

/// Full object-level JSON syntax check. It rejects trailing commas, bad
/// numbers, unterminated strings and other grammar errors while allowing any
/// valid nested object/array value.
pub fn looks_like_object(s: &str) -> bool {
    let mut p = Parser {
        b: s.trim().as_bytes(),
        i: 0,
    };
    if !p.object(0) {
        return false;
    }
    p.ws();
    p.i == p.b.len()
}

/// Appends a validated JSON object as a compact single-line value: whitespace
/// outside strings is removed, while string contents (including escaped
/// newlines/quotes) are copied verbatim. Keeps JSONL one-record-per-line even
/// when the host passed pretty-printed fields.
pub fn push_object_single_line(out: &mut String, s: &str) {
    let mut in_string = false;
    let mut escaped = false;
    for c in s.chars() {
        if in_string {
            out.push(c);
            if escaped {
                escaped = false;
            } else if c == '\\' {
                escaped = true;
            } else if c == '"' {
                in_string = false;
            }
        } else {
            match c {
                '"' => {
                    in_string = true;
                    out.push(c);
                }
                ' ' | '\n' | '\r' | '\t' => {}
                _ => out.push(c),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::{looks_like_object, push_object_single_line};

    #[test]
    fn object_single_line_compacts_only_outside_strings() {
        let mut out = String::new();
        push_object_single_line(
            &mut out,
            " {\n  \"a\": \"line\\nkeep\",\n  \"b\": [1, 2]\n} ",
        );
        assert_eq!(out, r#"{"a":"line\nkeep","b":[1,2]}"#);
        assert!(!out.contains('\n'));
        assert!(looks_like_object(&out));
    }

    #[test]
    fn accepts_valid_objects() {
        assert!(looks_like_object("{}"));
        assert!(looks_like_object(
            r#"{"a":1,"b":[true,false,null,"x"],"c":{"d":-1.2e+3}}"#
        ));
        assert!(looks_like_object(" {\"escaped\":\"a\\\"b\\n\"} "));
    }

    #[test]
    fn rejects_invalid_objects() {
        assert!(!looks_like_object("{oops"));
        assert!(!looks_like_object(r#"{"a":1,}"#));
        assert!(!looks_like_object(r#"{"a" 1}"#));
        assert!(!looks_like_object(r#"{"a":01}"#));
        assert!(!looks_like_object(r#"{"a":"unterminated}"#));
        assert!(!looks_like_object(r#"{"a":"unterminated"#));
    }
}
