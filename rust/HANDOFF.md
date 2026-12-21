# Handoff

## State
v1.2 is implemented and verified locally on the Rust side and by typecheck on the Android side.
Nothing is committed or pushed yet.

- `rust/freellmapi-core` — pure port:
  - defaults: Chat `http://172.28.2.2:3001/models/chat` (💬), CloudCLI `http://172.28.2.2:3002` (☁️)
  - `normalize_url` v1.2 (trim, empty → `""`, scheme lowercasing, disallowed schemes, exact local
    detection, no scheme-only)
  - `add_tab`/`edit_tab` v1.2 (validate before normalize, duplicate excluding self, blank emoji →
    none)
  - `decode_data_url` (base64 or percent-decoded non-base64) and `parse_data_url_meta`
  - `parse_host_port`, `is_allowed_download_host` (local/private or configured tab host, fail-closed)
  - `health.rs`: `check_url_health`, `check_tabs_health` (≤8 workers), `scan_ports`
    (caps 8 hosts / 64 ports, ≤16 workers, naming heuristics, `alreadyAdded`, host-then-port sort)
- `rust/freellmapi-core-jni` — 15 `RustCore` entry points, each panic-guarded
  (`catch_unwind` → `RuntimeException`).
- Android:
  - `UrlRules.kt`, `Health.kt`, `PortScanner.kt`, `CoreBridge.kt`, `PortScannerDialog.kt` (new)
  - `MainActivity.kt`: per-tab error overlays with reason + Edit URL / Scan Ports, exact tab
    visibility rules, backoff retry (2/4/8/15 s), renderer-crash recovery, SSL/permission/window
    handling, download bridge on the IO executor with a shared `isDownloadAllowed` gate (50 MB cap,
    filename sanitizing), health dots with payload updates, dead code removed
  - resources: 19+5 drawables rebuilt (no gradient-in-stroke, no `bottom="200dp"` hack), clean
    `ic_cloud_off`, circular logo, wrap_content editor fields, left-anchored progress line,
    new scanner layouts, `v1.2` strings
  - security: debug-only WebView debugging, `allowBackup=false`, `usesCleartextTraffic=false`,
    cleartext restricted to the listed local/private hosts, R8 + keep rules, signing from env or
    `keystore.properties`
- CI: Rust fmt + clippy + tests before the NDK build; release fails clearly without signing secrets.

## Verification (this machine)
- `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets -- -D warnings`,
  `cargo test --workspace`: clean, 27 tests pass.
- Host release build works; `cargo check --target aarch64-linux-android` passes (linking needs the NDK).
- Differential harness (Kotlin original rules vs Rust): `failures=0`.
- JNI smoke test over a local HTTP server: health, tab health order/`tabId`/`name`, scan discovery,
  `alreadyAdded`, download-host allow/block, data-URL meta, v1.2 validation — all passed.
- Full Kotlin typecheck against the real Android 34 `android.jar` + AndroidX/Material stubs: 0 errors.
- `./gradlew assembleDebug` and the real NDK build were **not** run here (no Android SDK/NDK).

## Next
1. Run the CI build (push), install `app-debug.apk`, and check: defaults on first launch, error card
   with reason, Scan Ports from the card (replace mode), download from `172.28.2.2`, rotation.
2. If behavior differs, record the rule with `rust-anything rules` before changing code.
3. Add release signing secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`,
   `KEY_PASSWORD`) before tagging a release; otherwise the Release workflow fails by design.