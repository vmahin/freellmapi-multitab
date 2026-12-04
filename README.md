# FreeLLM Multi

A lightweight, persistent multi-tab Android WebView wrapper designed for local dev servers.

## Features

- **Custom Adaptive Icon** — A unique brand logo with support for themed icons (monochrome layer) and legacy launchers.
- **Dynamic Tab Management** — Add, edit, delete, and reorder your own URLs directly from the sidebar.
  - Defaults to **Chat** (`http://localhost:5173/models/chat`) and **CloudCLI** (`http://localhost:4001`).
  - Persists your tab list and last active tab across relaunches.
- **Lazy Persistence** — WebViews are created only when a tab is first opened and kept alive in the background (no reloads on switch).
- **Drawer Sidebar** — Switch tabs instantly via a material design sidebar (tap or edge-swipe).
- **Safe System-Bar Insets** — Edge-to-edge support that works even on Android 15+. Content starts below the status bar and avoids the navigation bar.
- **Keyboard-Aware Layout** — Handles the IME (keyboard) inset so chat inputs and focused elements stay visible while typing.
- **File Handling**:
  - **Upload** — Full support for `<input type="file">` via the Storage Access Framework (no permissions required).
  - **Download** — Standard URLs via `DownloadManager`; `blob:` and `data:` URLs are fetched in-page and saved to the public Downloads folder.
- **Network Security** — Configured to allow cleartext (`http`) for `localhost`, `127.0.0.1`, and user-added URLs.
- **Error Recovery** — Custom dark error screens with a native Retry button for unreachable servers.
- **Rotation-Safe** — Preserves all WebView states, scroll positions, and tab order during screen rotation.

## Requirements

**The local servers must be running on the same device** (or reachable via the shared network) before launching the app:
- FreeLLM Chat server at `http://localhost:5173/models/chat`
- CloudCLI UI server at `http://localhost:4001/`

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

- **No remote access** — The WebViews load `localhost` URLs by default; the servers must run on the same device for these to resolve.
- **Cleartext only** — Dev servers use plain HTTP; `network_security_config.xml` permits cleartext traffic.
- **Single-process WebView** — All tabs share the same render process.

## License

MIT — see [LICENSE](LICENSE).
