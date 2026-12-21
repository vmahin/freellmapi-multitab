# Decisions

## ADR-001: Port the pure core to Rust, keep the Android UI in Kotlin
Status: accepted (2026-12-21)
Context: `rust-anything analyze --whole-app` reports the single Kotlin unit as blocked:
`android.Manifest` (and every `android.*` / AndroidX package) has no Rust equivalent; only
`org.json` maps to a crate (`serde_json`).
Decision: `rust/freellmapi-core` holds the portable logic (tab model and JSON, defaults, URL
normalization, add/edit/delete/move rules, initial tab, data URL decode, health checks, port
scanner, download host policy). `rust/freellmapi-core-jni` exposes it through JNI; the Kotlin app
calls it from `RustCore.kt` / `CoreBridge.kt`.
Consequences: the app stays an Android app; the port is the behavior, not the platform. UI,
WebView, lifecycle, dialogs and storage are out of scope.

## ADR-002: Behavior stays byte-identical to the Kotlin original
Status: accepted (2026-12-21); clauses marked below superseded by ADR-005
Context: recordings and unit tests must match what the shipped Kotlin code does, quirks included.
Decision: keep the Kotlin semantics exactly:
- `Tab.toJson` key order `id, name, url, emoji`, emoji written as `""` when absent.
- `Tab.fromJson`: required `id`, `name`, `url`; `emoji` missing or empty → `null`.
- `normalizeUrl` adds `http://` for `localhost*`, `127.0.0.1*` and `^[0-9.]+(?::[0-9]+)?$`
  (first path segment, ASCII digits only), otherwise `https://`.
  **Superseded by ADR-005**: v1.2 trims, maps empty to `""`, lowercases explicit
  `http://`/`https://` schemes, rejects other schemes, and detects local hosts exactly
  (`localhost[:port]`, dotted-quad IPv4 `0..=255`, bracketed IPv6, `*.local`).
- Add: trim name/url/emoji, normalize the URL, reject an empty name or URL and a duplicate URL.
  **Extended by ADR-005**: scheme-only and disallowed-scheme URLs are invalid; blank emoji → none.
- Edit: normalize the URL *before* the emptiness check (so an empty field becomes `https://`),
  and keep the same tab `id`.
  **Superseded by ADR-005**: validation (empty, scheme-only, disallowed scheme) happens before
  normalization, duplicate URLs are checked against all other tabs, and the `https://` quirk is
  gone.
- Delete: refuse when one tab remains; the next active tab is the first remaining tab.
- Move: `index + direction` must be in range.
- Initial tab: the last active id if it still exists, else the first tab.
- Data URL: decode the base64 payload after the first comma, ignoring whitespace.
  **Extended by ADR-005**: non-base64 `data:` URLs are percent-decoded (`+` literal); metadata
  (`mime`, `isBase64`) is parsed.
Consequences: a changed Kotlin behavior needs the same change here, with a test.

## ADR-003: JNI over a string/JSON boundary
Status: accepted (2026-12-21); extended by ADR-005
Context: the Kotlin side must not depend on generated bindings, and errors must not abort the app.
Decision: every JNI entry takes and returns `String` (JSON for structured data), `ByteArray` for
bytes, or `Boolean` for the download host check; failures throw `java/lang/RuntimeException` (or
`IllegalArgumentException` for base64). Every entry point is wrapped in
`std::panic::catch_unwind(AssertUnwindSafe)` so a Rust panic becomes a Java `RuntimeException`
instead of unwinding across the FFI boundary.
Consequences: no `jni`-level cache of Java objects, no Android types across the boundary.

## ADR-004: Kotlin keeps a no-native fallback
Status: accepted (2026-12-21)
Context: an APK built without the `.so` (e.g. a plain `gradlew assembleDebug` on a machine without
the Rust build step) must still work.
Decision: `RustCore.available` is set by `System.loadLibrary` in a `try/catch`; every call site
falls back to the original Kotlin implementation on any failure.
Consequences: CI must build the `.so` before Gradle (both workflows do); the fallback is dead code
in a properly built APK.

## ADR-005: v1.2 behavior fixes, health scanner, download host policy
Status: accepted (2026-12-21)
Context: v1.1 shipped the pure port with defaults pointing at `localhost:5173` / `localhost:4001`,
the original `normalizeUrl` heuristics, and only the tab/JSON/data-URL entry points. The app runs
in a container/LAN setup where the dev servers live at `172.28.2.2`, and it needs in-app service
discovery, tab health checks, and a safe download boundary.
Decision:
- Defaults: Chat `http://172.28.2.2:3001/models/chat` (💬), CloudCLI `http://172.28.2.2:3002` (☁️).
- URL normalization v1.2: trim; empty → `""`; explicit `http://`/`https://` lowercased in the
  scheme prefix only; disallowed schemes returned unchanged and rejected by validation; exact local
  host detection (case-insensitive `localhost[:port]`, dotted-quad IPv4 with octets `0..=255`,
  bracketed IPv6, `*.local`); scheme-only (`http://`, `https://`) rejected; `localhostfoo` is not
  local.
- Add/edit v1.2: validate before normalization in edit (no `https://` quirk); duplicate check
  excludes the edited tab; blank emoji → none; edit returns `"duplicate"` as well as `"invalid"`.
- Data URLs: non-base64 `data:` payloads percent-decode `%XX` only (`+` stays literal);
  `parseDataUrlMeta` returns `{"mime","isBase64"}`.
- Download host policy: `isAllowedDownloadHost` allows local/private hosts or hosts of configured
  tabs, fail-closed on parse errors. Android's `network_security_config.xml` restricts cleartext
  HTTP to the same local/private hosts.
- Health checks (`health.rs`, std only): `check_url_health` and `check_tabs_health` (concurrent,
  max 8 threads, input order, `tabId`/`name` attached). TCP connect timeout clamped 200..=5000 ms
  (default 1200); `http://` adds a best-effort `HEAD /` with 800 ms read timeout; error tokens
  `connection_refused`, `timeout`, `dns_error`, `network_unreachable`, `invalid_url`.
- Port scanner (`health.rs`, std only): `scan_ports` with default hosts
  `172.28.2.2, 127.0.0.1, 172.28.1.7` and default ports
  `3000,3001,3002,3003,3004,3005,4000,4001,5000,5173,7860,8000,8080,8081,8888,9000,9443,11434`,
  caps 8 hosts / 64 ports, timeout clamped 150..=2000 ms (default 450), max 16 workers; HTTP `GET`
  probe for status/title/Server; naming heuristics for FreeLLMAPI Chat, CloudCLI, Portainer,
  Ollama, generic title or `Service :<port>`; `alreadyAdded` by normalized `host:port`; sort by
  host priority then port.
- Release profile: `opt-level = "z"`, `lto = true`, `codegen-units = 1`, `strip = true` (no
  `panic = "abort"`, so `catch_unwind` keeps working).
Consequences: ADR-002's normalize/edit/data-URL quirks are superseded or extended as annotated;
the Kotlin fallback (`UrlRules.kt`, `Health.kt`, `PortScanner.kt`) mirrors these rules.
