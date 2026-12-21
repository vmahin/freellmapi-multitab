# FreeLLM Multi

A lightweight, persistent multi-tab Android WebView wrapper designed for local dev servers.

## Features

- **Custom Adaptive Icon** — A unique brand logo with support for themed icons (monochrome layer) and legacy launchers.
- **Dynamic Tab Management** — Add, edit, delete, and reorder your own URLs directly from the sidebar.
  - Defaults to **Chat** (`http://172.28.2.2:3001/models/chat`) and **CloudCLI** (`http://172.28.2.2:3002`).
  - Persists your tab list and last active tab across relaunches.
- **Tab Health Checks** — The drawer shows each tab's status (online latency or an offline reason) with periodic checks.
- **Error Recovery** — Custom dark error screens with Retry, Edit URL, and Scan Ports for unreachable servers.
- **Port Scanner** — Scan hosts (default `172.28.2.2`, `127.0.0.1`, `172.28.1.7`) and common local ports (includes `3000-3005`, `4000`, `4001`, `5000`, `5173`, `7860`, `8000`, `8080`, `8081`, `8888`, `9000`, `9443`, `11434`). Discovered services get sensible names/icons (FreeLLMAPI Chat, CloudCLI, Portainer, Ollama, or the page title), show HTTP status/server, mark already-added URLs, and can be added as a tab or used to replace a tab's URL.
- **Lazy Persistence** — WebViews are created only when a tab is first opened and kept alive in the background (no reloads on switch).
- **Drawer Sidebar** — Switch tabs instantly via a material design sidebar (tap or edge-swipe).
- **Safe System-Bar Insets** — Edge-to-edge support that works even on Android 15+. Content starts below the status bar and avoids the navigation bar.
- **Keyboard-Aware Layout** — Handles the IME (keyboard) inset so chat inputs and focused elements stay visible while typing.
- **File Handling**:
  - **Upload** — Full support for `<input type="file">` via the Storage Access Framework (no permissions required).
  - **Download** — Standard URLs via `DownloadManager`; `blob:` and `data:` URLs are fetched in-page and saved to the public Downloads folder. Saves are only allowed for local/private hosts or hosts of your configured tabs.
- **Network Security** — Cleartext (`http`) is denied by default and permitted only for the hosts listed in `app/src/main/res/xml/network_security_config.xml`: `localhost`, `*.local`, `127.0.0.1`, `172.28.2.2`, `172.28.1.7`, `172.28.2.1`, `172.28.0.1`. See [Adding a LAN host](#adding-a-lan-host).
- **Rotation-Safe** — Preserves all WebView states, scroll positions, and tab order during screen rotation.

## Requirements

**The local servers must be running and reachable** (usually in a container network at `172.28.2.2`, or on the same device) before launching the app:
- FreeLLM Chat server at `http://172.28.2.2:3001/models/chat`
- CloudCLI UI server at `http://172.28.2.2:3002`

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

## Network Security: cleartext hosts

`app/src/main/res/xml/network_security_config.xml` denies cleartext (`http://`) by default and
allows it only for the domains listed there. If your servers live on a different LAN IP, add that
IP as its own `<domain>` entry inside the existing `<domain-config cleartextTrafficPermitted="true">`
block (no CIDR ranges or wildcards), then rebuild:

```xml
<domain-config cleartextTrafficPermitted="true">
    <!-- existing entries ... -->
    <domain includeSubdomains="false">192.168.1.50</domain>
</domain-config>
```

Until you add it, `http://192.168.1.50:3001` fails with `ERR_CLEARTEXT_NOT_PERMITTED` in the
WebView; the error card's Scan Ports can still probe it over TCP/HTTP to help you pick a URL.
The same hosts are the only ones allowed for `blob:`/`data:` downloads (plus local/private hosts).

## Known Limitations

- **No remote access by default** — The default tabs point at `172.28.2.2` (the container host
  alias); add your own LAN hosts to the tab list and to `network_security_config.xml`.
- **Cleartext only for listed hosts** — Dev servers use plain HTTP; cleartext is permitted only
  for the hosts in `network_security_config.xml`.
- **Single-process WebView** — All tabs share the same render process.

## License

MIT — see [LICENSE](LICENSE).
