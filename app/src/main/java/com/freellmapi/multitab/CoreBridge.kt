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
}
