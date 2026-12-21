package com.freellmapi.multitab

import org.json.JSONObject

/**
 * Null-safe JSON string access for values produced by the Rust core.
 *
 * Android's `org.json` `optString()` returns the literal text `"null"` for a JSON
 * `null` (the desktop reference implementation returns `""`), so a nullable field
 * such as `server` or `title` rendered as `· null` in the UI. Always read strings
 * that may be null through this helper.
 */
internal fun JSONObject.optNonNullString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val value = optString(key, "").trim()
    if (value.isEmpty() || value.equals("null", ignoreCase = true)) return null
    return value
}

/** Null-safe integer read: -1, absent and JSON null all mean "no value". */
internal fun JSONObject.optNullableInt(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val value = optInt(key, -1)
    return if (value >= 0) value else null
}

/** Null-safe long read: -1, absent and JSON null all mean "no value". */
internal fun JSONObject.optNullableLong(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    val value = optLong(key, -1L)
    return if (value >= 0L) value else null
}