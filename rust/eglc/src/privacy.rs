//! Privacy helpers for host field objects.
//!
//! GestureEVO restricts diagnostic metadata with a closed allowlist instead of
//! trying to redact arbitrary user data after the fact. EGLC keeps the same
//! model: the host names the fields it is willing to persist, and this helper
//! drops everything else while preserving valid JSON.

use crate::json::{escape_into, object_entries};

/// Keeps only top-level fields whose keys appear in `allowed`.
///
/// Values are copied as valid raw JSON, so nested objects/arrays survive.
/// Invalid input and duplicate keys collapse to `{}` / first occurrence. This
/// is a whitelist, not a redactor: an allowed key is assumed safe by the host.
pub fn filter_fields(fields: &str, allowed: &[&str]) -> String {
    let trimmed = fields.trim();
    let entries = match object_entries(trimmed) {
        Some(entries) => entries,
        None => return "{}".to_string(),
    };
    let mut out = String::from("{");
    let mut first = true;
    let mut seen: Vec<&str> = Vec::new();
    for (key, range) in &entries {
        if !allowed.contains(&key.as_str()) || seen.contains(&key.as_str()) {
            continue;
        }
        seen.push(key.as_str());
        if !first {
            out.push(',');
        }
        first = false;
        out.push('"');
        escape_into(&mut out, key);
        out.push_str("\":");
        out.push_str(&trimmed[range.clone()]);
    }
    out.push('}');
    out
}

#[cfg(test)]
mod tests {
    use super::filter_fields;

    #[test]
    fn keeps_only_allowed_top_level_keys() {
        let input = r#"{"token":"abc","count":3,"nested":{"x":1},"ok":true}"#;
        assert_eq!(
            filter_fields(input, &["count", "nested", "ok"]),
            r#"{"count":3,"nested":{"x":1},"ok":true}"#
        );
        assert_eq!(filter_fields(input, &["missing"]), "{}");
    }

    #[test]
    fn invalid_or_duplicate_input_is_safe() {
        assert_eq!(filter_fields("{oops", &["token"]), "{}");
        assert_eq!(
            filter_fields(r#"{"count":1,"count":2}"#, &["count"]),
            r#"{"count":1}"#
        );
    }

    #[test]
    fn decoded_keys_match_escaped_keys() {
        assert_eq!(
            filter_fields(r#"{"\u0063ount":7}"#, &["count"]),
            r#"{"count":7}"#
        );
    }

    #[test]
    fn unicode_keys_and_values_survive() {
        assert_eq!(
            filter_fields(r#"{"文本":"中文","other":"x"}"#, &["文本"]),
            r#"{"文本":"中文"}"#
        );
    }

    #[test]
    fn surrogate_pair_escaped_keys_are_decoded() {
        assert_eq!(
            filter_fields(r#"{"\ud83d\ude00":"ok","count":3}"#, &["😀", "count"]),
            r#"{"😀":"ok","count":3}"#
        );
        assert_eq!(
            filter_fields(r#"{"\ud83d\ude00":"ok","count":3}"#, &["count"]),
            r#"{"count":3}"#
        );
    }

    #[test]
    fn lone_surrogate_keys_remain_rejected() {
        assert_eq!(
            filter_fields(r#"{"\ud83d":"ok","count":3}"#, &["😀", "count"]),
            "{}"
        );
        assert_eq!(
            filter_fields(r#"{"\ude00":"ok","count":3}"#, &["😀", "count"]),
            "{}"
        );
    }
}
