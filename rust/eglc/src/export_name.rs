//! Canonical JSONL export file names for every EGLC binding.
//!
//! Format: `<host>-<YYYYMMDD>-<HHMMSS>.jsonl` in the host app's configured
//! local timezone. Host project names are reduced to a filesystem-safe stem; the
//! log content remains UTF-8 JSONL and is unaffected.

/// Builds the canonical export file name.
///
/// `tz_offset_min` is the local UTC offset used by the host app (480 for UTC+8).
/// The timestamp comes from `ts_ns`, so every binding can produce the same name.
pub fn export_file_name(host: &str, ts_ns: u64, tz_offset_min: i32) -> String {
    let stem = sanitize_project(host);
    let stamp = crate::format::format_local_compact(ts_ns, tz_offset_min);
    format!("{}-{}.jsonl", stem, stamp)
}

/// Keeps letters, digits, `-`, `_`; turns everything else into a separator.
/// The result is never empty and is capped at 48 characters.
pub fn sanitize_project(host: &str) -> String {
    let mut out = String::with_capacity(host.len());
    let mut last_sep = false;
    for c in host.trim().chars() {
        let keep = c.is_alphanumeric() || c == '-' || c == '_';
        if keep {
            out.push(c);
            last_sep = false;
        } else if !last_sep && !out.is_empty() {
            out.push('-');
            last_sep = true;
        }
    }
    let trimmed = out.trim_matches('-');
    let capped: String = trimmed.chars().take(48).collect();
    let final_trim = capped.trim_end_matches('-');
    if final_trim.is_empty() {
        "app".to_string()
    } else {
        final_trim.to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn canonical_name_utc() {
        assert_eq!(
            export_file_name("MyApp", 1_700_000_000_123_000_000, 0),
            "MyApp-20231114-221320.jsonl"
        );
    }

    #[test]
    fn canonical_name_local_offset() {
        assert_eq!(
            export_file_name("MyApp", 1_700_000_000_123_000_000, 480),
            "MyApp-20231115-061320.jsonl"
        );
    }

    #[test]
    fn host_is_sanitized() {
        assert_eq!(sanitize_project("My App/v2"), "My-App-v2");
        assert_eq!(sanitize_project("  MyApp  "), "MyApp");
        assert_eq!(sanitize_project("***"), "app");
        assert_eq!(sanitize_project("日志 核心"), "日志-核心");
    }
}
