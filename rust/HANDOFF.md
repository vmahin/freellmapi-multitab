# Differential check: Kotlin original vs Rust core

`Original.kt` holds verbatim copies of the original Kotlin rules (`normalizeUrl`, add, edit,
delete, move). `Diff.kt` runs them and the Rust core (`app/src/main/java/com/freellmapi/multitab/RustCore.kt`)
over several hundred input combinations and reports any difference.

The last run: **0 differences** over 37 URL forms, 4 tab-list seeds, and every name / emoji /
index / direction in the harness.

## Run it

Needs `kotlinc` (2.0.21 was used), a JVM, the real `org.json` jar, and the host build of the
native library.

```sh
# 1. Build the JNI library for the host.
cargo build -p freellmapi-core-jni

# 2. Fetch the real org.json (the Android app's JSON library).
curl -sSLo /tmp/json.jar https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar

# 3. A tiny android.content stub (TabManager's only Android import).
mkdir -p /tmp/androidstub && cd /tmp/androidstub
cat > Context.kt <<'EOF'
package android.content
interface SharedPreferences {
    fun getString(k: String, d: String?): String?
    fun edit(): Editor
    interface Editor { fun putString(k: String, v: String?): Editor; fun apply() }
}
open class Context {
    companion object { const val MODE_PRIVATE = 0 }
    open fun getSharedPreferences(name: String, mode: Int): SharedPreferences = throw RuntimeException("stub")
}
EOF
kotlinc Context.kt -d stub.jar && cd -

# 4. Compile and run.
kotlinc -cp /tmp/json.jar:/tmp/androidstub/stub.jar \
  app/src/main/java/com/freellmapi/multitab/Tab.kt \
  app/src/main/java/com/freellmapi/multitab/TabManager.kt \
  app/src/main/java/com/freellmapi/multitab/RustCore.kt \
  rust/differential/Original.kt rust/differential/Diff.kt \
  -include-runtime -d /tmp/diff.jar
java -Djava.library.path=rust/target/debug -cp /tmp/diff.jar:/tmp/json.jar DiffKt
# expected: available=true, failures=0
```

Notes:
- `Diff.kt` compares the tab fields with `emoji ?: ""`, because `org.json` stores an emoji as `""`
  and the next parse maps it back to `null`; the value the app sees is the same.
- Negative tab indexes are not compared for delete: every caller looks the index up with
  `indexOfFirst`, so a negative index never reaches the rule. The Rust function still reports
  `NotFound` for them.

<｜DSML｜ calls>
<｜DSML｜ invoke name="Write">
<｜DSML｜ parameter name="content" string="true"># Handoff

## State
Released. `v1.1.0` is published on GitHub with the APK.

- `rust/freellmapi-core` — pure port (tabs, JSON, URL normalization, add/edit/delete/move,
  initial tab, data URL decode) with 11 unit tests, clippy clean, fmt clean.
- `rust/freellmapi-core-jni` — JNI cdylib; exports checked with `nm -D`; compiles for
  `aarch64-linux-android`.
- Kotlin side: `RustCore.kt` (new) plus call sites in `Tab.kt`, `TabManager.kt`,
  `MainActivity.kt` (normalizeUrl, add/edit/delete/move, data URL), each with a fallback.
- Differential check: 0 differences between the original Kotlin rules and the Rust core
  (`rust/differential/README.md`).
- CI: both workflows install NDK 28.0.13004108 + cargo-ndk, test the Rust crate, build the `.so`
  into `app/src/main/jniLibs`, then assemble the APK.

## Release
- `main` at `144cfad` (version 1.1, versionCode 2).
- Tag `v1.1.0` → Release workflow run 50887487074, success.
- https://github.com/vmahin/freellmapi-multitab/releases/tag/v1.1.0
  (`app-debug.apk`, 8.6 MB)
- Repo `vmahin/freellmapi-multitab` is **public**.
- Build workflow run 50886463825 (Rust test → cargo-ndk → Gradle) succeeded before the release.
- GitHub auth: `gh` 2.108.0 installed at `/opt/gh/bin/gh`, logged in as `vmahin` (expiring token,
  auto-refreshed). Note: git < 2.46 cannot mark the token non-cacheable; gh warns about it.

## Next
1. Install `app-debug.apk` on the device and check: first launch shows the defaults, add/edit/
   delete/reorder, rotation, and a `data:` download.
2. If a behavior differs, update `rust/RULES.md` (`rust-anything rules` from the repo root) before
   changing code.