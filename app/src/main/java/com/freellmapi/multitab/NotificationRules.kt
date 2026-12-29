package com.freellmapi.multitab

import org.json.JSONObject
import java.util.Locale

/**
 * Pure Kotlin fallbacks for the notification policy in `rust/freellmapi-core/src/notify.rs`.
 *
 * Mirrors the Rust rules exactly so APKs built without the native library still
 * get the same origin normalization, sanitization, and non-colliding ID ranges.
 */
object NotificationRules {

    const val MIN_NOTIFICATION_ID = 10_000
    const val MAX_NOTIFICATION_ID = Int.MAX_VALUE
    const val MAX_TITLE_CHARS = 120
    const val MAX_BODY_CHARS = 500
    const val MAX_TAG_CHARS = 80

    private val IPV4_RE = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")

    /** Normalize an `http(s)` URL to `scheme://host[:port]`, or null when invalid. */
    fun normalizeOrigin(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val separator = trimmed.indexOf("://")
        if (separator <= 0) return null
        val scheme = trimmed.substring(0, separator).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val rest = trimmed.substring(separator + 3)
        var end = rest.length
        for (i in rest.indices) {
            val c = rest[i]
            if (c == '/' || c == '?' || c == '#') {
                end = i
                break
            }
        }
        val rawAuthority = rest.substring(0, end)
        val at = rawAuthority.lastIndexOf('@')
        val authority = if (at >= 0) rawAuthority.substring(at + 1) else rawAuthority
        if (authority.isEmpty()) return null
        if (authority.any { it.isWhitespace() || it.isISOControl() }) return null

        val defaultPort = if (scheme == "https") 443 else 80
        val host: String
        val portValue: Int?
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1) return null
            val inner = authority.substring(1, close)
            if (!isValidIpv6(inner)) return null
            host = "[" + inner.lowercase(Locale.ROOT) + "]"
            val tail = authority.substring(close + 1)
            portValue = when {
                tail.isEmpty() -> null
                !tail.startsWith(":") -> return null
                else -> parsePort(tail.substring(1)) ?: return null
            }
        } else {
            val colon = authority.indexOf(':')
            val rawHost: String
            if (colon >= 0) {
                rawHost = authority.substring(0, colon)
                portValue = parsePort(authority.substring(colon + 1)) ?: return null
            } else {
                rawHost = authority
                portValue = null
            }
            val lower = rawHost.lowercase(Locale.ROOT)
            if (!isValidHostname(lower)) return null
            host = lower
        }
        val port = if (portValue == null || portValue == defaultPort) null else portValue
        return if (port != null) "$scheme://$host:$port" else "$scheme://$host"
    }

    private fun parsePort(raw: String): Int? {
        if (raw.isEmpty() || raw.length > 5 || !raw.all { it.isDigit() }) return null
        val n = raw.toIntOrNull() ?: return null
        return if (n in 1..65535) n else null
    }

    private fun isValidHostname(host: String): Boolean {
        if (host.isEmpty() || host.length > 253 || host.startsWith('.') || host.endsWith('.')) return false
        if (host.startsWith('-') || host.endsWith('-')) return false
        if (!host.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '.' }) return false
        return host.split('.').all { label ->
            label.isNotEmpty() && label.length <= 63 && !label.startsWith('-') && !label.endsWith('-')
        }
    }

    private fun isValidIpv6(inner: String): Boolean {
        if (inner.isEmpty()) return false
        if (inner.contains(":::")) return false
        if (inner.startsWith(':') && !inner.startsWith("::")) return false
        if (inner.endsWith(':') && !inner.endsWith("::")) return false
        if (!inner.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' }) return false
        var doubleColon = false
        var groups = 0
        var seenDot = false
        for (part in inner.split(':')) {
            if (part.isEmpty()) {
                if (doubleColon) continue
                doubleColon = true
                continue
            }
            if (part.contains('.')) {
                if (seenDot) return false
                seenDot = true
                val octets = part.split('.')
                if (octets.size != 4) return false
                for (o in octets) {
                    if (o.isEmpty() || o.length > 3 || !o.all { it.isDigit() }) return false
                    val n = o.toIntOrNull() ?: return false
                    if (n !in 0..255) return false
                }
                groups += 2
                continue
            }
            if (part.length > 4 || !part.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return false
            groups += 1
        }
        return if (doubleColon) groups <= 7 else groups == 8
    }

    /** Clean text: control whitespace collapses to spaces, other controls stripped, UTF-8 safe truncation. */
    fun sanitizeNotificationText(text: String, maxChars: Int): String {
        val cleaned = StringBuilder(text.length)
        for (c in text) {
            val cp = c.code
            if (cp in 0x00..0x1F || cp == 0x7F) {
                if (c == '\r' || c == '\n' || c == '\t') cleaned.append(' ')
            } else {
                cleaned.append(c)
            }
        }
        val trimmed = cleaned.trim()
        if (maxChars <= 0) return ""
        // Kotlin String is UTF-16; count code points so surrogate pairs (emoji) never split.
        val out = StringBuilder()
        var count = 0
        var i = 0
        while (i < trimmed.length && count < maxChars) {
            val c = trimmed[i]
            val chars = if (Character.isHighSurrogate(c) &&
                i + 1 < trimmed.length && Character.isLowSurrogate(trimmed[i + 1])
            ) 2 else 1
            out.append(trimmed, i, i + chars)
            i += chars
            count += 1
        }
        return out.toString().trimEnd()
    }

    private fun fnv1a64(bytes: ByteArray): Long {
        var hash = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        for (b in bytes) {
            hash = hash xor (b.toLong() and 0xFF)
            hash *= 0x00000100000001B3L
        }
        return hash
    }

    private fun mapToWebId(hash: Long): Int {
        val span = MAX_NOTIFICATION_ID.toLong() - MIN_NOTIFICATION_ID.toLong() + 1L
        val offset = java.lang.Long.remainderUnsigned(hash, span)
        return (MIN_NOTIFICATION_ID.toLong() + offset).toInt()
    }

    fun notificationIdFor(origin: String, tag: String?, fallbackSeq: Long): Int {
        if (!tag.isNullOrEmpty()) {
            val originBytes = origin.toByteArray(Charsets.UTF_8)
            val tagBytes = tag.toByteArray(Charsets.UTF_8)
            val key = ByteArray(originBytes.size + 1 + tagBytes.size)
            System.arraycopy(originBytes, 0, key, 0, originBytes.size)
            key[originBytes.size] = 0
            System.arraycopy(tagBytes, 0, key, originBytes.size + 1, tagBytes.size)
            return mapToWebId(fnv1a64(key))
        }
        val span = MAX_NOTIFICATION_ID.toLong() - MIN_NOTIFICATION_ID.toLong() + 1L
        val seq = if (fallbackSeq < 0) 0L else fallbackSeq
        return (MIN_NOTIFICATION_ID.toLong() + (seq % span)).toInt()
    }

    /** Returns `{"ok":true,"notifId":..,"origin":..,"title":..,"body":..,"tag":..}` or `{"ok":false,"error":..}`. */
    fun prepareNotificationPayload(
        origin: String,
        permissionState: String,
        title: String,
        body: String,
        tag: String?,
        fallbackSeq: Long
    ): String {
        if (permissionState != "granted") return JSONObject().put("ok", false).put("error", "not granted").toString()
        val normalized = normalizeOrigin(origin)
            ?: return JSONObject().put("ok", false).put("error", "invalid origin").toString()
        val cleanTitle = sanitizeNotificationText(title, MAX_TITLE_CHARS)
        if (cleanTitle.isEmpty()) return JSONObject().put("ok", false).put("error", "empty title").toString()
        val cleanBody = sanitizeNotificationText(body, MAX_BODY_CHARS)
        val cleanTag = sanitizeNotificationText(tag ?: "", MAX_TAG_CHARS)
        val id = notificationIdFor(normalized, cleanTag.takeIf { it.isNotEmpty() }, fallbackSeq)
        return JSONObject()
            .put("ok", true)
            .put("notifId", id)
            .put("origin", normalized)
            .put("title", cleanTitle)
            .put("body", cleanBody)
            .put("tag", cleanTag)
            .toString()
    }

    /** Simplified host[:port] for notification subText. */
    fun shortHost(origin: String): String {
        val normalized = normalizeOrigin(origin) ?: return origin
        val withoutScheme = normalized.substringAfter("://")
        return withoutScheme.ifEmpty { normalized }
    }
}
