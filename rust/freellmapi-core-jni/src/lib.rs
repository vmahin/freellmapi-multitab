//! JNI entry points for `com.freellmapi.multitab.RustCore`.
//!
//! Every function takes and returns plain strings (JSON for structured data)
//! so the Kotlin side stays small and the bridge carries no Android types.

use freellmapi_core as core;
use jni::objects::{JClass, JString};
use jni::sys::{jint, jobject, jstring};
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

#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_normalizeUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jstring {
    match get_string(&mut env, &url) {
        Ok(u) => new_string(&mut env, core::normalize_url(&u)),
        Err(e) => fail(&mut env, &e),
    }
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
    let result = (|| -> Result<String, String> {
        let tab = core::Tab {
            id: get_string(&mut env, &id)?,
            name: get_string(&mut env, &name)?,
            url: get_string(&mut env, &url)?,
            emoji: optional_string(&mut env, &emoji)?.filter(|e| !e.is_empty()),
        };
        Ok(tab.to_json().to_string())
    })();
    match result {
        Ok(s) => new_string(&mut env, s),
        Err(e) => fail(&mut env, &e),
    }
}

/// Validate one tab JSON object and return its canonical form.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_tabFromJson(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let text = get_string(&mut env, &json)?;
        let value: Value =
            serde_json::from_str(&text).map_err(|e| format!("JSONException: {e}"))?;
        let tab = core::Tab::from_json(&value)?;
        Ok(tab.to_json().to_string())
    })();
    match result {
        Ok(s) => new_string(&mut env, s),
        Err(e) => fail(&mut env, &e),
    }
}

/// Parse saved `tabs_list` JSON (null → default tabs) and return the canonical JSON array.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_tabsFromJson(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) -> jstring {
    let result = if json.is_null() {
        Ok(core::default_tabs())
    } else {
        get_string(&mut env, &json).and_then(|s| core::parse_tabs_array(&s))
    };
    match result {
        Ok(tabs) => new_string(&mut env, core::tabs_to_json_string(&tabs)),
        Err(e) => fail(&mut env, &e),
    }
}

/// Parse a JSON array of tabs and return its canonical JSON string.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_tabsToJson(
    mut env: JNIEnv,
    _class: JClass,
    json: JString,
) -> jstring {
    match tabs_from_str(&mut env, &json) {
        Ok(tabs) => new_string(&mut env, core::tabs_to_json_string(&tabs)),
        Err(e) => fail(&mut env, &e),
    }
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
    let result = (|| -> Result<String, String> {
        let mut tabs = tabs_from_str(&mut env, &tabs_json)?;
        let name = get_string(&mut env, &name)?;
        let url = get_string(&mut env, &url)?;
        let emoji = optional_string(&mut env, &emoji)?;
        let out = match core::add_tab(&mut tabs, &name, &url, emoji.as_deref()) {
            core::AddTabResult::Added(tab) => {
                json!({"ok": true, "tab": tab.to_json(), "tabs": tabs_array(&tabs)})
            }
            core::AddTabResult::InvalidInput => json!({"ok": false, "error": "invalid"}),
            core::AddTabResult::DuplicateUrl => json!({"ok": false, "error": "duplicate"}),
        };
        Ok(out.to_string())
    })();
    match result {
        Ok(s) => new_string(&mut env, s),
        Err(e) => fail(&mut env, &e),
    }
}

/// Edit a tab. Returns `{"ok":true,"tab":{...},"urlChanged":bool,"tabs":[...]}` or `{"ok":false,"error":"invalid"}`.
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
    let result = (|| -> Result<String, String> {
        let mut tabs = tabs_from_str(&mut env, &tabs_json)?;
        let name = get_string(&mut env, &name)?;
        let url = get_string(&mut env, &url)?;
        let emoji = optional_string(&mut env, &emoji)?;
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
            }
        };
        Ok(out.to_string())
    })();
    match result {
        Ok(s) => new_string(&mut env, s),
        Err(e) => fail(&mut env, &e),
    }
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
    let result = (|| -> Result<String, String> {
        let mut tabs = tabs_from_str(&mut env, &tabs_json)?;
        let current = optional_string(&mut env, &current_tab_id)?;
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
    })();
    match result {
        Ok(s) => new_string(&mut env, s),
        Err(e) => fail(&mut env, &e),
    }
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
    let result = (|| -> Result<String, String> {
        let mut tabs = tabs_from_str(&mut env, &tabs_json)?;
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
    })();
    match result {
        Ok(s) => new_string(&mut env, s),
        Err(e) => fail(&mut env, &e),
    }
}

/// Decode a `data:` URL's base64 payload; throws on invalid base64.
#[no_mangle]
pub extern "system" fn Java_com_freellmapi_multitab_RustCore_decodeDataUrl(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
) -> jobject {
    let result = get_string(&mut env, &url).and_then(|u| core::decode_data_url(&u));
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
}
