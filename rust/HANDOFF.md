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
The Rust core is built and verified; nothing is pushed.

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

## Not done
- No APK was built on this machine (no Android SDK/NDK, no display). CI builds it.
- No commit, push, or visibility change. The earlier request carried a plaintext GitHub PAT in a
  command and was blocked by auto mode; publishing needs the user's secure auth (`gh auth login`
  or a credential helper) and their explicit go-ahead.

## Next
1. Push the branch and watch the Build workflow (Rust test → cargo-ndk → Gradle APK).
2. Install `app-debug.apk` on the device and check: first launch shows the defaults, add/edit/
   delete/reorder, rotation, and a `data:` download.
3. After that, decide the GitHub visibility change with secure credentials.