//! Notification policy for website notifications.
//!
//! Pure, zero-extra-crate helpers shared with the Kotlin fallback:
//! - `normalize_origin` — strict `http`/`https` origin keys (`scheme://host[:port]`)
//! - `sanitize_notification_text` — whitespace/control cleanup with UTF-8 safe truncation
//! - `notification_id_for` — deterministic, non-colliding Android notification IDs
//! - `prepare_notification_payload` — fail-closed payload validation
//!
//! Extra crates: none (everything is `std`).

use serde_json::{json, Value};

/// Reserved app notification ID range (`1..=1000`): download and keep-alive IDs live here.
/// Website notifications never map into it.
pub const MIN_NOTIFICATION_ID: i32 = 10_000;
pub const MAX_NOTIFICATION_ID: i32 = i32::MAX;

/// Maximum lengths for the sanitized fields.
pub const MAX_TITLE_CHARS: usize = 120;
pub const MAX_BODY_CHARS: usize = 500;
pub const MAX_TAG_CHARS: usize = 80;

/// Strip `user:pass@` from an authority (the last `@` wins, as in RFC 3986).
fn strip_userinfo(authority: &str) -> &str {
    match authority.rfind('@') {
        Some(i) => &authority[i + 1..],
        None => authority,
    }
}

/// Validate a bracketed IPv6 literal (without the brackets).
fn is_valid_ipv6(inner: &str) -> bool {
    if inner.is_empty() {
        return false;
    }
    // Reject embedded IPv4 with invalid octets by checking the dotted part.
    let mut has_double_colon = false;
    let mut groups = 0usize;
    let mut seen_dot = false;
    if !inner
        .chars()
        .all(|c| c.is_ascii_hexdigit() || c == ':' || c == '.')
    {
        return false;
    }
    if inner.contains(":::") {
        return false;
    }
    if inner.starts_with(':') && !inner.starts_with("::") {
        return false;
    }
    if inner.ends_with(':') && !inner.ends_with("::") {
        return false;
    }
    for part in inner.split(':') {
        if part.is_empty() {
            if has_double_colon {
                continue;
            }
            has_double_colon = true;
            continue;
        }
        if part.contains('.') {
            if seen_dot {
                return false;
            }
            seen_dot = true;
            let octets: Vec<&str> = part.split('.').collect();
            if octets.len() != 4 {
                return false;
            }
            for o in octets {
                if o.is_empty() || o.len() > 3 {
                    return false;
                }
                if !o.bytes().all(|b| b.is_ascii_digit()) {
                    return false;
                }
                if o.parse::<u16>().map(|n| n > 255).unwrap_or(true) {
                    return false;
                }
            }
            groups += 2; // IPv4 tail counts as two 16-bit groups
            continue;
        }
        if part.len() > 4 || !part.bytes().all(|b| b.is_ascii_hexdigit()) {
            return false;
        }
        groups += 1;
    }
    if has_double_colon {
        groups <= 7
    } else {
        groups == 8
    }
}

/// Validate a DNS hostname label sequence (ASCII only, no spaces, underscores).
fn is_valid_hostname(host: &str) -> bool {
    if host.is_empty() || host.len() > 253 || host.starts_with('.') || host.ends_with('.') {
        return false;
    }
    if host.starts_with('-') || host.ends_with('-') {
        return false;
    }
    if !host
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'.')
    {
        return false;
    }
    host.split('.').all(|label| {
        !label.is_empty() && label.len() <= 63 && !label.starts_with('-') && !label.ends_with('-')
    })
}

/// Parse a host + optional port from an authority that has already had userinfo
/// stripped. Returns `(host_part_for_origin, port)`.
///
/// `host_part_for_origin` is lowercased and keeps IPv6 brackets. The port is
/// `None` when absent or equal to the scheme's default port.
fn parse_authority(authority: &str, scheme: &str) -> Option<(String, Option<u16>)> {
    if authority.is_empty() {
        return None;
    }
    let default_port = if scheme == "https" { 443 } else { 80 };

    let (host, port) = if let Some(after) = authority.strip_prefix('[') {
        let close = after.find(']')?;
        let inner = &after[..close];
        if !is_valid_ipv6(inner) {
            return None;
        }
        let tail = &after[close + 1..];
        let port = if tail.is_empty() {
            None
        } else {
            let p = tail.strip_prefix(':')?;
            if p.is_empty() || !p.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            let n = p.parse::<u32>().ok()?;
            if n == 0 || n > 65535 {
                return None;
            }
            Some(n as u16)
        };
        (format!("[{}]", inner.to_ascii_lowercase()), port)
    } else {
        let (h, p) = match authority.find(':') {
            None => (authority, None),
            Some(i) => {
                let p = &authority[i + 1..];
                if p.is_empty() || p.contains(':') || !p.bytes().all(|b| b.is_ascii_digit()) {
                    return None;
                }
                (&authority[..i], Some(p))
            }
        };
        let lower = h.to_ascii_lowercase();
        if !is_valid_hostname(&lower) {
            return None;
        }
        let port = match p {
            None => None,
            Some(ps) => {
                let n = ps.parse::<u32>().ok()?;
                if n == 0 || n > 65535 {
                    return None;
                }
                Some(n as u16)
            }
        };
        (lower, port)
    };

    if host.is_empty() {
        return None;
    }
    let port = match port {
        Some(p) if p == default_port => None,
        other => other,
    };
    Some((host, port))
}

/// Normalize an `http(s)` URL to its origin: `scheme://host[:port]`.
///
/// - Only `http://` and `https://` are accepted (case-insensitive scheme).
/// - Output lowercases the scheme and host.
/// - Userinfo, path, query and fragment are stripped.
/// - Default ports (`:80` for http, `:443` for https) are omitted; custom ports kept.
/// - DNS names, IPv4 and bracketed IPv6 (`[::1]:8080`) are supported.
/// - Everything else (`about:blank`, `data:`, `blob:`, `file:`, `javascript:`,
///   empty or malformed) returns `None`.
pub fn normalize_origin(url: &str) -> Option<String> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return None;
    }
    let i = trimmed.find("://")?;
    let s = &trimmed[..i];
    if !s.eq_ignore_ascii_case("http") && !s.eq_ignore_ascii_case("https") {
        return None;
    }
    let scheme = s.to_ascii_lowercase();
    let rest = &trimmed[i + 3..];
    // Authority ends at the first / ? or #.
    let end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..end];
    let authority = strip_userinfo(authority);
    // Reject whitespace/control characters inside the authority.
    if authority
        .chars()
        .any(|c| c.is_whitespace() || c.is_control())
    {
        return None;
    }
    let (host, port) = parse_authority(authority, &scheme)?;
    Some(match port {
        Some(p) => format!("{scheme}://{host}:{p}"),
        None => format!("{scheme}://{host}"),
    })
}

/// Clean notification text: `\r`, `\n`, `\t` become single spaces; ASCII control
/// characters are stripped; the result is trimmed and safely truncated to at most
/// `max_chars` Unicode scalar values (never splitting a codepoint).
pub fn sanitize_notification_text(text: &str, max_chars: usize) -> String {
    let mut cleaned = String::with_capacity(text.len());
    for c in text.chars() {
        let cp = c as u32;
        if (0x00..=0x1F).contains(&cp) || cp == 0x7F {
            // Whitespace control chars collapse to a space; other controls vanish.
            if matches!(c, '\r' | '\n' | '\t') {
                cleaned.push(' ');
            }
        } else {
            cleaned.push(c);
        }
    }
    let trimmed = cleaned.trim();
    let truncated: String = trimmed.chars().take(max_chars).collect();
    truncated.trim_end().to_string()
}

/// Stable FNV-1a 64-bit hash.
fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for b in bytes {
        hash ^= u64::from(*b);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// Map a 64-bit hash into `10_000..=i32::MAX`.
fn map_to_web_id(hash: u64) -> i32 {
    let span = (i64::from(MAX_NOTIFICATION_ID) - i64::from(MIN_NOTIFICATION_ID) + 1) as u64;
    let offset = hash % span;
    (i64::from(MIN_NOTIFICATION_ID) + offset as i64) as i32
}

/// Deterministic positive notification ID.
///
/// - A non-empty `tag` hashes `origin + "\0" + tag` (FNV-1a) and maps the result
///   into `10_000..=i32::MAX`, so the same origin+tag replaces in place and
///   other origins differ.
/// - No/empty tag maps `fallback_seq` into the same non-colliding range.
pub fn notification_id_for(origin: &str, tag: Option<&str>, fallback_seq: u64) -> i32 {
    match tag {
        Some(t) if !t.is_empty() => {
            let mut key = Vec::with_capacity(origin.len() + 1 + t.len());
            key.extend_from_slice(origin.as_bytes());
            key.push(0);
            key.extend_from_slice(t.as_bytes());
            map_to_web_id(fnv1a64(&key))
        }
        _ => {
            let span = (i64::from(MAX_NOTIFICATION_ID) - i64::from(MIN_NOTIFICATION_ID) + 1) as u64;
            let offset = fallback_seq % span;
            (i64::from(MIN_NOTIFICATION_ID) + offset as i64) as i32
        }
    }
}

/// Validated, sanitized notification fields.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PreparedNotification {
    pub notif_id: i32,
    pub origin: String,
    pub title: String,
    pub body: String,
    pub tag: String,
}

impl PreparedNotification {
    /// Canonical JSON with keys `notifId`, `origin`, `title`, `body`, `tag`.
    pub fn to_json(&self) -> Value {
        json!({
            "notifId": self.notif_id,
            "origin": self.origin,
            "title": self.title,
            "body": self.body,
            "tag": self.tag,
        })
    }
}

/// Validate and sanitize a notification request (fail closed).
///
/// Rejects unless `permission_state == "granted"`, the origin is valid, and the
/// title is non-empty after sanitization. `body` may be empty. `tag` is
/// sanitized and capped at 80 chars (empty when absent/blank).
pub fn prepare_notification_payload(
    origin: &str,
    permission_state: &str,
    title: &str,
    body: &str,
    tag: Option<&str>,
    fallback_seq: u64,
) -> Result<PreparedNotification, String> {
    if permission_state != "granted" {
        return Err("not granted".to_string());
    }
    let Some(normalized) = normalize_origin(origin) else {
        return Err("invalid origin".to_string());
    };
    let clean_title = sanitize_notification_text(title, MAX_TITLE_CHARS);
    if clean_title.is_empty() {
        return Err("empty title".to_string());
    }
    let clean_body = sanitize_notification_text(body, MAX_BODY_CHARS);
    let clean_tag = tag
        .map(|t| sanitize_notification_text(t, MAX_TAG_CHARS))
        .unwrap_or_default();
    let tag_opt = if clean_tag.is_empty() {
        None
    } else {
        Some(clean_tag.as_str())
    };
    let notif_id = notification_id_for(&normalized, tag_opt, fallback_seq);
    Ok(PreparedNotification {
        notif_id,
        origin: normalized,
        title: clean_title,
        body: clean_body,
        tag: clean_tag,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_origin_basic_cases() {
        assert_eq!(
            normalize_origin("http://Example.COM:80/path?q=1#frag"),
            Some("http://example.com".to_string())
        );
        assert_eq!(
            normalize_origin("HTTPS://Example.COM:443/a/b"),
            Some("https://example.com".to_string())
        );
        assert_eq!(
            normalize_origin("http://172.28.2.2:3002/x/y"),
            Some("http://172.28.2.2:3002".to_string())
        );
        assert_eq!(
            normalize_origin("https://user:pass@example.com:8443/a"),
            Some("https://example.com:8443".to_string())
        );
        assert_eq!(
            normalize_origin("http://[::1]:8080/hello"),
            Some("http://[::1]:8080".to_string())
        );
        assert_eq!(
            normalize_origin("http://[::1]:80/"),
            Some("http://[::1]".to_string())
        );
        assert_eq!(
            normalize_origin("https://[2001:DB8::1]:443/"),
            Some("https://[2001:db8::1]".to_string())
        );
    }

    #[test]
    fn normalize_origin_rejects_non_http_and_malformed() {
        for bad in [
            "",
            "   ",
            "about:blank",
            "data:text/plain,hi",
            "blob:http://example.com/abc",
            "file:///tmp/x",
            "javascript:alert(1)",
            "ftp://example.com",
            "http://",
            "https://",
            "http://exa mple.com",
            "http://example.com:99999",
            "http://example.com:0",
            "http://[::1",
            "http://user@:80",
            "example.com",
        ] {
            assert_eq!(normalize_origin(bad), None, "expected None for {bad:?}");
        }
    }

    #[test]
    fn normalize_origin_ipv4_and_ipv6_cases() {
        assert_eq!(
            normalize_origin("http://127.0.0.1:3000"),
            Some("http://127.0.0.1:3000".to_string())
        );
        assert_eq!(
            normalize_origin("http://[fe80::1]/x"),
            Some("http://[fe80::1]".to_string())
        );
        assert_eq!(
            normalize_origin("https://8.8.8.8"),
            Some("https://8.8.8.8".to_string())
        );
    }

    #[test]
    fn sanitize_notification_text_handles_bengali_and_emoji() {
        let bengali = "হ্যালো বিশ্ব 🌍🚀 এই একটি দীর্ঘ বার্তা যাতে সীমা ছাড়িয়ে যায়";
        let out = sanitize_notification_text(bengali, 10);
        assert_eq!(out.chars().count(), 10);
        // Must not panic and must remain valid UTF-8.
        assert!(std::str::from_utf8(out.as_bytes()).is_ok());

        let emoji = "😀😃😄😁😆😅😂🤣😊😇🙂🙃😉😌😍";
        let cut = sanitize_notification_text(emoji, 5);
        assert_eq!(cut.chars().count(), 5);
        assert_eq!(cut, "😀😃😄😁😆");
    }

    #[test]
    fn sanitize_notification_text_strips_controls_and_collapses_newlines() {
        let raw = "Hello\r\n\tWorld\u{0000}\u{0007}\u{007F}  end  ";
        let out = sanitize_notification_text(raw, 50);
        assert!(!out.contains('\n'));
        assert!(!out.contains('\r'));
        assert!(!out.contains('\u{0000}'));
        assert!(!out.contains('\u{007F}'));
        // Each \r, \n, \t becomes one space; other controls are removed.
        assert_eq!(out, "Hello   World  end");
    }

    #[test]
    fn notification_id_for_is_deterministic_and_distinct() {
        let a1 = notification_id_for("http://a.test", Some("chat"), 0);
        let a2 = notification_id_for("http://a.test", Some("chat"), 999);
        assert_eq!(a1, a2);
        assert_eq!(
            notification_id_for("http://a.test", None, 7),
            notification_id_for("http://a.test", None, 7)
        );

        let b = notification_id_for("http://b.test", Some("chat"), 0);
        assert_ne!(a1, b);
        let c = notification_id_for("http://a.test", Some("other"), 0);
        assert_ne!(a1, c);
    }

    #[test]
    fn notification_id_for_avoids_reserved_range() {
        for seq in [0u64, 1, 1000, 1001, 99_999, 1 << 50] {
            let id = notification_id_for("http://a.test", None, seq);
            assert!((MIN_NOTIFICATION_ID..=MAX_NOTIFICATION_ID).contains(&id));
        }
        for tag in ["a", "chat", "alert-1", "tags/with space", "বাংলা"] {
            let id = notification_id_for("http://192.168.1.1:3000", Some(tag), 0);
            assert!(
                (MIN_NOTIFICATION_ID..=MAX_NOTIFICATION_ID).contains(&id),
                "id {id} out of range"
            );
        }
    }

    #[test]
    fn prepare_notification_payload_fails_closed() {
        assert!(
            prepare_notification_payload("http://a.test", "default", "T", "B", None, 0).is_err()
        );
        assert!(
            prepare_notification_payload("http://a.test", "denied", "T", "B", None, 0).is_err()
        );
        assert!(
            prepare_notification_payload("http://a.test", "granted", "   ", "B", None, 0).is_err()
        );
        assert!(prepare_notification_payload("about:blank", "granted", "T", "B", None, 0).is_err());

        let ok = prepare_notification_payload(
            "http://172.28.2.2:3002/path",
            "granted",
            "  Streaming done  ",
            "Your response is ready",
            Some("   "),
            5,
        )
        .unwrap();
        assert_eq!(ok.origin, "http://172.28.2.2:3002");
        assert_eq!(ok.title, "Streaming done");
        assert_eq!(ok.body, "Your response is ready");
        assert_eq!(ok.tag, "");
        assert!(ok.notif_id >= MIN_NOTIFICATION_ID);

        let json = ok.to_json();
        assert_eq!(json["notifId"], json!(ok.notif_id));
        assert_eq!(json["origin"], "http://172.28.2.2:3002");
    }

    #[test]
    fn prepare_notification_payload_tag_changes_id() {
        let a = prepare_notification_payload("http://a.test", "granted", "T", "B", Some("t1"), 0)
            .unwrap();
        let b = prepare_notification_payload("http://a.test", "granted", "T", "B", Some("t1"), 0)
            .unwrap();
        let c = prepare_notification_payload("http://a.test", "granted", "T", "B", Some("t2"), 0)
            .unwrap();
        assert_eq!(a, b);
        assert_ne!(a.notif_id, c.notif_id);
    }
}
