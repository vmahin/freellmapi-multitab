//! Pure Rust core for FreeLLM MultiTab.
//!
//! Faithful port of the portable logic from the Kotlin Android app:
//! - `Tab.kt` — `Tab` model, `toJson` / `fromJson`
//! - `TabManager.kt` — default tabs and the `tabs_list` JSON format
//! - `MainActivity.kt` — `normalizeUrl`, add / edit / delete / move tab rules,
//!   initial tab selection, and `data:` URL decoding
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
pub const DEFAULT_CHAT_URL: &str = "http://localhost:5173/models/chat";
pub const DEFAULT_CHAT_EMOJI: &str = "💬";
pub const DEFAULT_CLOUDCLI_NAME: &str = "CloudCLI";
pub const DEFAULT_CLOUDCLI_URL: &str = "http://localhost:4001";
pub const DEFAULT_CLOUDCLI_EMOJI: &str = "☁️";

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

/// `MainActivity.normalizeUrl`: adds `http://` for local hosts and `https://` otherwise.
pub fn normalize_url(url: &str) -> String {
    if url.starts_with("http://") || url.starts_with("https://") {
        return url.to_string();
    }
    let clean = url.split('/').next().unwrap_or("");
    let is_local = clean.starts_with("localhost")
        || clean.starts_with("127.0.0.1")
        || is_numeric_host_port(clean);
    if is_local {
        format!("http://{url}")
    } else {
        format!("https://{url}")
    }
}

/// Kotlin regex `^[0-9.]+(?::[0-9]+)?$` (ASCII digits and dots only).
fn is_numeric_host_port(s: &str) -> bool {
    let (host, port) = match s.find(':') {
        Some(i) => (&s[..i], Some(&s[i + 1..])),
        None => (s, None),
    };
    if host.is_empty() || !host.bytes().all(|b| b.is_ascii_digit() || b == b'.') {
        return false;
    }
    match port {
        None => true,
        Some(p) => !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit()),
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AddTabResult {
    Added(Tab),
    InvalidInput,
    DuplicateUrl,
}

/// Add-tab rules from `showAddTabDialogInternal`.
pub fn add_tab(tabs: &mut Vec<Tab>, name: &str, url: &str, emoji: Option<&str>) -> AddTabResult {
    let name = kotlin_trim(name);
    let url = kotlin_trim(url);
    if name.is_empty() || url.is_empty() {
        return AddTabResult::InvalidInput;
    }
    let url = normalize_url(url);
    if tabs.iter().any(|t| t.url == url) {
        return AddTabResult::DuplicateUrl;
    }
    let tab = Tab::new(name, url, emoji.map(kotlin_trim));
    tabs.push(tab.clone());
    AddTabResult::Added(tab)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EditTabResult {
    Updated { tab: Tab, url_changed: bool },
    InvalidInput,
}

/// Edit-tab rules from `showEditTabDialogInternal`.
///
/// Note: like the Kotlin original, the URL is normalized before the emptiness
/// check, so an empty URL field becomes `https://`.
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
    let new_url = normalize_url(kotlin_trim(url));
    if new_name.is_empty() || new_url.is_empty() {
        return EditTabResult::InvalidInput;
    }
    let url_changed = tab.url != new_url;
    let updated = Tab {
        id: tab.id.clone(),
        name: new_name.to_string(),
        url: new_url,
        emoji: emoji.map(|e| kotlin_trim(e).to_string()),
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

/// `MainActivity.saveDataUrl`: base64 payload after the first comma (the whole
/// string when there is no comma, as Kotlin's `substring(comma + 1)` with -1).
pub fn decode_data_url(url: &str) -> Result<Vec<u8>, String> {
    let payload = match url.find(',') {
        Some(i) => &url[i + 1..],
        None => url,
    };
    // Android's Base64.decode(DEFAULT) ignores whitespace.
    let cleaned: String = payload.chars().filter(|c| !c.is_whitespace()).collect();
    base64::engine::general_purpose::STANDARD
        .decode(cleaned.as_bytes())
        .map_err(|_| "IllegalArgumentException: bad base-64".to_string())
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
        assert_eq!(tabs[0].url, "http://localhost:5173/models/chat");
        assert_eq!(tabs[0].emoji.as_deref(), Some("💬"));
        assert_eq!(tabs[1].name, "CloudCLI");
        assert_eq!(tabs[1].url, "http://localhost:4001");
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
        assert_eq!(normalize_url("http://a.com"), "http://a.com");
        assert_eq!(normalize_url("https://a.com/x"), "https://a.com/x");
        assert_eq!(normalize_url("localhost:4001"), "http://localhost:4001");
        assert_eq!(normalize_url("localhostfoo"), "http://localhostfoo");
        assert_eq!(normalize_url("127.0.0.1"), "http://127.0.0.1");
        assert_eq!(normalize_url("127.0.0.1:8080/a"), "http://127.0.0.1:8080/a");
        assert_eq!(normalize_url("192.168.1.5"), "http://192.168.1.5");
        assert_eq!(
            normalize_url("192.168.1.5:3000/x"),
            "http://192.168.1.5:3000/x"
        );
        assert_eq!(
            normalize_url("example.com/path"),
            "https://example.com/path"
        );
        assert_eq!(normalize_url("1.2:3:4"), "https://1.2:3:4");
        assert_eq!(normalize_url(".."), "http://..");
        assert_eq!(normalize_url(""), "https://");
        assert_eq!(normalize_url("HTTPS://x"), "https://HTTPS://x");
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
        assert_eq!(tabs.len(), 2);
    }

    #[test]
    fn edit_tab_rules() {
        let mut tabs = vec![tab("a", "Chat", "http://localhost:5173", Some("💬"))];
        assert_eq!(
            edit_tab(&mut tabs, 0, " ", "x.com", None),
            EditTabResult::InvalidInput
        );
        match edit_tab(&mut tabs, 0, " New ", "example.com", Some(" ")) {
            EditTabResult::Updated { tab, url_changed } => {
                assert!(url_changed);
                assert_eq!(tab.id, "a");
                assert_eq!(tab.name, "New");
                assert_eq!(tab.url, "https://example.com");
                assert_eq!(tab.emoji.as_deref(), Some(""));
            }
            other => panic!("unexpected {other:?}"),
        }
        // Kotlin quirk: an empty URL field normalizes to "https://" before the check.
        match edit_tab(&mut tabs, 0, "New", "", None) {
            EditTabResult::Updated { tab, .. } => assert_eq!(tab.url, "https://"),
            other => panic!("unexpected {other:?}"),
        }
        match edit_tab(&mut tabs, 0, "New", "https://", None) {
            EditTabResult::Updated { tab, url_changed } => {
                assert!(!url_changed);
                assert_eq!(tab.url, "https://");
            }
            other => panic!("unexpected {other:?}"),
        }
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
            decode_data_url("data:;base64,SGVs\nbG8=").unwrap(),
            b"Hello"
        );
        assert!(decode_data_url("data:text/plain,not base64!").is_err());
    }
}
