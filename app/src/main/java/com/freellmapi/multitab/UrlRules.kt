package com.freellmapi.multitab

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/**
 * Pure Kotlin fallbacks for the URL / host rules implemented in the Rust core.
 * Everything here is plain JVM logic (java.util.Base64 is available on minSdk 26)
 * so it can be unit tested on a desktop JVM.
 */
object UrlRules {

    private val SCHEME_RE = Regex("^(https?)://", RegexOption.IGNORE_CASE)
    private val LOCALHOST_RE = Regex("^localhost(:[0-9]+)?$", RegexOption.IGNORE_CASE)
    private val IPV4_PORT_RE = Regex("^([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})(:[0-9]+)?$")
    private val IPV6_BRACKET_RE = Regex("^\\[[0-9A-Fa-f:.]+\\](:[0-9]+)?$")
    private val DIGITS_RE = Regex("^[0-9]+$")
    private val HOST_PORT_RE = Regex("^([^:/?#]+)(?::([0-9]+))?")

    /** Extract the authority portion of an unschemed or schemed URL: `host[:port]`. */
    fun authorityOf(url: String): String {
        val trimmed = url.trim()
        val afterScheme = SCHEME_RE.replaceFirst(trimmed, "")
        val start = afterScheme.indexOf("://")
        val rest = if (start >= 0) afterScheme.substring(start + 3) else afterScheme
        return rest.substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
    }

    /** Extract just the host part of the authority (lowercased). */
    fun hostOfAuthority(authority: String): String {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            return if (close > 0) authority.substring(0, close + 1).lowercase() else authority.lowercase()
        }
        return authority.substringBefore(':').lowercase()
    }

    private fun isLocalAuthority(authority: String): Boolean {
        if (authority.isEmpty()) return false
        if (LOCALHOST_RE.matches(authority)) return true
        val v4 = IPV4_PORT_RE.matchEntire(authority)
        if (v4 != null) {
            val octets = (1..4).map { v4.groupValues[it].toIntOrNull() ?: return false }
            return octets.all { it in 0..255 }
        }
        if (IPV6_BRACKET_RE.matches(authority)) return true
        val host = hostOfAuthority(authority)
        // ".local" hosts (mDNS) with an optional numeric port.
        val portPart = authority.substring(host.length)
        if (host.endsWith(".local") && host.length > ".local".length) {
            return portPart.isEmpty() || (portPart.startsWith(":") && DIGITS_RE.matches(portPart.substring(1)))
        }
        return false
    }

    /**
     * Trim; empty -> ""; explicit http/https (any case) -> lowercased scheme;
     * local hosts (localhost, dotted-quad IPv4, bracketed IPv6, *.local) -> http://;
     * everything else -> https://. Never matches `localhostfoo`.
     *
     * A scheme other than http/https (javascript:, file:, intent:, ...) is returned
     * unchanged; [isDisallowedScheme] rejects it during add/edit validation.
     */
    fun normalizeUrlFallback(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        val scheme = SCHEME_RE.find(trimmed)
        if (scheme != null) {
            val lower = scheme.groupValues[1].lowercase()
            return lower + "://" + trimmed.substring(scheme.range.last + 1)
        }
        return if (isLocalAuthority(authorityOf(trimmed))) "http://$trimmed" else "https://$trimmed"
    }

    private val ANY_SCHEME_RE = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

    /**
     * True when the input starts with a scheme other than http/https, or with
     * http(s):// and no authority at all (`http://`, `https://`).
     */
    fun isDisallowedScheme(url: String): Boolean {
        val trimmed = url.trim()
        val match = ANY_SCHEME_RE.find(trimmed) ?: return false
        val scheme = match.groupValues[1].lowercase()
        if (scheme != "http" && scheme != "https") return true
        val rest = trimmed.substring(match.range.last + 1)
        if (!rest.startsWith("//")) return true
        return rest.substring(2).isEmpty()
    }

    /** Split a URL into host (lowercased, brackets kept for IPv6) and port (default by scheme). */
    fun parseHostPort(url: String): Pair<String, Int>? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val schemeMatch = Regex("^([A-Za-z][A-Za-z0-9+.-]*)://").find(trimmed)
        val scheme = schemeMatch?.groupValues?.get(1)?.lowercase() ?: "http"
        val authority = authorityOf(trimmed)
        if (authority.isEmpty()) return null
        val host: String
        val portStr: String?
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 0) return null
            host = authority.substring(0, close + 1)
            portStr = if (close + 1 < authority.length && authority[close + 1] == ':') authority.substring(close + 2) else null
        } else {
            val idx = authority.lastIndexOf(':')
            if (idx >= 0) {
                host = authority.substring(0, idx)
                portStr = authority.substring(idx + 1)
            } else {
                host = authority
                portStr = null
            }
        }
        if (host.isEmpty()) return null
        val defaultPort = when (scheme) {
            "https" -> 443
            "http" -> 80
            else -> 80
        }
        val port = if (portStr.isNullOrEmpty()) defaultPort else (portStr.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null)
        return host.lowercase() to port
    }

    private fun ipv4Octets(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = parts.map { p -> if (p.isNotEmpty() && p.all { it.isDigit() }) p.toIntOrNull() else null }
        if (octets.any { it == null || it !in 0..255 }) return null
        return octets.map { it!! }
    }

    /** Loopback, RFC1918, link-local, ULA, and `.local` mDNS names. */
    fun isLocalOrPrivateHost(rawHost: String): Boolean {
        val host = rawHost.trim().trim('[', ']').lowercase()
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
        if (host.endsWith(".local")) return true
        val v4 = ipv4Octets(host)
        if (v4 != null) {
            val a = v4[0]; val b = v4[1]
            if (a == 127) return true
            if (a == 10) return true
            if (a == 172 && b in 16..31) return true
            if (a == 192 && b == 168) return true
            if (a == 169 && b == 254) return true
            return false
        }
        // IPv6 unique-local (fc00::/7) and link-local (fe80::/10).
        if (host.contains(':')) {
            val first = host.substringBefore(':')
            val firstInt = first.toIntOrNull(16) ?: return false
            if (firstInt and 0xFE00 == 0xFC00) return true
            if (firstInt and 0xFFC0 == 0xFE80) return true
        }
        return false
    }

    /** Hosts of the configured tabs, lowercased. */
    fun tabHosts(tabsJson: String?): Set<String> {
        if (tabsJson.isNullOrBlank()) return emptySet()
        return try {
            val arr = JSONArray(tabsJson)
            val out = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val url = arr.getJSONObject(i).optString("url")
                parseHostPort(url)?.first?.trim('[', ']')?.let { out.add(it) }
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }

    /** Fail-closed check used by the download bridge. */
    fun isAllowedDownloadHostFallback(url: String, tabsJson: String?): Boolean {
        val host = parseHostPort(url)?.first?.trim('[', ']') ?: return false
        if (isLocalOrPrivateHost(host)) return true
        return tabHosts(tabsJson).any { it == host.lowercase() }
    }

    /** True when the active tab's URL is a trusted local/private host. */
    fun isTrustedLocalUrl(url: String, tabsJson: String?): Boolean {
        val host = parseHostPort(url)?.first?.trim('[', ']') ?: return false
        return isLocalOrPrivateHost(host) || tabHosts(tabsJson).any { it == host.lowercase() }
    }

    /** `{"mime":str,"isBase64":bool}` for a `data:` URL. */
    fun parseDataUrlMetaFallback(url: String): String {
        val meta = JSONObject()
        val rest = if (url.startsWith("data:", ignoreCase = true)) url.substring(5) else url
        val comma = rest.indexOf(',')
        val header = if (comma >= 0) rest.substring(0, comma) else rest
        val parts = header.split(';').filter { it.isNotEmpty() }
        var mime = "text/plain"
        var isBase64 = false
        if (parts.isNotEmpty() && parts[0].contains('/')) {
            mime = parts[0].trim().lowercase()
        } else if (parts.isNotEmpty() && parts[0].startsWith("base64", ignoreCase = true)) {
            isBase64 = true
        }
        if (parts.any { it.equals("base64", ignoreCase = true) }) isBase64 = true
        meta.put("mime", mime)
        meta.put("isBase64", isBase64)
        return meta.toString()
    }

    /** Decode a `data:` URL payload (base64 or percent-encoded text). */
    fun decodeDataUrlFallback(url: String): ByteArray {
        val comma = url.indexOf(',')
        require(comma >= 0) { "Invalid data URL" }
        val header = url.substring(0, comma)
        val payload = url.substring(comma + 1)
        val meta = JSONObject(parseDataUrlMetaFallback(url))
        if (meta.optBoolean("isBase64")) {
            // Ignore whitespace/newlines like Android's Base64.decode(DEFAULT).
            return Base64.getMimeDecoder().decode(payload)
        }
        val out = StringBuilder()
        var i = 0
        while (i < payload.length) {
            val c = payload[i]
            if (c == '%' && i + 2 < payload.length) {
                val hex = payload.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.append(hex.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        val raw = out.toString()
        // Percent-decoding produces a byte-preserving Latin-1 view of UTF-8 bytes.
        return raw.toByteArray(Charsets.ISO_8859_1)
    }

    /** Chromium reports cleartext blocks as net::ERR_CLEARTEXT_NOT_PERMITTED. */
    fun isCleartextError(text: String?): Boolean =
        text?.contains("ERR_CLEARTEXT_NOT_PERMITTED", ignoreCase = true) == true
}
