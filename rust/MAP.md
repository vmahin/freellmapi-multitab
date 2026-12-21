# Port map: freellmapi-multitab

Goal: a pure Rust core (`rust/freellmapi-core`) for everything in the Android app that is not
Android UI, reached from Kotlin through JNI (`rust/freellmapi-core-jni`). The Kotlin UI, WebView,
lifecycle, intents and storage stay in Kotlin: `android.*` and AndroidX have no Rust equivalent
(`rust-anything analyze` reports the unit as **blocked** for that reason).

## Units

| Unit | Source | State | Rust | Notes |
| --- | --- | --- | --- | --- |
| Tab model + JSON | `Tab.kt` | done | `freellmapi-core::Tab` | key order `id, name, url, emoji`; `emoji` empty → none |
| Tab store format + defaults | `TabManager.kt` | done | `default_tabs`, `parse_tabs`, `tabs_to_json` | `tabs_list` JSON, `last_active_tab_id` stays in prefs |
| URL normalization | `MainActivity.normalizeUrl` | done | `normalize_url` | local hosts → `http://`, otherwise `https://` |
| Add / edit tab rules | `MainActivity.show*TabDialogInternal` | done | `add_tab`, `edit_tab` | trim, normalize, duplicate URL reject, reload on URL change |
| Delete / move tab rules | `MainActivity.confirmDeleteTabInternal`, `moveTab` | done | `delete_tab`, `move_tab` | last tab guard; next active tab = first remaining |
| Initial tab | `MainActivity.onCreate` | done | `initial_tab_id` | last active if it still exists, else first |
| Data URL decode | `MainActivity.saveDataUrl` | done | `decode_data_url` | base64 payload after the first comma, whitespace ignored |
| UI, WebView, drawers, dialogs, downloads, file pickers, insets | `MainActivity.kt`, `GlassDialog.kt`, `MeshBackgroundView.kt`, `ShimmerView.kt` | kept in Kotlin | — | Android platform: no Rust equivalent |

## Verification

- `cargo test --workspace` — 11 core tests (defaults, JSON round-trip/order, URL cases, add/edit/
  delete/move rules, initial tab, data URL).
- `cargo clippy --workspace --all-targets -- -D warnings` — clean.
- JNI smoke test: compiled `RustCore.kt` + a Kotlin harness with `kotlinc`, loaded the host `.so`
  with `-Djava.library.path`, every entry point returned the expected value.
- `cargo check -p freellmapi-core-jni --target aarch64-linux-android` — compiles for Android.
- Differential check (`rust/differential/`): the original Kotlin rules and the Rust core agree on
  every comparison (37 URL forms, plus add/edit/delete/move sweeps over four tab lists,
  0 differences).
- APK: built in CI (`.github/workflows/build.yml`), which installs NDK `28.0.13004108`,
  `cargo-ndk`, builds the `.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64` into
  `app/src/main/jniLibs`, then runs `./gradlew assembleDebug`. Not built on this machine: no
  Android SDK/NDK here.