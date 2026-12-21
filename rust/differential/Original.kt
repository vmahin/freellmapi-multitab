// Reference copy of the v1.2 Kotlin rules, for a differential check against the Rust core.
data class LTab(val id: String, val name: String, val url: String, val emoji: String? = null)

object Legacy {
    private fun startsWithAsciiCi(s: String, prefix: String): Boolean =
        s.length >= prefix.length && s.regionMatches(0, prefix, 0, prefix.length, ignoreCase = true)

    private fun authorityOf(s: String): String {
        val end = s.indexOfFirst { it == '/' || it == '?' || it == '#' }
        return if (end < 0) s else s.substring(0, end)
    }

    private fun splitHostPort(authority: String): Pair<String, String?>? {
        val i = authority.indexOf(':')
        if (i < 0) return authority to null
        val host = authority.substring(0, i)
        val port = authority.substring(i + 1)
        if (port.isEmpty() || port.contains(':') || !port.all { it in '0'..'9' }) return null
        return host to port
    }

    private fun isDottedQuadIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.isNotEmpty() && p.all { it in '0'..'9' } && (p.toLongOrNull() ?: 999L) <= 255L }
    }

    private fun isLocalAuthority(authority: String): Boolean {
        if (authority.isEmpty()) return false
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']', 1)
            if (close < 0) return false
            val inner = authority.substring(1, close)
            if (inner.isEmpty() || !inner.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
            val tail = authority.substring(close + 1)
            if (tail.isEmpty()) return true
            if (!tail.startsWith(":")) return false
            val p = tail.substring(1)
            return p.isNotEmpty() && p.all { it in '0'..'9' }
        }
        val (host, _port) = splitHostPort(authority) ?: return false
        if (host.equals("localhost", ignoreCase = true) || isDottedQuadIpv4(host)) return true
        return host.length > ".local".length && host.lowercase().endsWith(".local")
    }

    private fun hasDisallowedScheme(s: String): Boolean {
        if (s.isEmpty() || s[0] !in 'A'..'Z' && s[0] !in 'a'..'z') return false
        var i = 1
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '+' || s[i] == '-' || s[i] == '.') &&
               s[i].code < 128) i++
        if (i >= s.length || s[i] != ':') return false
        val restStart = i + 1
        var j = restStart
        while (j < s.length && s[j] != '/' && s[j] != '?' && s[j] != '#') j++
        val rest = s.substring(restStart, j)
        return !(rest.isNotEmpty() && rest.all { it in '0'..'9' })
    }

    private fun validateUrl(trimmed: String): Boolean {
        if (trimmed.isEmpty()) return false
        if (startsWithAsciiCi(trimmed, "http://")) return trimmed.length > 7
        if (startsWithAsciiCi(trimmed, "https://")) return trimmed.length > 8
        return !hasDisallowedScheme(trimmed)
    }

    private fun normalizeEmoji(emoji: String?): String? {
        val t = emoji?.trim() ?: return null
        return if (t.isEmpty()) null else t
    }

    fun normalizeUrl(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        if (startsWithAsciiCi(trimmed, "http://")) return "http://" + trimmed.substring(7)
        if (startsWithAsciiCi(trimmed, "https://")) return "https://" + trimmed.substring(8)
        if (hasDisallowedScheme(trimmed)) return trimmed
        return if (isLocalAuthority(authorityOf(trimmed))) "http://$trimmed" else "https://$trimmed"
    }

    fun add(tabs: MutableList<LTab>, name: String, url: String, emoji: String?): String {
        val n = name.trim()
        val u = url.trim()
        if (n.isEmpty() || u.isEmpty() || !validateUrl(u)) return "invalid"
        val nu = normalizeUrl(u)
        if (tabs.any { it.url == nu }) return "duplicate"
        tabs.add(LTab(java.util.UUID.randomUUID().toString(), n, nu, normalizeEmoji(emoji)))
        return "ok"
    }

    fun edit(tabs: MutableList<LTab>, index: Int, name: String, url: String, emoji: String?): String {
        if (index !in tabs.indices) return "invalid"
        val n = name.trim()
        val u = url.trim()
        if (n.isEmpty() || u.isEmpty() || !validateUrl(u)) return "invalid"
        val nu = normalizeUrl(u)
        if (tabs.withIndex().any { it.index != index && it.value.url == nu }) return "duplicate"
        val old = tabs[index]
        tabs[index] = old.copy(name = n, url = nu, emoji = normalizeEmoji(emoji))
        return "ok"
    }

    fun delete(tabs: MutableList<LTab>, index: Int, current: String?): String {
        if (tabs.size <= 1) return "last"
        if (index !in tabs.indices) return "notFound"
        val removed = tabs.removeAt(index)
        return if (current != null && current == removed.id) "next:" + tabs.first().id else "ok"
    }

    fun move(tabs: MutableList<LTab>, index: Int, direction: Int): Int? {
        if (index !in tabs.indices) return null
        val ni = index + direction
        if (ni !in tabs.indices) return null
        val t = tabs.removeAt(index); tabs.add(ni, t); return ni
    }
}
