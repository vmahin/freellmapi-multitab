# Build

Pure Rust core for the FreeLLM MultiTab Android app. It ports the non-Android logic (tabs, JSON,
URL normalization, add/edit/delete/move rules, data URL decode) and exposes it through JNI.

## Local checks

```sh
cd rust
cargo test --workspace
cargo clippy --workspace --all-targets -- -D warnings
cargo fmt --all -- --check
```

## Build the Android `.so`

Requires the Android NDK (`ANDROID_NDK_HOME`) and `cargo-ndk`, plus the Rust Android targets:

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --locked

cd rust
cargo ndk \
  -t aarch64-linux-android \
  -t armv7-linux-androideabi \
  -t x86_64-linux-android \
  -o ../app/src/main/jniLibs \
  build -p freellmapi-core-jni --release
```

Then build the APK: `./gradlew assembleDebug`.

CI (`.github/workflows/build.yml`, `release.yml`) runs both steps. The Kotlin side
(`app/src/main/java/com/freellmapi/multitab/RustCore.kt`) falls back to the original Kotlin
implementation when the native library is missing.

## Layout

- `freellmapi-core/` — pure library, no Android dependency; `src/lib.rs` holds the port and its tests.
- `freellmapi-core-jni/` — `cdylib`, JNI entry points for `com.freellmapi.multitab.RustCore`.

See `MAP.md`, `DECISIONS.md`, `GLOSSARY.md` and `RULES.md`.