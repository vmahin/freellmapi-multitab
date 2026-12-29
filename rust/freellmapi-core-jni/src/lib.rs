//! JNI entry points for `com.freellmapi.multitab.RustCore`.
//!
//! Every function takes and returns plain strings (JSON for structured data)
//! so the Kotlin side stays small and the bridge carries no Android types.
//! Every entry point is guarded with `catch_unwind`: a Rust panic becomes a
//! Java `RuntimeException` instead of unwinding across the FFI boundary.

use freellmapi_core as core;
use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jobject, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde_json::{json, Value};

fn get_string(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s)
        .map(|js| js.into())
        .map_err(|e| format!("JNI error: {e}"))
}

fn new_string(env: &mut JNIEnv, s: String) -> jstring {
    match env.new_string(s) {
        Ok(js) => js.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

fn fail(env: &mut JNIEnv, msg: &str) -> jstring {
    let _ = env.throw_new("java/lang/RuntimeException", msg);
    std::ptr::null_mut()
}

fn panic_message(payload: &(dyn std::any::Any + Send)) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown panic".to_string()
    }
}

fn tabs_from_str(env: &mut JNIEnv, s: &JString) -> Result<Vec<core::Tab>, String> {
    let text = get_string(env, s)?;
    core::parse_tabs_array(&text)
}

fn tabs_array(tabs: &[core::Tab]) -> Value {
    core::tabs_to_json(tabs)
}

fn optional_string(env: &mut JNIEnv, s: &JString) -> Result<Option<String>, String> {
    if s.is_null() {
        Ok(None)
    } else {
        Ok(Some(get_string(env, s)?))
    }
}

/// Run a string-returning JNI body with a panic guard. `Ok(Ok(s))` returns the
/// string, `Ok(Err(e))` throws a RuntimeException, and a panic is caught and
/// thrown as a RuntimeException too (returning null).
fn string_result<F>(env: &mut JNIEnv, f: F) -> jstring
where
    F: FnOnce(&mut JNIEnv) -> Result<String, String>,
{
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(env))) {
        Ok(Ok(s)) => new_string(&mut *env, s),
        Ok(Err(e)) => fail(&mut *env, &e),
        Err(payload) => {
            let msg = format!("Rust panic: {}", panic_message(payload.as_ref()));
            fail(&mut *env, &msg)
        }
    }
}

/// Run a body that returns a JNI raw jobject pointer, returning `null` on panic
/// and throwing a RuntimeException.
fn object_result<F>(env: &mut JNIEnv, f: F) -> jobject
where
    F: FnOnce(&mut JNIEnv) -> jobject,
{
    match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(env))) {
        Ok(p) => p,
        Err(payload) => {
            let msg = format!("Rust panic: {}", panic_message(payload.as_ref()));
            let _ = env.throw_new("java/lang/RuntimeException", msg);
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_normalizeUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let u = get_string(env, &url)?;
        Ok(core::normalize_url(&u))
    })
}

/// Serialize one tab: `{id, name, url, emoji}` in that key order.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_tabToJson(
    mut env: JNIEnv,
    _class: JClass,
    id: JString,
    name: JString,
    url: JString,
    emoji: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let tab = core::Tab {
            id: get_string(env, &id)?,
            name: get_string(env, &name)?,
            url: get_string(env, &url)?,
            emoji: optional_string(env, &emoji)?.filter(|e| !e.is_empty()),
        };
        Ok(tab.to_json().to_string())
    })
}

/// Validate one tab JSON object and return its canonical form.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_tabFromJson(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let text = get_string(env, &json)?;
        let value: Value =
            serde_json::from_str(&text).map_err(|e| format!("JSONException: {e}"))?;
        let tab = core::Tab::from_json(&value)?;
        Ok(tab.to_json().to_string())
    })
}

/// Parse saved `tabs_list` JSON (null → default tabs) and return the canonical JSON array.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_tabsFromJson(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let tabs = if json.is_null() {
            core::default_tabs()
        } else {
            let s = get_string(env, &json)?;
            core::parse_tabs_array(&s)?
        };
        Ok(core::tabs_to_json_string(&tabs))
    })
}

/// Parse a JSON array of tabs and return its canonical JSON string.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_tabsToJson(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let tabs = tabs_from_str(env, &json)?;
        Ok(core::tabs_to_json_string(&tabs))
    })
}

/// Add a tab. Returns `{"ok":true,"tab":{...},"tabs":[...]}` or `{"ok":false,"error":"invalid"|"duplicate"}`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_addTab(
    mut env: JNIEnv,
    _class: JClass,
    tabs_json: JString,
    name: JString,
    url: JString,
    emoji: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let mut tabs = tabs_from_str(env, &tabs_json)?;
        let name = get_string(env, &name)?;
        let url = get_string(env, &url)?;
        let emoji = optional_string(env, &emoji)?;
        let out = match core::add_tab(&mut tabs, &name, &url, emoji.as_deref()) {
            core::AddTabResult::Added(tab) => {
                json!({"ok": true, "tab": tab.to_json(), "tabs": tabs_array(&tabs)})
            }
            core::AddTabResult::InvalidInput => json!({"ok": false, "error": "invalid"}),
            core::AddTabResult::DuplicateUrl => json!({"ok": false, "error": "duplicate"}),
        };
        Ok(out.to_string())
    })
}

/// Edit a tab. Returns `{"ok":true,"tab":{...},"urlChanged":bool,"tabs":[...]}` or
/// `{"ok":false,"error":"invalid"|"duplicate"}`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_editTab(
    mut env: JNIEnv,
    _class: JClass,
    tabs_json: JString,
    index: jint,
    name: JString,
    url: JString,
    emoji: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let mut tabs = tabs_from_str(env, &tabs_json)?;
        let name = get_string(env, &name)?;
        let url = get_string(env, &url)?;
        let emoji = optional_string(env, &emoji)?;
        let out = if index < 0 {
            json!({"ok": false, "error": "invalid"})
        } else {
            match core::edit_tab(&mut tabs, index as usize, &name, &url, emoji.as_deref()) {
                core::EditTabResult::Updated { tab, url_changed } => json!({
                    "ok": true,
                    "tab": tab.to_json(),
                    "urlChanged": url_changed,
                    "tabs": tabs_array(&tabs),
                }),
                core::EditTabResult::InvalidInput => json!({"ok": false, "error": "invalid"}),
                core::EditTabResult::DuplicateUrl => json!({"ok": false, "error": "duplicate"}),
            }
        };
        Ok(out.to_string())
    })
}

/// Delete a tab. Returns `{"ok":true,"tabs":[...],"nextActiveTabId":string|null}` or `{"ok":false,"error":"last"|"notFound"}`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_deleteTab(
    mut env: JNIEnv,
    _class: JClass,
    tabs_json: JString,
    index: jint,
    current_tab_id: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let mut tabs = tabs_from_str(env, &tabs_json)?;
        let current = optional_string(env, &current_tab_id)?;
        let out = if index < 0 {
            json!({"ok": false, "error": "notFound"})
        } else {
            match core::delete_tab(&mut tabs, index as usize, current.as_deref()) {
                core::DeleteTabResult::Deleted { next_active_tab_id } => json!({
                    "ok": true,
                    "tabs": tabs_array(&tabs),
                    "nextActiveTabId": next_active_tab_id,
                }),
                core::DeleteTabResult::LastTab => json!({"ok": false, "error": "last"}),
                core::DeleteTabResult::NotFound => json!({"ok": false, "error": "notFound"}),
            }
        };
        Ok(out.to_string())
    })
}

/// Move a tab. Returns `{"ok":true,"tabs":[...],"newIndex":n}` or `{"ok":false,"error":"outOfRange"}`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_moveTab(
    mut env: JNIEnv,
    _class: JClass,
    tabs_json: JString,
    index: jint,
    direction: jint,
) -> jstring {
    string_result(&mut env, |env| {
        let mut tabs = tabs_from_str(env, &tabs_json)?;
        let out = if index < 0 {
            json!({"ok": false, "error": "outOfRange"})
        } else {
            match core::move_tab(&mut tabs, index as usize, direction as i64) {
                Some(new_index) => json!({
                    "ok": true,
                    "tabs": tabs_array(&tabs),
                    "newIndex": new_index,
                }),
                None => json!({"ok": false, "error": "outOfRange"}),
            }
        };
        Ok(out.to_string())
    })
}

/// Decode a `data:` URL's payload (base64 or percent-encoded); throws on bad base64.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_decodeDataUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jobject {
    object_result(&mut env, |env| {
        let result = get_string(env, &url).and_then(|u| core::decode_data_url(&u));
        match result {
            Ok(bytes) => match env.byte_array_from_slice(&bytes) {
                Ok(arr) => arr.into_raw(),
                Err(e) => {
                    let _ = env.throw_new("java/lang/RuntimeException", format!("JNI error: {e}"));
                    std::ptr::null_mut()
                }
            },
            Err(e) => {
                let _ = env.throw_new("java/lang/IllegalArgumentException", e);
                std::ptr::null_mut()
            }
        }
    })
}

/// `{"url","host","port","reachable","latencyMs"|null,"httpStatus"|null,"error"|null}`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_checkUrlHealth(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    timeout_ms: jint,
) -> jstring {
    string_result(&mut env, |env| {
        let u = get_string(env, &url)?;
        let status = core::health::check_url_health(&u, timeout_ms);
        Ok(status.to_json().to_string())
    })
}

/// Array of health objects (same shape plus `tabId` and `name`), in input order.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_checkTabsHealth(
    mut env: JNIEnv,
    _class: JClass,
    tabs_json: JString,
    timeout_ms: jint,
) -> jstring {
    string_result(&mut env, |env| {
        let tabs = tabs_from_str(env, &tabs_json)?;
        let results = core::health::check_tabs_health(&tabs, timeout_ms);
        let array = Value::Array(results.iter().map(|r| r.to_json()).collect());
        Ok(array.to_string())
    })
}

/// Array of `{"host","port","url","name","emoji","latencyMs","httpStatus","title","server","alreadyAdded"}`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_scanPorts(
    mut env: JNIEnv,
    _class: JClass,
    hosts_json: JString,
    ports_json: JString,
    existing_urls_json: JString,
    timeout_ms: jint,
) -> jstring {
    string_result(&mut env, |env| {
        let hosts = optional_string(env, &hosts_json)?;
        let ports = optional_string(env, &ports_json)?;
        let existing = optional_string(env, &existing_urls_json)?;
        let services = core::health::scan_ports(
            hosts.as_deref(),
            ports.as_deref(),
            existing.as_deref(),
            timeout_ms,
        );
        let array = Value::Array(services.iter().map(|s| s.to_json()).collect());
        Ok(array.to_string())
    })
}

/// True only when `url`'s host is a configured tab host or a local/private host.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_isAllowedDownloadHost(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    tabs_json: JString,
) -> jboolean {
    let body =
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<bool, String> {
            if url.is_null() {
                return Ok(false);
            }
            let u = get_string(&mut env, &url)?;
            let tabs = optional_string(&mut env, &tabs_json)?;
            Ok(core::is_allowed_download_host(&u, tabs.as_deref()))
        }));
    match body {
        Ok(Ok(true)) => JNI_TRUE,
        Ok(Ok(false)) => JNI_FALSE,
        Ok(Err(e)) => {
            let _ = env.throw_new("java/lang/RuntimeException", e);
            JNI_FALSE
        }
        Err(payload) => {
            let msg = format!("Rust panic: {}", panic_message(payload.as_ref()));
            let _ = env.throw_new("java/lang/RuntimeException", msg);
            JNI_FALSE
        }
    }
}

/// `{"mime":str,"isBase64":bool}` for a `data:` URL.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_parseDataUrlMeta(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let u = get_string(env, &url)?;
        let (mime, is_base64) = core::parse_data_url_meta(&u);
        Ok(json!({"mime": mime, "isBase64": is_base64}).to_string())
    })
}

/// MIME types the file picker may use: `["*/*"]` whenever the input cannot be
/// fully understood, so a file is never grayed out.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_resolveAcceptTypes(
    mut env: JNIEnv,
    _class: JClass,
    raw_json: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let raw = get_string(env, &raw_json)?;
        let parsed: Value =
            serde_json::from_str(&raw).map_err(|e| format!("JSONException: {e}"))?;
        let mut inputs: Vec<String> = Vec::new();
        match parsed {
            Value::Array(items) => {
                for item in items {
                    match item {
                        Value::String(s) => inputs.push(s),
                        Value::Null => inputs.push(String::new()),
                        other => inputs.push(other.to_string()),
                    }
                }
            }
            Value::String(s) => inputs.push(s),
            Value::Null => {}
            _ => return Err("JSONException: expected a string array".to_string()),
        }
        Ok(
            serde_json::to_string(&core::transfer::resolve_accept_types(&inputs))
                .unwrap_or_else(|_| "[\"*/*\"]".to_string()),
        )
    })
}

/// Whether a resolved accept list may be handed to `ACTION_OPEN_DOCUMENT`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_isSafePickerFilter(
    mut env: JNIEnv,
    _class: JClass,
    resolved_json: JString,
) -> jboolean {
    let body =
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<bool, String> {
            let raw = get_string(&mut env, &resolved_json)?;
            let parsed: Value =
                serde_json::from_str(&raw).map_err(|e| format!("JSONException: {e}"))?;
            let mut list: Vec<String> = Vec::new();
            if let Value::Array(items) = parsed {
                for item in items {
                    if let Value::String(s) = item {
                        list.push(s);
                    }
                }
            }
            Ok(core::transfer::is_safe_picker_filter(&list))
        }));
    match body {
        Ok(Ok(v)) => {
            if v {
                JNI_TRUE
            } else {
                JNI_FALSE
            }
        }
        Ok(Err(e)) => {
            let _ = env.throw_new("java/lang/RuntimeException", e);
            JNI_FALSE
        }
        Err(_) => JNI_FALSE,
    }
}

/// Make a display name safe to write to Downloads.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_sanitizeFilename(
    mut env: JNIEnv,
    _class: JClass,
    name: JString,
    mime: JString,
    fallback: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let raw_name = if name.is_null() {
            String::new()
        } else {
            get_string(env, &name)?
        };
        let raw_mime = if mime.is_null() {
            None
        } else {
            Some(get_string(env, &mime)?).filter(|m| !m.is_empty())
        };
        let raw_fallback = if fallback.is_null() {
            "download".to_string()
        } else {
            get_string(env, &fallback)?
        };
        Ok(core::transfer::sanitize_filename(
            &raw_name,
            raw_mime.as_deref(),
            &raw_fallback,
        ))
    })
}

/// Filename from a `Content-Disposition` header, or null when it has none.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_parseContentDispositionFilename(
    mut env: JNIEnv,
    _class: JClass,
    header: JString,
) -> jstring {
    string_result(&mut env, |env| {
        if header.is_null() {
            return Ok(String::new());
        }
        let raw = get_string(env, &header)?;
        Ok(core::transfer::parse_content_disposition_filename(&raw).unwrap_or_default())
    })
}

/// Normalize an `http(s)` URL to its origin, or return `""` when invalid.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_normalizeOrigin(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    string_result(&mut env, |env| {
        let u = get_string(env, &url)?;
        Ok(core::notify::normalize_origin(&u).unwrap_or_default())
    })
}

/// Sanitize notification text and truncate to `max_chars` Unicode scalar values.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_sanitizeNotificationText(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
    max_chars: jint,
) -> jstring {
    string_result(&mut env, |env| {
        let raw = if text.is_null() {
            String::new()
        } else {
            get_string(env, &text)?
        };
        let limit = if max_chars < 0 { 0 } else { max_chars as usize };
        Ok(core::notify::sanitize_notification_text(&raw, limit))
    })
}

/// Deterministic notification ID from origin + optional tag / fallback sequence.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_notificationIdFor(
    mut env: JNIEnv,
    _class: JClass,
    origin: JString,
    tag: JString,
    fallback_seq: jint,
) -> jint {
    let body = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<i32, String> {
        let origin_s = get_string(&mut env, &origin)?;
        let tag_s = optional_string(&mut env, &tag)?;
        let seq = if fallback_seq < 0 {
            0
        } else {
            fallback_seq as u64
        };
        Ok(core::notify::notification_id_for(
            &origin_s,
            tag_s.as_deref(),
            seq,
        ))
    }));
    match body {
        Ok(Ok(v)) => v,
        Ok(Err(e)) => {
            let _ = env.throw_new("java/lang/RuntimeException", e);
            0
        }
        Err(payload) => {
            let msg = format!("Rust panic: {}", panic_message(payload.as_ref()));
            let _ = env.throw_new("java/lang/RuntimeException", msg);
            0
        }
    }
}

/// Validate and sanitize a notification payload; returns `{"ok":...}` JSON.
/// On rejection returns `{"ok":false,"error":"..."}`.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_prepareNotificationPayload(
    mut env: JNIEnv,
    _class: JClass,
    origin: JString,
    permission_state: JString,
    title: JString,
    body: JString,
    tag: JString,
    fallback_seq: jint,
) -> jstring {
    string_result(&mut env, |env| {
        let origin_s = get_string(env, &origin)?;
        let state_s = get_string(env, &permission_state)?;
        let title_s = if title.is_null() {
            String::new()
        } else {
            get_string(env, &title)?
        };
        let body_s = if body.is_null() {
            String::new()
        } else {
            get_string(env, &body)?
        };
        let tag_s = optional_string(env, &tag)?;
        let seq = if fallback_seq < 0 {
            0
        } else {
            fallback_seq as u64
        };
        let out = match core::notify::prepare_notification_payload(
            &origin_s,
            &state_s,
            &title_s,
            &body_s,
            tag_s.as_deref(),
            seq,
        ) {
            Ok(p) => {
                json!({"ok": true, "notifId": p.notif_id, "origin": p.origin, "title": p.title, "body": p.body, "tag": p.tag})
            }
            Err(e) => json!({"ok": false, "error": e}),
        };
        Ok(out.to_string())
    })
}
