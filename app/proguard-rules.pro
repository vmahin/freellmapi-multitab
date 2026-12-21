# JNI bridge to the Rust core: entry points are looked up by name from native code.
-keep class com.freellmapi.multitab.RustCore { *; }

# JavaScript bridge methods on @JavascriptInterface classes (AndroidSaver etc.).
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Tab is built from JSON through org.json reflection-free getters; keep its fields/ctors.
-keep class com.freellmapi.multitab.Tab { *; }
