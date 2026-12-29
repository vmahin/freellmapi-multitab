//! Pure Rust core for FreeLLM MultiTab.
//!
//! Faithful port of the portable logic from the Kotlin Android app:
//! - `Tab.kt` — `Tab` model, `toJson` / `fromJson`
//! - `TabManager.kt` — default tabs and the `tabs_list` JSON format
//! - `MainActivity.kt` — `normalizeUrl`, add / edit / delete / move tab rules,
//!   initial tab selection, and `data:` URL decoding
//! - `notify.rs` — website notification origin normalization, text sanitization,
//!   deterministic notification IDs, and payload validation
//!
//! Android UI, WebView, intents and storage stay in Kotlin (they have no Rust
//! equivalent); this crate is reached from Kotlin through JNI
//! (`rust/freellmapi-core-jni`).

use base64::Engine as _;
use serde_json::{Map, Value};
use uuid::Uuid;

pub const PREFS_NAME: &str = "tabs_prefs";
pub const KEY_TABS_LIST: &str = "tabs_list";
pub const KEY_LAST_ACTIVE_TAB_ID: &str = "last_active_tab_id";

pub const DEFAULT_CHAT_NAME: &str = "Chat";
pub const DEFAULT_CHAT_URL: &str = "http://172.28.2.2:3001/models/chat";
pub const DEFAULT_CHAT_EMOJI: &str = "💬";
pub const DEFAULT_CLOUDCLI_NAME: &str = "CloudCLI";
pub const DEFAULT_CLOUDCLI_URL: &str = "http://172.28.2.2:3002";
pub const DEFAULT_CLOUDCLI_EMOJI: &str = "☁️";

pub mod health;
pub mod notify;
pub mod transfer;

/// Kotlin `String.trim()`: Java's `Character.isWhitespace(c) || isSpaceChar(c)`.
///
/// This matches Rust's `char::is_whitespace()` except that it trims the
/// U+001C..=U+001F separators and does not trim U+0085 (NEL).
fn kotlin_trim(s: &str) -> &str {
    s.trim_matches(|c: char| {
        (c.is_whitespace() && c != '\u{0085}') || matches!(c, '\u{001C}'..='\u{001F}')
    })
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Tab {
    pub id: String,
    pub name: String,
    pub url: String,
    pub emoji: Option<String>,
}

impl Tab {
    /// New tab with a random v4 UUID, like Kotlin's default `id` argument.
    pub fn new(name: impl Into<String>, url: impl Into<String>, emoji: Option<&str>) -> Self {
        Self {
            id: Uuid::new_v4().to_string(),
            name: name.into(),
            url: url.into(),
            emoji: emoji.map(str::to_string),
        }
    }

    /// `Tab.toJson()`: key order `id`, `name`, `url`, `emoji` (empty string when none).
    pub fn to_json(&self) -> Value {
        let mut map = Map::new();
        map.insert("id".to_string(), Value::String(self.id.clone()));
        map.insert("name".to_string(), Value::String(self.name.clone()));
        map.insert("url".to_string(), Value::String(self.url.clone()));
        map.insert(
            "emoji".to_string(),
            Value::String(self.emoji.clone().unwrap_or_default()),
        );
        Value::Object(map)
    }

    /// `Tab.fromJson(json)`: `id`, `name`, `url` are required strings; an empty
    /// or missing `emoji` becomes `None` (`optString("emoji").takeIf { it.isNotEmpty() }`).
    pub fn from_json(value: &Value) -> Result<Tab, String> {
        let obj = value
            .as_object()
            .ok_or_else(|| "JSONException: Value is not a JSONObject".to_string())?;
        let id = get_string(obj, "id")?;
        let name = get_string(obj, "name")?;
        let url = get_string(obj, "url")?;
        let emoji = obj.get("emoji").and_then(|v| match v {
            Value::String(s) if !s.is_empty() => Some(s.clone()),
            _ => None,
        });
        Ok(Tab {
            id,
            name,
            url,
            emoji,
        })
    }
}

fn get_string(obj: &Map<String, Value>, key: &str) -> Result<String, String> {
    match obj.get(key) {
        Some(Value::String(s)) => Ok(s.clone()),
        Some(Value::Null) | None => Err(format!("JSONException: No value for {key}")),
        Some(_) => Err(format!(
            "JSONException: Value for {key} cannot be converted to String"
        )),
    }
}

/// Default tabs from `TabManager.getTabs()` when nothing is saved yet.
pub fn default_tabs() -> Vec<Tab> {
    vec![
        Tab::new(
            DEFAULT_CHAT_NAME,
            DEFAULT_CHAT_URL,
            Some(DEFAULT_CHAT_EMOJI),
        ),
        Tab::new(
            DEFAULT_CLOUDCLI_NAME,
            DEFAULT_CLOUDCLI_URL,
            Some(DEFAULT_CLOUDCLI_EMOJI),
        ),
    ]
}

/// `TabManager.getTabs()`: `None` (no saved value) yields the default tabs.
pub fn parse_tabs(json: Option<&str>) -> Result<Vec<Tab>, String> {
    match json {
        None => Ok(default_tabs()),
        Some(s) => parse_tabs_array(s),
    }
}

/// Parse a saved `tabs_list` JSON array.
pub fn parse_tabs_array(json: &str) -> Result<Vec<Tab>, String> {
    let value: Value = serde_json::from_str(json).map_err(|e| format!("JSONException: {e}"))?;
    let array = value
        .as_array()
        .ok_or_else(|| "JSONException: Value is not a JSONArray".to_string())?;
    array.iter().map(Tab::from_json).collect()
}

/// Serialize tabs to the JSON value stored under `tabs_list`.
pub fn tabs_to_json(tabs: &[Tab]) -> Value {
    Value::Array(tabs.iter().map(Tab::to_json).collect())
}

/// `JSONArray.toString()` form of the saved tabs.
pub fn tabs_to_json_string(tabs: &[Tab]) -> String {
    tabs_to_json(tabs).to_string()
}

/// Scheme token at the start of the input, matching `^[A-Za-z][A-Za-z0-9+.-]*:`
/// before the first `/`, `?` or `#`, except a `host:<digits>` authority (e.g.
/// `localhost:4001` or `example.com:8080`).
fn has_disallowed_scheme(s: &str) -> bool {
    let bytes = s.as_bytes();
    if bytes.is_empty() || !bytes[0].is_ascii_alphabetic() {
        return false;
    }
    let mut i = 1;
    while i < bytes.len()
        && (bytes[i].is_ascii_alphanumeric() || matches!(bytes[i], b'+' | b'-' | b'.'))
    {
        i += 1;
    }
    if i >= bytes.len() || bytes[i] != b':' {
        return false;
    }
    let rest_start = i + 1;
    let mut j = rest_start;
    while j < bytes.len() && !matches!(bytes[j], b'/' | b'?' | b'#') {
        j += 1;
    }
    let rest = &bytes[rest_start..j];
    !(!rest.is_empty() && rest.iter().all(|b| b.is_ascii_digit()))
}

/// `MainActivity.normalizeUrl` (v1.2): trim, scheme lowercasing, exact local detection.
///
/// - Empty input returns `""`.
/// - `http://` / `https://` (any case) keep the rest unchanged with the scheme lowercased.
/// - A disallowed scheme token is returned unchanged; validation rejects it.
/// - Local authorities (`localhost[:port]`, dotted-quad IPv4, bracketed IPv6, `*.local`)
///   get `http://`; everything else gets `https://`.
pub fn normalize_url(url: &str) -> String {
    let trimmed = kotlin_trim(url);
    if trimmed.is_empty() {
        return String::new();
    }
    if starts_with_ascii_ci(trimmed, "http://") {
        return format!("http://{}", &trimmed[7..]);
    }
    if starts_with_ascii_ci(trimmed, "https://") {
        return format!("https://{}", &trimmed[8..]);
    }
    if has_disallowed_scheme(trimmed) {
        return trimmed.to_string();
    }
    let authority = authority_of(trimmed);
    if is_local_authority(authority) {
        format!("http://{trimmed}")
    } else {
        format!("https://{trimmed}")
    }
}

pub(crate) fn starts_with_ascii_ci(s: &str, prefix: &str) -> bool {
    s.len() >= prefix.len() && s.as_bytes()[..prefix.len()].eq_ignore_ascii_case(prefix.as_bytes())
}

/// The authority part: everything before the first `/`, `?` or `#`.
fn authority_of(s: &str) -> &str {
    let end = s.find(['/', '?', '#']).unwrap_or(s.len());
    &s[..end]
}

/// Split a non-bracketed authority into `(host, optional_port)`; `None` when the
/// port is not a non-empty run of ASCII digits or there is more than one `:`.
fn split_host_port(authority: &str) -> Option<(&str, Option<&str>)> {
    match authority.find(':') {
        None => Some((authority, None)),
        Some(i) => {
            let host = &authority[..i];
            let port = &authority[i + 1..];
            if port.is_empty() || port.contains(':') || !port.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            Some((host, Some(port)))
        }
    }
}

fn is_dotted_quad_ipv4(host: &str) -> bool {
    let parts: Vec<&str> = host.split('.').collect();
    if parts.len() != 4 {
        return false;
    }
    parts.iter().all(|p| {
        !p.is_empty()
            && p.bytes().all(|b| b.is_ascii_digit())
            && p.parse::<u32>().map(|n| n <= 255).unwrap_or(false)
    })
}

fn is_local_authority(authority: &str) -> bool {
    if authority.is_empty() {
        return false;
    }
    if let Some(rest) = authority.strip_prefix('[') {
        let Some(close) = rest.find(']') else {
            return false;
        };
        let inner = &rest[..close];
        if inner.is_empty()
            || !inner
                .bytes()
                .all(|b| b.is_ascii_hexdigit() || matches!(b, b':' | b'.'))
        {
            return false;
        }
        let tail = &rest[close + 1..];
        return tail.is_empty()
            || tail
                .strip_prefix(':')
                .map(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()))
                .unwrap_or(false);
    }
    let Some((host, _port)) = split_host_port(authority) else {
        return false;
    };
    if host.eq_ignore_ascii_case("localhost") || is_dotted_quad_ipv4(host) {
        return true;
    }
    host.len() > ".local".len() && host.to_ascii_lowercase().ends_with(".local")
}

/// Validate a trimmed URL for add/edit: non-empty, not scheme-only, no disallowed scheme.
fn validate_url(trimmed: &str) -> bool {
    if trimmed.is_empty() {
        return false;
    }
    if starts_with_ascii_ci(trimmed, "http://") {
        return trimmed.len() > 7;
    }
    if starts_with_ascii_ci(trimmed, "https://") {
        return trimmed.len() > 8;
    }
    !has_disallowed_scheme(trimmed)
}

fn normalize_emoji(emoji: Option<&str>) -> Option<String> {
    emoji
        .map(kotlin_trim)
        .filter(|e| !e.is_empty())
        .map(str::to_string)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AddTabResult {
    Added(Tab),
    InvalidInput,
    DuplicateUrl,
}

/// Add-tab rules from `showAddTabDialogInternal` (v1.2).
pub fn add_tab(tabs: &mut Vec<Tab>, name: &str, url: &str, emoji: Option<&str>) -> AddTabResult {
    let name = kotlin_trim(name);
    let url = kotlin_trim(url);
    if name.is_empty() || url.is_empty() || !validate_url(url) {
        return AddTabResult::InvalidInput;
    }
    let url = normalize_url(url);
    if tabs.iter().any(|t| t.url == url) {
        return AddTabResult::DuplicateUrl;
    }
    let tab = Tab::new(name, url, normalize_emoji(emoji).as_deref());
    tabs.push(tab.clone());
    AddTabResult::Added(tab)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EditTabResult {
    Updated { tab: Tab, url_changed: bool },
    InvalidInput,
    DuplicateUrl,
}

/// Edit-tab rules from `showEditTabDialogInternal` (v1.2).
///
/// Validation happens before normalization, duplicate URLs are checked against
/// every other tab, and the tab keeps its `id`.
pub fn edit_tab(
    tabs: &mut [Tab],
    index: usize,
    name: &str,
    url: &str,
    emoji: Option<&str>,
) -> EditTabResult {
    let Some(tab) = tabs.get(index) else {
        return EditTabResult::InvalidInput;
    };
    let new_name = kotlin_trim(name);
    let raw_url = kotlin_trim(url);
    if new_name.is_empty() || raw_url.is_empty() || !validate_url(raw_url) {
        return EditTabResult::InvalidInput;
    }
    let new_url = normalize_url(raw_url);
    if tabs
        .iter()
        .enumerate()
        .any(|(i, t)| i != index && t.url == new_url)
    {
        return EditTabResult::DuplicateUrl;
    }
    let url_changed = tab.url != new_url;
    let updated = Tab {
        id: tab.id.clone(),
        name: new_name.to_string(),
        url: new_url,
        emoji: normalize_emoji(emoji),
    };
    tabs[index] = updated.clone();
    EditTabResult::Updated {
        tab: updated,
        url_changed,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DeleteTabResult {
    /// `next_active_tab_id` is `Some(first remaining id)` when the deleted tab
    /// was the active one (Kotlin: `if (currentTabId == tabId) showTab(tabs.first().id)`).
    Deleted {
        next_active_tab_id: Option<String>,
    },
    LastTab,
    NotFound,
}

/// Delete-tab rules from `confirmDeleteTabInternal`.
pub fn delete_tab(
    tabs: &mut Vec<Tab>,
    index: usize,
    current_tab_id: Option<&str>,
) -> DeleteTabResult {
    if tabs.len() <= 1 {
        return DeleteTabResult::LastTab;
    }
    if index >= tabs.len() {
        return DeleteTabResult::NotFound;
    }
    let removed = tabs.remove(index);
    let next_active = match current_tab_id {
        Some(id) if id == removed.id => tabs.first().map(|t| t.id.clone()),
        _ => None,
    };
    DeleteTabResult::Deleted {
        next_active_tab_id: next_active,
    }
}

/// Move a tab by `direction` (-1 up, +1 down); returns the new index when moved.
pub fn move_tab(tabs: &mut Vec<Tab>, index: usize, direction: i64) -> Option<usize> {
    if index >= tabs.len() {
        return None;
    }
    let new_index = index as i64 + direction;
    if new_index < 0 || new_index >= tabs.len() as i64 {
        return None;
    }
    let tab = tabs.remove(index);
    tabs.insert(new_index as usize, tab);
    Some(new_index as usize)
}

/// Initial tab from `onCreate`: last active tab if it still exists, else the first tab.
pub fn initial_tab_id(tabs: &[Tab], last_active: Option<&str>) -> Result<String, String> {
    if let Some(id) = last_active {
        if tabs.iter().any(|t| t.id == id) {
            return Ok(id.to_string());
        }
    }
    tabs.first()
        .map(|t| t.id.clone())
        .ok_or_else(|| "NoSuchElementException: List is empty.".to_string())
}

/// Split a `data:` URL into `(mime, is_base64, payload)`.
fn parse_data_url_parts(url: &str) -> (String, bool, &str) {
    let rest = if starts_with_ascii_ci(url, "data:") {
        &url[5..]
    } else {
        url
    };
    let (header, payload) = match rest.find(',') {
        Some(i) => (&rest[..i], &rest[i + 1..]),
        None => (rest, ""),
    };
    let mut mime = "text/plain".to_string();
    let mut is_base64 = false;
    let segments: Vec<&str> = header.split(';').filter(|s| !s.is_empty()).collect();
    if let Some(first) = segments.first() {
        if first.contains('/') {
            mime = first.trim().to_ascii_lowercase();
        } else if starts_with_ascii_ci(first, "base64") {
            is_base64 = true;
        }
    }
    if segments.iter().any(|s| s.eq_ignore_ascii_case("base64")) {
        is_base64 = true;
    }
    (mime, is_base64, payload)
}

/// `{"mime":string,"isBase64":bool}` metadata for a `data:` URL.
pub fn parse_data_url_meta(url: &str) -> (String, bool) {
    let (mime, is_base64, _) = parse_data_url_parts(url);
    (mime, is_base64)
}

/// `MainActivity.saveDataUrl`: base64 payload after the first comma (the whole
/// string when there is no comma, as Kotlin's `substring(comma + 1)` with -1),
/// or percent-decoded bytes for non-base64 `data:` URLs (`+` is left as-is).
pub fn decode_data_url(url: &str) -> Result<Vec<u8>, String> {
    let is_data_scheme = starts_with_ascii_ci(url, "data:");
    let (_, is_base64, payload) = parse_data_url_parts(url);
    // Legacy behavior: a bare base64 payload with no data: scheme is decoded as base64.
    let is_base64 = is_base64 || !is_data_scheme;
    if is_base64 {
        let payload = if is_data_scheme {
            payload
        } else {
            match url.find(',') {
                Some(i) => &url[i + 1..],
                None => url,
            }
        };
        // Android's Base64.decode(DEFAULT) ignores whitespace.
        let cleaned: String = payload.chars().filter(|c| !c.is_whitespace()).collect();
        return base64::engine::general_purpose::STANDARD
            .decode(cleaned.as_bytes())
            .map_err(|_| "IllegalArgumentException: bad base-64".to_string());
    }
    // Non-base64 data URL: percent-decode only; '+' stays literal.
    let bytes = payload.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(hi), Some(lo)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    Ok(out)
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Parse the host and port of a URL for host-based checks (schemeless defaults
/// to `http` port 80). Returns `(host_without_brackets_lowercased, port)`.
pub fn parse_host_port(url: &str) -> Option<(String, u16)> {
    let trimmed = kotlin_trim(url);
    if trimmed.is_empty() {
        return None;
    }
    let (scheme, rest) = match trimmed.find("://") {
        Some(i) => (trimmed[..i].to_ascii_lowercase(), &trimmed[i + 3..]),
        None => ("http".to_string(), trimmed),
    };
    if scheme != "http" && scheme != "https" {
        return None;
    }
    let authority = authority_of(rest);
    if authority.is_empty() {
        return None;
    }
    let default_port: u16 = if scheme == "https" { 443 } else { 80 };
    let (host, port) = if let Some(after) = authority.strip_prefix('[') {
        let close = after.find(']')?;
        let inner = &after[..close];
        if inner.is_empty() {
            return None;
        }
        let tail = &after[close + 1..];
        let port = if tail.is_empty() {
            default_port
        } else {
            let p = tail.strip_prefix(':')?;
            if p.is_empty() || !p.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            p.parse::<u16>().ok().filter(|p| *p > 0)?
        };
        (inner.to_string(), port)
    } else {
        let (h, p) = split_host_port(authority)?;
        if h.is_empty() {
            return None;
        }
        let port = match p {
            None => default_port,
            Some(p) => p.parse::<u16>().ok().filter(|p| *p > 0)?,
        };
        (h.to_string(), port)
    };
    if host.is_empty() {
        return None;
    }
    Some((host.to_ascii_lowercase(), port))
}

/// Loopback, RFC1918, link-local, ULA and `.local` hosts.
fn is_local_or_private_host(host: &str) -> bool {
    let h = host
        .trim_matches(|c| c == '[' || c == ']')
        .to_ascii_lowercase();
    if h.is_empty() {
        return false;
    }
    if h == "localhost" || h == "::1" || h == "0:0:0:0:0:0:0:1" || h.ends_with(".local") {
        return true;
    }
    let parts: Vec<&str> = h.split('.').collect();
    if parts.len() == 4
        && parts
            .iter()
            .all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()))
    {
        let octets: Vec<u16> = parts.iter().filter_map(|p| p.parse().ok()).collect();
        if octets.len() == 4 && octets.iter().all(|o| *o <= 255) {
            let (a, b) = (octets[0], octets[1]);
            return a == 127
                || a == 10
                || (a == 172 && (16..=31).contains(&b))
                || (a == 192 && b == 168)
                || (a == 169 && b == 254);
        }
    }
    if let Some(first) = h.split(':').next() {
        if let Ok(first_int) = u16::from_str_radix(first, 16) {
            if first_int & 0xFE00 == 0xFC00 || first_int & 0xFFC0 == 0xFE80 {
                return true;
            }
        }
    }
    false
}

/// Download host policy: `url`'s host must be local/private or match one of the
/// configured tabs' hosts. Fail-closed on parse errors.
pub fn is_allowed_download_host(url: &str, tabs_json: Option<&str>) -> bool {
    let Some((host, _port)) = parse_host_port(url) else {
        return false;
    };
    if is_local_or_private_host(&host) {
        return true;
    }
    let Some(json) = tabs_json else {
        return false;
    };
    let Ok(tabs) = parse_tabs_array(json) else {
        return false;
    };
    tabs.iter().any(|t| {
        parse_host_port(&t.url)
            .map(|(h, _)| h == host)
            .unwrap_or(false)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tab(id: &str, name: &str, url: &str, emoji: Option<&str>) -> Tab {
        Tab {
            id: id.to_string(),
            name: name.to_string(),
            url: url.to_string(),
            emoji: emoji.map(str::to_string),
        }
    }

    #[test]
    fn defaults_match_kotlin() {
        let tabs = default_tabs();
        assert_eq!(tabs.len(), 2);
        assert_eq!(tabs[0].name, "Chat");
        assert_eq!(tabs[0].url, "http://172.28.2.2:3001/models/chat");
        assert_eq!(tabs[0].emoji.as_deref(), Some("💬"));
        assert_eq!(tabs[1].name, "CloudCLI");
        assert_eq!(tabs[1].url, "http://172.28.2.2:3002");
        assert_eq!(tabs[1].emoji.as_deref(), Some("☁️"));
        assert_ne!(tabs[0].id, tabs[1].id);
        assert_eq!(tabs[0].id.len(), 36);
    }

    #[test]
    fn to_json_key_order_and_emoji_fallback() {
        let t = tab("id1", "Chat", "http://localhost:5173", Some("💬"));
        assert_eq!(
            t.to_json().to_string(),
            r#"{"id":"id1","name":"Chat","url":"http://localhost:5173","emoji":"💬"}"#
        );
        let t = tab("id2", "Plain", "https://example.com", None);
        assert_eq!(
            t.to_json().to_string(),
            r#"{"id":"id2","name":"Plain","url":"https://example.com","emoji":""}"#
        );
    }

    #[test]
    fn from_json_matches_opt_string_semantics() {
        let v: Value =
            serde_json::from_str(r#"{"id":"a","name":"n","url":"u","emoji":""}"#).unwrap();
        assert_eq!(Tab::from_json(&v).unwrap().emoji, None);
        let v: Value = serde_json::from_str(r#"{"id":"a","name":"n","url":"u"}"#).unwrap();
        assert_eq!(Tab::from_json(&v).unwrap().emoji, None);
        let v: Value =
            serde_json::from_str(r#"{"id":"a","name":"n","url":"u","emoji":"x"}"#).unwrap();
        assert_eq!(Tab::from_json(&v).unwrap().emoji.as_deref(), Some("x"));
        let v: Value = serde_json::from_str(r#"{"name":"n","url":"u"}"#).unwrap();
        assert!(Tab::from_json(&v).unwrap_err().contains("id"));
    }

    #[test]
    fn parse_none_returns_defaults_and_round_trips() {
        let tabs = parse_tabs(None).unwrap();
        assert_eq!(tabs.len(), 2);
        let json = tabs_to_json_string(&tabs);
        let back = parse_tabs(Some(&json)).unwrap();
        assert_eq!(tabs, back);
        assert_eq!(parse_tabs(Some("[]")).unwrap(), Vec::<Tab>::new());
        assert!(parse_tabs(Some("not json")).is_err());
    }

    #[test]
    fn normalize_url_cases() {
        assert_eq!(normalize_url("  http://a.com  "), "http://a.com");
        assert_eq!(normalize_url("http://a.com"), "http://a.com");
        assert_eq!(normalize_url("https://a.com/x"), "https://a.com/x");
        assert_eq!(normalize_url("HTTP://A.com/X"), "http://A.com/X");
        assert_eq!(normalize_url("HtTpS://x/Y?z"), "https://x/Y?z");
        assert_eq!(normalize_url("localhost:4001"), "http://localhost:4001");
        assert_eq!(normalize_url("LOCALHOST:80/x"), "http://LOCALHOST:80/x");
        assert_eq!(normalize_url("localhostfoo"), "https://localhostfoo");
        assert_eq!(normalize_url("127.0.0.1"), "http://127.0.0.1");
        assert_eq!(normalize_url("127.0.0.1:8080/a"), "http://127.0.0.1:8080/a");
        assert_eq!(normalize_url("192.168.1.5"), "http://192.168.1.5");
        assert_eq!(
            normalize_url("192.168.1.5:3000/x"),
            "http://192.168.1.5:3000/x"
        );
        assert_eq!(normalize_url("[::1]"), "http://[::1]");
        assert_eq!(normalize_url("[::1]:8080/a"), "http://[::1]:8080/a");
        assert_eq!(normalize_url("[2001:db8::1]"), "http://[2001:db8::1]");
        assert_eq!(normalize_url("foo.local"), "http://foo.local");
        assert_eq!(normalize_url("FOO.LOCAL:9/x"), "http://FOO.LOCAL:9/x");
        assert_eq!(
            normalize_url("example.com/path"),
            "https://example.com/path"
        );
        assert_eq!(
            normalize_url("example.com:8080"),
            "https://example.com:8080"
        );
        assert_eq!(normalize_url("1.2.3.4.5:6"), "https://1.2.3.4.5:6");
        assert_eq!(normalize_url("256.1.1.1"), "https://256.1.1.1");
        assert_eq!(normalize_url("1.2:3:4"), "https://1.2:3:4");
        assert_eq!(normalize_url("[::1]x"), "https://[::1]x");
        assert_eq!(normalize_url(".."), "https://..");
        assert_eq!(normalize_url(""), "");
        assert_eq!(normalize_url("   "), "");
        assert_eq!(normalize_url("ftp://x"), "ftp://x");
        assert_eq!(normalize_url("javascript:alert(1)"), "javascript:alert(1)");
        assert_eq!(normalize_url("data:text/plain,hi"), "data:text/plain,hi");
        assert_eq!(normalize_url("mailto:a@b"), "mailto:a@b");
        assert_eq!(normalize_url("http:/a"), "http:/a");
        assert_eq!(normalize_url("http://"), "http://");
        assert_eq!(normalize_url("https://"), "https://");
    }

    #[test]
    fn validate_url_rejects_scheme_only_and_disallowed() {
        assert!(!validate_url(""));
        assert!(!validate_url("http://"));
        assert!(!validate_url("HTTPS://"));
        assert!(!validate_url("ftp://x"));
        assert!(!validate_url("javascript:alert(1)"));
        assert!(!validate_url("data:text/plain,hi"));
        assert!(!validate_url("http:/a"));
        assert!(validate_url("http://a"));
        assert!(validate_url("localhost:4001"));
        assert!(validate_url("example.com:8080"));
    }

    #[test]
    fn add_tab_rules() {
        let mut tabs = vec![tab("a", "Chat", "http://localhost:5173/models/chat", None)];
        assert_eq!(
            add_tab(&mut tabs, "  ", "x.com", None),
            AddTabResult::InvalidInput
        );
        assert_eq!(
            add_tab(&mut tabs, "n", "  ", None),
            AddTabResult::InvalidInput
        );
        assert_eq!(
            add_tab(&mut tabs, "n", "http://", None),
            AddTabResult::InvalidInput
        );
        assert_eq!(
            add_tab(&mut tabs, "n", "https://", None),
            AddTabResult::InvalidInput
        );
        assert_eq!(
            add_tab(&mut tabs, "n", "javascript:alert(1)", None),
            AddTabResult::InvalidInput
        );
        assert_eq!(
            add_tab(&mut tabs, "n", "ftp://host", None),
            AddTabResult::InvalidInput
        );
        assert_eq!(
            add_tab(&mut tabs, "n", "localhost:5173/models/chat", None),
            AddTabResult::DuplicateUrl
        );
        let added = add_tab(&mut tabs, "  New  ", " localhost:9999 ", Some(" 🚀 "));
        match added {
            AddTabResult::Added(t) => {
                assert_eq!(t.name, "New");
                assert_eq!(t.url, "http://localhost:9999");
                assert_eq!(t.emoji.as_deref(), Some("🚀"));
            }
            other => panic!("unexpected {other:?}"),
        }
        match add_tab(&mut tabs, "Blank", "example.com", Some("   ")) {
            AddTabResult::Added(t) => {
                assert_eq!(t.url, "https://example.com");
                assert_eq!(t.emoji, None);
            }
            other => panic!("unexpected {other:?}"),
        }
        assert_eq!(tabs.len(), 3);
    }

    #[test]
    fn edit_tab_rules() {
        let mut tabs = vec![
            tab("a", "Chat", "http://localhost:5173", Some("💬")),
            tab("b", "Other", "https://other.com", None),
        ];
        assert_eq!(
            edit_tab(&mut tabs, 0, " ", "x.com", None),
            EditTabResult::InvalidInput
        );
        assert_eq!(
            edit_tab(&mut tabs, 0, "New", "", None),
            EditTabResult::InvalidInput
        );
        assert_eq!(
            edit_tab(&mut tabs, 0, "New", "https://", None),
            EditTabResult::InvalidInput
        );
        assert_eq!(
            edit_tab(&mut tabs, 0, "New", "ftp://x", None),
            EditTabResult::InvalidInput
        );
        match edit_tab(&mut tabs, 0, " New ", "example.com", Some(" ")) {
            EditTabResult::Updated { tab, url_changed } => {
                assert!(url_changed);
                assert_eq!(tab.id, "a");
                assert_eq!(tab.name, "New");
                assert_eq!(tab.url, "https://example.com");
                assert_eq!(tab.emoji, None);
            }
            other => panic!("unexpected {other:?}"),
        }
        // Editing to the same URL as itself is allowed.
        match edit_tab(&mut tabs, 0, "New", "example.com", Some("😀")) {
            EditTabResult::Updated { tab, url_changed } => {
                assert!(!url_changed);
                assert_eq!(tab.url, "https://example.com");
                assert_eq!(tab.emoji.as_deref(), Some("😀"));
            }
            other => panic!("unexpected {other:?}"),
        }
        // Editing to another tab's URL is a duplicate.
        assert_eq!(
            edit_tab(&mut tabs, 0, "New", "other.com", None),
            EditTabResult::DuplicateUrl
        );
        assert_eq!(
            edit_tab(&mut tabs, 9, "New", "example.com", None),
            EditTabResult::InvalidInput
        );
    }

    #[test]
    fn delete_tab_rules() {
        let mut one = vec![tab("a", "A", "u", None)];
        assert_eq!(delete_tab(&mut one, 0, Some("a")), DeleteTabResult::LastTab);

        let mut tabs = vec![tab("a", "A", "u", None), tab("b", "B", "u", None)];
        assert_eq!(
            delete_tab(&mut tabs, 1, Some("b")),
            DeleteTabResult::Deleted {
                next_active_tab_id: Some("a".to_string())
            }
        );
        assert_eq!(tabs.len(), 1);

        let mut tabs = vec![tab("a", "A", "u", None), tab("b", "B", "u", None)];
        assert_eq!(
            delete_tab(&mut tabs, 0, Some("b")),
            DeleteTabResult::Deleted {
                next_active_tab_id: None
            }
        );
        assert_eq!(
            delete_tab(&mut tabs, 5, Some("b")),
            DeleteTabResult::LastTab
        );

        let mut many = vec![tab("a", "A", "u", None), tab("b", "B", "u", None)];
        assert_eq!(
            delete_tab(&mut many, 5, Some("b")),
            DeleteTabResult::NotFound
        );
    }

    #[test]
    fn move_tab_rules() {
        let mut tabs = vec![
            tab("a", "A", "u", None),
            tab("b", "B", "u", None),
            tab("c", "C", "u", None),
        ];
        assert_eq!(move_tab(&mut tabs, 0, -1), None);
        assert_eq!(move_tab(&mut tabs, 2, 1), None);
        assert_eq!(move_tab(&mut tabs, 0, 1), Some(1));
        assert_eq!(
            tabs.iter().map(|t| t.id.as_str()).collect::<Vec<_>>(),
            vec!["b", "a", "c"]
        );
        assert_eq!(move_tab(&mut tabs, 2, -1), Some(1));
        assert_eq!(
            tabs.iter().map(|t| t.id.as_str()).collect::<Vec<_>>(),
            vec!["b", "c", "a"]
        );
        assert_eq!(move_tab(&mut tabs, 9, 1), None);
    }

    #[test]
    fn initial_tab_id_rules() {
        let tabs = vec![tab("a", "A", "u", None), tab("b", "B", "u", None)];
        assert_eq!(initial_tab_id(&tabs, Some("b")).unwrap(), "b");
        assert_eq!(initial_tab_id(&tabs, Some("zzz")).unwrap(), "a");
        assert_eq!(initial_tab_id(&tabs, None).unwrap(), "a");
        assert!(initial_tab_id(&[], None).is_err());
    }

    #[test]
    fn decode_data_url_rules() {
        assert_eq!(
            decode_data_url("data:text/plain;base64,SGVsbG8=").unwrap(),
            b"Hello"
        );
        assert_eq!(decode_data_url("SGVsbG8=").unwrap(), b"Hello");
        assert_eq!(
            decode_data_url("data:image/png;base64,SGVsbG8=").unwrap(),
            b"Hello"
        );
        assert_eq!(
            decode_data_url("data:;base64,SGVs\nbG8=").unwrap(),
            b"Hello"
        );
        // Non-base64 data URLs are percent-decoded; '+' stays literal.
        assert_eq!(
            decode_data_url("data:text/plain,hello%20world").unwrap(),
            b"hello world"
        );
        assert_eq!(decode_data_url("data:text/plain,a+b").unwrap(), b"a+b");
        assert_eq!(decode_data_url("data:text/plain,%2B").unwrap(), b"+");
        assert_eq!(decode_data_url("data:,%E2%98%83").unwrap(), "☃".as_bytes());
        assert_eq!(decode_data_url("data:text/plain,100%").unwrap(), b"100%");
        assert_eq!(decode_data_url("data:text/plain,%zz").unwrap(), b"%zz");
        // Base64 payload with an invalid character still fails.
        assert!(decode_data_url("data:text/plain;base64,not base64!").is_err());
    }

    #[test]
    fn data_url_meta_rules() {
        assert_eq!(
            parse_data_url_meta("data:image/png;base64,xx"),
            ("image/png".to_string(), true)
        );
        assert_eq!(
            parse_data_url_meta("data:,abc"),
            ("text/plain".to_string(), false)
        );
        assert_eq!(
            parse_data_url_meta("data:;charset=utf-8,hi"),
            ("text/plain".to_string(), false)
        );
        assert_eq!(
            parse_data_url_meta("data:TEXT/HTML;charset=UTF-8;BASE64,xx"),
            ("text/html".to_string(), true)
        );
    }

    #[test]
    fn download_host_policy() {
        let tabs_json = tabs_to_json_string(&[
            tab("a", "Chat", "http://172.28.2.2:3001/models/chat", None),
            tab("b", "Remote", "https://files.example.com/x", None),
        ]);
        assert!(is_allowed_download_host("http://localhost:5173", None));
        assert!(is_allowed_download_host("http://127.0.0.1:8080/x", None));
        assert!(is_allowed_download_host("http://10.0.0.5", None));
        assert!(is_allowed_download_host("http://172.20.1.1", None));
        assert!(is_allowed_download_host("http://192.168.1.10:3000", None));
        assert!(is_allowed_download_host("http://169.254.1.1", None));
        assert!(is_allowed_download_host("http://[::1]:3000", None));
        assert!(is_allowed_download_host("http://myhost.local", None));
        assert!(is_allowed_download_host(
            "https://files.example.com",
            Some(&tabs_json)
        ));
        assert!(is_allowed_download_host(
            "http://172.28.2.2:9999/path",
            Some(&tabs_json)
        ));
        assert!(!is_allowed_download_host(
            "https://evil.com/x",
            Some(&tabs_json)
        ));
        assert!(!is_allowed_download_host("ftp://localhost/x", None));
        assert!(!is_allowed_download_host("not a url", None));
        assert!(!is_allowed_download_host(
            "https://evil.com",
            Some("bad json")
        ));
    }
}
