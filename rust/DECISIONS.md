# Decisions

## ADR-001: Port the pure core to Rust, keep the Android UI in Kotlin
Status: accepted (2026-12-21)
Context: `rust-anything analyze --whole-app` reports the single Kotlin unit as blocked:
`android.Manifest` (and every `android.*` / AndroidX package) has no Rust equivalent; only
`org.json` maps to a crate (`serde_json`).
Decision: `rust/freellmapi-core` holds the portable logic (tab model and JSON, defaults, URL
normalization, add/edit/delete/move rules, initial tab, data URL decode).
`rust/freellmapi-core-jni` exposes it through JNI; the Kotlin app calls it from `RustCore.kt`.
Consequences: the app stays an Android app; the port is the behavior, not the platform. UI,
WebView, lifecycle, dialogs and storage are out of scope.

## ADR-002: Behavior stays byte-identical to the Kotlin original
Status: accepted (2026-12-21)
Context: recordings and unit tests must match what the shipped Kotlin code does, quirks included.
Decision: keep the Kotlin semantics exactly:
- `Tab.toJson` key order `id, name, url, emoji`, emoji written as `""` when absent.
- `Tab.fromJson`: required `id`, `name`, `url`; `emoji` missing or empty → `null`.
- `normalizeUrl` adds `http://` for `localhost*`, `127.0.0.1*` and `^[0-9.]+(?::[0-9]+)?$`
  (first path segment, ASCII digits only), otherwise `https://`.
- Add: trim name/url/emoji, normalize the URL, reject an empty name or URL and a duplicate URL.
- Edit: normalize the URL *before* the emptiness check (so an empty field becomes `https://`),
  and keep the same tab `id`.
- Delete: refuse when one tab remains; the next active tab is the first remaining tab.
- Move: `index + direction` must be in range.
- Initial tab: the last active id if it still exists, else the first tab.
- Data URL: decode the base64 payload after the first comma, ignoring whitespace.
Consequences: a changed Kotlin behavior needs the same change here, with a test.

## ADR-003: JNI over a string/JSON boundary
Status: accepted (2026-12-21)
Context: the Kotlin side must not depend on generated bindings, and errors must not abort the app.
Decision: every JNI entry takes and returns `String` (JSON for structured data) or `ByteArray`
for bytes; failures throw `java/lang/RuntimeException` (or `IllegalArgumentException` for base64).
Consequences: no `jni`-level cache of Java objects, no Android types across the boundary.

## ADR-004: Kotlin keeps a no-native fallback
Status: accepted (2026-12-21)
Context: an APK built without the `.so` (e.g. a plain `gradlew assembleDebug` on a machine without
the Rust build step) must still work.
Decision: `RustCore.available` is set by `System.loadLibrary` in a `try/catch`; every call site
falls back to the original Kotlin implementation on any failure.
Consequences: CI must build the `.so` before Gradle (both workflows do); the fallback is dead code
in a properly built APK.