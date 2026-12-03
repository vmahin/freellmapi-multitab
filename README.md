# FreeLLM Multi

A lightweight Android app that wraps two local web UIs into a single tabbed interface with a drawer sidebar.

## Features

- **Two WebView tabs**, fully persistent (no reload on switch):
  - **Chat** — `http://localhost:5173/models/chat` (FreeLLM web client)
  - **CloudCLI** — `http://localhost:4001/` (CloudCLI UI)
- **Drawer sidebar** with icons — tap or edge-swipe to open, switches tabs instantly
- **Safe system-bar insets** — content never renders under the status bar or navigation bar, even on Android 15+ (edge-to-edge enforcement opt-out + runtime padding fallback)
- **Keyboard-aware layout** — `adjustResize` + IME inset handling + auto `scrollIntoView` so chat inputs stay visible
- **File upload** — `<input type="file">` opens the device file picker (Storage Access Framework, no permissions needed)
- **File download** — normal URLs via `DownloadManager`; `blob:` and `data:` URLs fetched in-page and saved via MediaStore (API 29+) or legacy public Downloads (API 26–28)
- **Error page with Retry** — when the dev server is unreachable, shows a dark error screen with a working Retry button
- **Toolbar Reload** — reloads the current page, or re-requests the real URL if on the error page
- **Back navigation** — WebView history → close drawer → exit
- **Rotation-safe** — tab index, WebView state, and error flags survive config changes

## Requirements

**Both local servers must be running on the same device** before launching the app:
- FreeLLM Chat server at `http://localhost:5173/models/chat`
- CloudCLI UI server at `http://localhost:4001/`

If the servers aren't reachable, the app will show an error page with a Retry button.

## Build

```bash
# From the project root
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
./gradlew assembleDebug --no-daemon
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

### On-device ARM64 notes

- This project is built on an ARM64 Android device (phone) using a Droidspaces container.
- The Android SDK lives at `/home/dev/android/sdk`.
- `local.properties` points to it: `sdk.dir=/home/dev/android/sdk`
- The ARM64 `aapt2` override is set globally in `~/.gradle/gradle.properties`:
  ```
  android.aapt2FromMavenOverride=/home/dev/android/sdk/build-tools/35.0.0/aapt2
  ```
  **Do not override** it in the project's `gradle.properties`.

## Install

```bash
# Via adb
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Or copy the APK to the device and install via a file manager
```

## Known Limitations

- **No remote access** — the WebViews load `localhost` URLs, so the servers must run on the same device. A phone on Wi-Fi cannot reach a laptop's `localhost`.
- **No adb/emulator in the build environment** — the APK is verified with `aapt2 dump badging` and `apksigner verify`, but not launched at build time.
- **No HTTPS** — dev servers use plain HTTP; `network_security_config.xml` permits cleartext only for `localhost` / `127.0.0.1`.
- **Single-process WebView** — both tabs share the same process; a crash in one could affect the other (rare on modern WebView).
- **ARM64 only** — the Gradle configuration pins the ARM64 `aapt2`; x86 builds would need the override removed.

## License

MIT — see [LICENSE](LICENSE).# CI trigger
