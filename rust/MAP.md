# Port map: freellmapi-multitab

Goal: a pure Rust core (`rust/freellmapi-core`) for everything in the Android app that is not
Android UI, reached from Kotlin through JNI (`rust/freellmapi-core-jni`). The Kotlin UI, WebView,
lifecycle, intents and storage stay in Kotlin: `android.*` and AndroidX have no Rust equivalent
(`rust-anything analyze` reports the unit as **blocked** for that reason).

## Units

| Unit | Source | State | Rust | Notes |
| --- | --- | --- | --- | --- |
| Tab model + JSON | `Tab.kt` | done | `freellmapi-core::Tab` | key order `id, name, url, emoji`; `emoji` empty → none |
| Tab store format + defaults | `TabManager.kt` | done | `default_tabs`, `parse_tabs`, `tabs_to_json` | defaults `172.28.2.2:3001/models/chat` and `:3002`; `last_active_tab_id` stays in prefs |
| URL normalization | `MainActivity.normalizeUrl` (v1.2) | done | `normalize_url` | trim, empty → `""`, scheme lowercasing, disallowed schemes, exact local detection |
| Add / edit tab rules | `MainActivity.show*TabDialogInternal` (v1.2) | done | `add_tab`, `edit_tab` | validate before normalize, duplicate excluding self, blank emoji → none, reload on URL change |
| Delete / move tab rules | `MainActivity.confirmDeleteTabInternal`, `moveTab` | done | `delete_tab`, `move_tab` | last tab guard; next active tab = first remaining |
| Initial tab | `MainActivity.onCreate` | done | `initial_tab_id` | last active if it still exists, else first |
| Data URL decode + meta | `MainActivity.saveDataUrl`, `UrlRules.parseDataUrlMeta` | done | `decode_data_url`, `parse_data_url_meta` | base64 payload or percent-decoded text (`+` literal); `{"mime","isBase64"}` |
| Download host policy | `MainActivity` Saver bridge | done | `is_allowed_download_host` | local/private host or configured tab host; fail-closed |
| Health checks | `Health.kt` / `CoreBridge.kt` | done | `health::check_url_health`, `health::check_tabs_health` | TCP + `HEAD /` for http, timeout clamp 200..=5000, max 8 workers, input order |
| Port scanner | `PortScanner.kt` / `PortScannerDialog.kt` | done | `health::scan_ports` | defaults + caps, HTTP probe, service naming heuristics, `alreadyAdded`, host-priority sort |
| UI, WebView, drawers, dialogs, downloads, file pickers, insets | `MainActivity.kt`, `GlassDialog.kt`, `MeshBackgroundView.kt`, `ShimmerView.kt`, `PortScannerDialog.kt` | kept in Kotlin | — | Android platform: no Rust equivalent |

## JNI entry points (`com.freellmapi.multitab.RustCore`)

`normalizeUrl`, `tabToJson`, `tabFromJson`, `tabsFromJson`, `tabsToJson`, `addTab`, `editTab`,
`deleteTab`, `moveTab`, `decodeDataUrl`, `checkUrlHealth`, `checkTabsHealth`, `scanPorts`,
`isAllowedDownloadHost`, `parseDataUrlMeta`. All are panic-guarded (`catch_unwind` →
`RuntimeException`).

## Verification

- `cargo test --workspace` — 27 core tests (defaults, JSON round-trip/order, URL normalize cases,
  URL validation, add/edit/delete/move rules, initial tab, data URL decode/meta, download host
  policy, health checks with local `TcpListener`, port scan with local HTTP server, naming
  heuristics, caps, sorting).
- `cargo fmt --all -- --check` — clean; `cargo clippy --workspace --all-targets -- -D warnings` —
  clean.
- JNI exports: `nm -D target/debug/libfreellmapi_core_jni.so` lists all 15
  `Java_com_freellmapi_multitab_RustCore_*` symbols.
- Differential check (`rust/differential/`): v1.2 Kotlin rules (`Original.kt`) and the Rust core
  agree across 63 URL forms plus add/edit/delete/move sweeps over four tab lists; `failures=0`.
- APK: built in CI (`.github/workflows/build.yml`), which installs NDK `28.0.13004108`,
  `cargo-ndk`, builds the `.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64` into
  `app/src/main/jniLibs`, then runs `./gradlew assembleDebug`. Not built on this machine: no
  Android SDK/NDK here.
