# Glossary

| Original (Kotlin) | Meaning | Rust |
| --- | --- | --- |
| `Tab` | one sidebar entry: id, name, url, optional emoji | `freellmapi_core::Tab` |
| `Tab.toJson` / `Tab.fromJson` | persist a tab in `tabs_list` | `Tab::to_json` / `Tab::from_json` |
| `TabManager.getTabs` | load tabs, defaulting to Chat + CloudCLI | `parse_tabs`, `default_tabs` |
| `TabManager.saveTabs` | store the tab array as JSON | `tabs_to_json`, `tabs_to_json_string` |
| `tabs_prefs` / `tabs_list` | SharedPreferences file and key | `PREFS_NAME`, `KEY_TABS_LIST` |
| `last_active_tab_id` | last shown tab, restored on launch | `KEY_LAST_ACTIVE_TAB_ID`, `initial_tab_id` |
| `normalizeUrl` | add `http://` for local hosts, `https://` otherwise | `normalize_url` |
| `showAddTabDialogInternal` | add-tab rules (trim, normalize, duplicates) | `add_tab` |
| `showEditTabDialogInternal` | edit-tab rules (keep id, reload on URL change) | `edit_tab` |
| `confirmDeleteTabInternal` | delete rules (last-tab guard, next active) | `delete_tab` |
| `moveTab` | reorder within the list | `move_tab` |
| `saveDataUrl` | decode a `data:` URL's payload (base64 or percent-encoded) | `decode_data_url`, `parse_data_url_meta` |
| `CoreBridge.checkUrlHealth` / `checkTabsHealth` | tab reachability + latency | `health::check_url_health`, `health::check_tabs_health` |
| `CoreBridge.scanPorts` | discover local services on hosts × ports | `health::scan_ports` |
| `CoreBridge.isAllowedDownloadHost` | download host allow-list | `is_allowed_download_host` |
| `RustCore` | Kotlin object holding the native declarations | `freellmapi_core_jni` entry points |