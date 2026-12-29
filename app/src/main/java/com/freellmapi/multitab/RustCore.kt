package com.freellmapi.multitab

/**
 * JNI bridge to the Rust core (`rust/freellmapi-core-jni`).
 *
 * The pure tab logic lives in Rust: tab JSON (de)serialization, default tabs,
 * URL normalization, and the add / edit / delete / move rules.
 * Every function returns JSON strings so the bridge carries no Android types.
 *
 * If the native library is not packaged in the APK, [available] is false and
 * callers fall back to the original Kotlin implementation.
 */
object RustCore {
    @Volatile
    var available: Boolean = false
        private set

    init {
        available = try {
            System.loadLibrary("freellmapi_core_jni")
            true
        } catch (t: Throwable) {
            false
        }
    }

    @JvmStatic external fun normalizeUrl(url: String): String

    /** Serialize one tab in the canonical key order `id, name, url, emoji`. */
    @JvmStatic external fun tabToJson(id: String, name: String, url: String, emoji: String?): String

    /** Validate one tab JSON object and return its canonical form. */
    @JvmStatic external fun tabFromJson(json: String): String

    /** Parse saved `tabs_list` JSON (null → defaults) and return canonical JSON. */
    @JvmStatic external fun tabsFromJson(json: String?): String

    /** Validate and canonicalize a tabs JSON array. */
    @JvmStatic external fun tabsToJson(json: String): String

    /**
     * Returns `{"ok":true,"tab":{...},"tabs":[...]}` or
     * `{"ok":false,"error":"invalid"|"duplicate"}`.
     */
    @JvmStatic external fun addTab(tabsJson: String, name: String, url: String, emoji: String?): String

    /**
     * Returns `{"ok":true,"tab":{...},"urlChanged":bool,"tabs":[...]}` or
     * `{"ok":false,"error":"invalid"}`.
     */
    @JvmStatic external fun editTab(
        tabsJson: String,
        index: Int,
        name: String,
        url: String,
        emoji: String?
    ): String

    /**
     * Returns `{"ok":true,"tabs":[...],"nextActiveTabId":string|null}` or
     * `{"ok":false,"error":"last"|"notFound"}`.
     */
    @JvmStatic external fun deleteTab(tabsJson: String, index: Int, currentTabId: String?): String

    /**
     * Returns `{"ok":true,"tabs":[...],"newIndex":n}` or
     * `{"ok":false,"error":"outOfRange"}`.
     */
    @JvmStatic external fun moveTab(tabsJson: String, index: Int, direction: Int): String

    /** Decode a `data:` URL's base64 payload; throws IllegalArgumentException on bad base64. */
    @JvmStatic external fun decodeDataUrl(url: String): ByteArray

    /**
     * Returns `{"url","host","port","reachable","latencyMs"|null,"httpStatus"|null,"error"|null}`.
     */
    @JvmStatic external fun checkUrlHealth(url: String, timeoutMs: Int): String

    /** Array of health objects (same shape plus `tabId` and `name`). */
    @JvmStatic external fun checkTabsHealth(tabsJson: String, timeoutMs: Int): String

    /**
     * Returns an array of `{"host","port","url","name","emoji","latencyMs","httpStatus",
     * "title","server","alreadyAdded"}`.
     */
    @JvmStatic external fun scanPorts(
        hostsJson: String,
        portsJson: String,
        existingUrlsJson: String,
        timeoutMs: Int
    ): String

    /** True only when `url`'s host is a configured tab host or a local/private host. */
    @JvmStatic external fun isAllowedDownloadHost(url: String, tabsJson: String): Boolean

    /** Returns `{"mime":str,"isBase64":bool}`. */
    @JvmStatic external fun parseDataUrlMeta(url: String): String

    /** MIME list for the file picker; the any-file wildcard whenever a file could be hidden. */
    @JvmStatic external fun resolveAcceptTypes(rawTypesJson: String): String

    /** True only when a resolved list is pure media (safe to filter the picker). */
    @JvmStatic external fun isSafePickerFilter(resolvedJson: String): Boolean

    /** Safe Downloads display name, with the MIME extension appended when missing. */
    @JvmStatic external fun sanitizeFilename(name: String?, mime: String?, fallback: String): String

    /** Filename from a `Content-Disposition` header, or "" when it has none. */
    @JvmStatic external fun parseContentDispositionFilename(header: String?): String

    // --- Website notification policy (notify.rs) ---

    /** Normalize an `http(s)` URL to its origin, or "" when invalid. */
    @JvmStatic external fun normalizeOrigin(url: String): String

    /** Sanitize notification text and truncate to `maxChars` code points. */
    @JvmStatic external fun sanitizeNotificationText(text: String, maxChars: Int): String

    /** Deterministic notification ID from origin + optional tag / fallback sequence. */
    @JvmStatic external fun notificationIdFor(origin: String, tag: String?, fallbackSeq: Int): Int

    /** Returns `{"ok":true,"notifId":..,"origin":..,"title":..,"body":..,"tag":..}` or `{"ok":false,"error":..}`. */
    @JvmStatic external fun prepareNotificationPayload(
        origin: String,
        permissionState: String,
        title: String,
        body: String,
        tag: String?,
        fallbackSeq: Int
    ): String
}
