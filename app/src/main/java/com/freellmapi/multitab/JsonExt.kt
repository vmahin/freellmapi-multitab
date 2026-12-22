package com.freellmapi.multitab

import org.json.JSONObject

/**
 * Android's `org.json` returns the literal string `"null"` for JSON `null`
 * via `optString()` (unlike the JVM reference which returns "").
 * These extensions treat `"null"`, empty strings, and missing keys as null.
 */
fun JSONObject.optNonNullString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val value = optString(key, "").trim()
    return value.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
}

fun JSONObject.optNullableInt(key: String): Int? {
    if (!has(key) || isNull(key)) return null
    val value = optInt(key, -1)
    return if (value >= 0) value else null
}

fun JSONObject.optNullableLong(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    val value = optLong(key, -1L)
    return if (value >= 0L) value else null
}