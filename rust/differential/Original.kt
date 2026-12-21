// Verbatim copies of the original Kotlin rules, for a differential check against the Rust core.
data class LTab(val id: String, val name: String, val url: String, val emoji: String? = null)

object Legacy {
    fun normalizeUrl(url: String): String {
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        val clean = url.substringBefore("/")
        val isLocal = clean.startsWith("localhost") || clean.startsWith("127.0.0.1") || clean.matches(Regex("^[0-9.]+(?::[0-9]+)?$"))
        return if (isLocal) "http://$url" else "https://$url"
    }
    fun add(tabs: MutableList<LTab>, name: String, url: String, emoji: String?): String {
        val n = name.trim(); val u = url.trim()
        if (n.isEmpty() || u.isEmpty()) return "invalid"
        val nu = normalizeUrl(u)
        if (tabs.any { it.url == nu }) return "duplicate"
        tabs.add(LTab(java.util.UUID.randomUUID().toString(), n, nu, emoji?.trim()))
        return "ok"
    }
    fun edit(tabs: MutableList<LTab>, index: Int, name: String, url: String, emoji: String?): String {
        if (index !in tabs.indices) return "invalid"
        val n = name.trim(); val nu = normalizeUrl(url.trim())
        if (n.isEmpty() || nu.isEmpty()) return "invalid"
        tabs[index] = tabs[index].copy(name = n, url = nu, emoji = emoji?.trim())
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
