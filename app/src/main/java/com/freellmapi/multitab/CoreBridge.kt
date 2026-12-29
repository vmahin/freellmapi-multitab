package com.freellmapi.multitab

import org.json.JSONObject

/**
 * Single place that keeps the "Rust first, Kotlin fallback second" pattern for
 * the helpers added in v1.2. Every Rust call is guarded twice: [RustCore.available]
 * proves the library loaded, and try/catch covers a missing symbol or runtime failure.
 */
object CoreBridge {

    fun normalizeUrl(url: String): String {
        if (RustCore.available) {
            try {
                return RustCore.normalizeUrl(url)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return UrlRules.normalizeUrlFallback(url)
    }

    fun checkUrlHealth(url: String, timeoutMs: Int): String {
        if (RustCore.available) {
            try {
                return RustCore.checkUrlHealth(url, timeoutMs)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return Health.checkUrlHealthFallback(url, timeoutMs)
    }

    /** Returns parsed results; falls back to the Kotlin scanner on any failure. */
    fun checkTabsHealth(tabsJson: String, timeoutMs: Int): List<Health.Result> {
        if (RustCore.available) {
            try {
                val arr = org.json.JSONArray(RustCore.checkTabsHealth(tabsJson, timeoutMs))
                val out = mutableListOf<Health.Result>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    Health.Result.fromJson(o, requireTab = true)?.let { out.add(it) }
                }
                return out
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        val arr = org.json.JSONArray(Health.checkTabsHealthFallback(tabsJson, timeoutMs))
        val out = mutableListOf<Health.Result>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            Health.Result.fromJson(o, requireTab = true)?.let { out.add(it) }
        }
        return out
    }

    fun isUrlReachable(url: String, timeoutMs: Int): Boolean {
        return if (RustCore.available) {
            try {
                val o = JSONObject(RustCore.checkUrlHealth(url, timeoutMs))
                o.optBoolean("reachable", false)
            } catch (_: Throwable) {
                Health.isReachableFallback(url, timeoutMs)
            }
        } else {
            Health.isReachableFallback(url, timeoutMs)
        }
    }

    fun scanPorts(hostsJson: String, portsJson: String, existingUrlsJson: String, timeoutMs: Int): String {
        if (RustCore.available) {
            try {
                return RustCore.scanPorts(hostsJson, portsJson, existingUrlsJson, timeoutMs)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return PortScanner.scanPortsFallback(hostsJson, portsJson, existingUrlsJson, timeoutMs)
    }

    fun isAllowedDownloadHost(url: String, tabsJson: String): Boolean {
        if (RustCore.available) {
            try {
                return RustCore.isAllowedDownloadHost(url, tabsJson)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return UrlRules.isAllowedDownloadHostFallback(url, tabsJson)
    }

    fun parseDataUrlMeta(url: String): JSONObject {
        if (RustCore.available) {
            try {
                return JSONObject(RustCore.parseDataUrlMeta(url))
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return JSONObject(UrlRules.parseDataUrlMetaFallback(url))
    }

    fun decodeDataUrl(url: String): ByteArray {
        if (RustCore.available) {
            try {
                return RustCore.decodeDataUrl(url)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return UrlRules.decodeDataUrlFallback(url)
    }

    // --- Transfer helpers (upload picker + download engine) ---

    /** MIME list for the picker; the any-file wildcard whenever a file could be hidden. */
    fun resolveAcceptTypes(rawTypes: Array<String>?): List<String> {
        if (rawTypes.isNullOrEmpty()) return listOf("*/*")
        if (RustCore.available) {
            try {
                val json = RustCore.resolveAcceptTypes(TransferRules.acceptTypesJson(rawTypes))
                val arr = org.json.JSONArray(json)
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
                if (out.isNotEmpty()) return out
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return TransferRules.resolveAcceptTypes(rawTypes)
    }

    fun isSafePickerFilter(resolved: List<String>): Boolean {
        if (RustCore.available) {
            try {
                val arr = org.json.JSONArray()
                resolved.forEach { arr.put(it) }
                return RustCore.isSafePickerFilter(arr.toString())
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return TransferRules.isSafePickerFilter(resolved)
    }

    /** The filter to use for a picker: media-only when safe, otherwise the any-file wildcard. */
    fun pickerMimeTypes(rawTypes: Array<String>?): List<String> {
        val resolved = resolveAcceptTypes(rawTypes)
        return if (isSafePickerFilter(resolved)) resolved else listOf("*/*")
    }

    fun sanitizeFilename(name: String?, mime: String?, fallback: String = "download"): String {
        if (RustCore.available) {
            try {
                return RustCore.sanitizeFilename(name, mime, fallback)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return TransferRules.sanitizeFilename(name, mime, fallback)
    }

    fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        if (RustCore.available) {
            try {
                return RustCore.parseContentDispositionFilename(header).ifEmpty { null }
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return TransferRules.parseContentDispositionFilename(header)
    }

    // --- Website notification policy ---

    fun normalizeOrigin(url: String): String? {
        if (RustCore.available) {
            try {
                return RustCore.normalizeOrigin(url).ifEmpty { null }
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return NotificationRules.normalizeOrigin(url)
    }

    fun sanitizeNotificationText(text: String, maxChars: Int): String {
        if (RustCore.available) {
            try {
                return RustCore.sanitizeNotificationText(text, maxChars)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return NotificationRules.sanitizeNotificationText(text, maxChars)
    }

    fun notificationIdFor(origin: String, tag: String?, fallbackSeq: Int): Int {
        if (RustCore.available) {
            try {
                return RustCore.notificationIdFor(origin, tag, fallbackSeq)
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return NotificationRules.notificationIdFor(origin, tag, fallbackSeq.toLong())
    }

    /**
     * Returns parsed JSON `{"ok":true,"notifId":..,"origin":..,"title":..,"body":..,"tag":..}`
     * or `{"ok":false,"error":..}`.
     */
    fun prepareNotificationPayload(
        origin: String,
        permissionState: String,
        title: String,
        body: String,
        tag: String?,
        fallbackSeq: Int
    ): JSONObject {
        if (RustCore.available) {
            try {
                return JSONObject(RustCore.prepareNotificationPayload(origin, permissionState, title, body, tag, fallbackSeq))
            } catch (_: Throwable) {
                // Fall back to Kotlin.
            }
        }
        return JSONObject(NotificationRules.prepareNotificationPayload(origin, permissionState, title, body, tag, fallbackSeq.toLong()))
    }
}