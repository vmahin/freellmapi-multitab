# Differential check: Kotlin original vs Rust core

`Original.kt` holds a reference copy of the v1.2 Kotlin rules (`normalizeUrl`, add, edit, delete,
move). `Diff.kt` runs them and the Rust core (`app/src/main/java/com/freellmapi/multitab/RustCore.kt`)
over hundreds of input combinations and reports any difference.

The last run: **0 differences** over 63 URL forms, 4 tab-list seeds, every name / emoji / URL /
index / direction in the harness, plus the edit `urlChanged` flag.

## Run it

Needs `kotlinc` (2.0.21 was used at `/opt/kotlin/kotlinc/bin`), a JVM, the real `org.json` jar, and
the host build of the native library.

```sh
# 1. Build the JNI library for the host.
cd rust && cargo build -p freellmapi-core-jni && cd ..

# 2. Fetch the real org.json (the Android app's JSON library), if not already present.
mkdir -p /tmp/jsonlib
curl -sSLo /tmp/jsonlib/json.jar https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar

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
/opt/kotlin/kotlinc/bin/kotlinc Context.kt -d stub.jar && cd -

# 4. Compile and run.
export PATH=/opt/kotlin/kotlinc/bin:$PATH
kotlinc -cp /tmp/jsonlib/json.jar:/tmp/androidstub/stub.jar \
  app/src/main/java/com/freellmapi/multitab/Tab.kt \
  app/src/main/java/com/freellmapi/multitab/TabManager.kt \
  app/src/main/java/com/freellmapi/multitab/RustCore.kt \
  rust/differential/Original.kt rust/differential/Diff.kt \
  -include-runtime -d /tmp/diff.jar
java -Djava.library.path=rust/target/debug -cp /tmp/diff.jar:/tmp/jsonlib/json.jar DiffKt
# expected: available=true, failures=0
```

Notes:
- `Diff.kt` compares the tab fields with `emoji ?: ""`, because `org.json` stores an emoji as `""`
  and the next parse maps it back to `null`; the value the app sees is the same.
- `Diff.kt` compares `urlChanged` from `editTab` against the reference edit on the same seed.
- Negative tab indexes are not compared for delete: every caller looks the index up with
  `indexOfFirst`, so a negative index never reaches the rule. The Rust function still reports
  `NotFound` for them.
- The harness compiles the app's `Tab.kt`, `TabManager.kt` and `RustCore.kt`; if those are
  mid-edit by the Android side, compilation can fail for that reason. Do not revert their changes.
