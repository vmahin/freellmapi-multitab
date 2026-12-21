import com.freellmapi.multitab.RustCore
import org.json.JSONArray
import org.json.JSONObject

fun tabsJson(tabs: List<LTab>): String {
    val a = JSONArray()
    for (t in tabs) {
        val o = JSONObject()
        o.put("id", t.id); o.put("name", t.name); o.put("url", t.url); o.put("emoji", t.emoji ?: "")
        a.put(o)
    }
    return a.toString()
}

fun parseTabs(json: String): MutableList<LTab> {
    val a = JSONArray(json); val out = mutableListOf<LTab>()
    for (i in 0 until a.length()) {
        val o = a.getJSONObject(i)
        out.add(LTab(o.getString("id"), o.getString("name"), o.getString("url"),
            o.optString("emoji").takeIf { it.isNotEmpty() }))
    }
    return out
}

var failures = 0
fun check(label: String, a: Any?, b: Any?) {
    if (a != b) { failures++; println("DIFF $label: legacy=$a rust=$b") }
}

fun main() {
    println("available=" + RustCore.available)
    val urls = listOf("", "   ", "x", "x.com", "x.com/a/b", "localhost", "localhost:4001", "localhost:4001/x",
        "LOCALHOST:80/x", "localhostfoo", "127.0.0.1", "127.0.0.1:8080", "127.0.0.1:8080/a", "192.168.1.5",
        "192.168.1.5:3000/x", "1.2.3.4", "1.2.3.4.5:6", "255.255.255.255", "256.1.1.1", "1.2:3:4", "1.2:", "1.2:/x",
        "..", ".", "http://a", "https://a", "HTTP://A.com/X", "HtTpS://x/Y?z=1", "//a", "http:/a",
        "http://", "https://", "HTTP://", "a/b", "10.0.0.1:port", "0", "0.0.0.0", ":80", "a:", "[::1]",
        "[::1]:8080/a", "[2001:db8::1]", "[::1]x", "[zz::1]", "foo.local", "FOO.LOCAL:9/x", ".local",
        "exa mple.com", "ünïcode", "ftp://x", "javascript:alert(1)", "data:text/plain,hi", "mailto:a@b",
        "  http://a  ", "  https://b/c  ", "  localhost:1  ", "example.com:8080", "a/b/c",
        "localhost/A/B", "127.0.0.1x", "1.2x", "9".repeat(40), "http://a:99999")
    for (u in urls) check("normalize($u)", Legacy.normalizeUrl(u), RustCore.normalizeUrl(u))

    // Tab operations over a spread of inputs.
    val names = listOf("", " ", "Chat", "  New  ", " ünï ", "\u001Cx\u001C", "a\tb")
    val emojis = listOf(null, "", " ", "💬", " ☁️ ", "\u001F")
    val opUrls = urls.take(18) + listOf("javascript:alert(1)", "ftp://x", "http://", "https://", "https://a")
    val seeds = listOf(
        listOf(LTab("a", "Chat", "http://172.28.2.2:3001/models/chat", "💬"),
               LTab("b", "CloudCLI", "http://172.28.2.2:3002", "☁️")),
        listOf(LTab("a", "Only", "http://x", null),
               LTab("b", "Two", "https://y", null)),
        emptyList(),
        listOf(LTab("a", "A", "u", null), LTab("b", "B", "v", null), LTab("c", "C", "w", null))
    )
    for (seed in seeds) for (n in names) for (u in opUrls) for (e in emojis) {
        val l = seed.toMutableList()
        val lr = Legacy.add(l, n, u, e)
        val rr = JSONObject(RustCore.addTab(tabsJson(seed), n, u, e))
        val rres = if (rr.optBoolean("ok")) "ok" else rr.optString("error")
        check("add(${seed.size},$n,$u,$e)", lr, rres)
        if (lr == "ok" && rres == "ok") {
            val rTabs = parseTabs(rr.getJSONArray("tabs").toString())
            check("add-tabs($n,$u,$e)", l.map { it.name to it.url to (it.emoji ?: "") }, rTabs.map { it.name to it.url to (it.emoji ?: "") })
        }
    }
    for (seed in seeds) for (i in -1..seed.size) for (n in names) for (u in opUrls) {
        val l = seed.toMutableList()
        val lr = Legacy.edit(l, i, n, u, "x")
        val rr = JSONObject(RustCore.editTab(tabsJson(seed), i, n, u, "x"))
        val rres = if (rr.optBoolean("ok")) "ok" else rr.optString("error")
        check("edit($i,$n,$u)", lr, rres)
        if (lr == "ok" && rres == "ok") {
            val rTabs = parseTabs(rr.getJSONArray("tabs").toString())
            check("edit-tabs($i,$n,$u)", l.map { it.name to it.url to (it.emoji ?: "") }, rTabs.map { it.name to it.url to (it.emoji ?: "") })
            val oldUrl = if (i in seed.indices) seed[i].url else null
            // Re-run the reference on a fresh copy to derive urlChanged.
            val l2 = seed.toMutableList()
            Legacy.edit(l2, i, n, u, "x")
            val expectedChanged = oldUrl != l2[i].url
            check("edit-changed($i,$n,$u)", expectedChanged, rr.optBoolean("urlChanged"))
        }
    }
    for (seed in seeds) for (i in 0..seed.size) for (cur in listOf(null, "a", "b", "zzz")) {
        val l = seed.toMutableList()
        val lr = Legacy.delete(l, i, cur)
        val rr = JSONObject(RustCore.deleteTab(tabsJson(seed), i, cur))
        val rres = if (rr.optBoolean("ok")) {
            val next = if (rr.isNull("nextActiveTabId")) "ok" else "next:" + rr.getString("nextActiveTabId")
            next
        } else rr.optString("error")
        check("delete($i,$cur)", lr, rres)
        if (lr.startsWith("next:") || lr == "ok") {
            val rTabs = parseTabs(rr.getJSONArray("tabs").toString())
            check("delete-tabs($i,$cur)", l.map { it.id }, rTabs.map { it.id })
        }
    }
    for (seed in seeds) for (i in -1..seed.size) for (d in listOf(-2, -1, 0, 1, 2)) {
        val l = seed.toMutableList()
        val lr = Legacy.move(l, i, d)
        val rr = JSONObject(RustCore.moveTab(tabsJson(seed), i, d))
        val rres = if (rr.optBoolean("ok")) rr.getInt("newIndex") else null
        check("move($i,$d)", lr, rres)
        if (lr != null) {
            val rTabs = parseTabs(rr.getJSONArray("tabs").toString())
            check("move-tabs($i,$d)", l.map { it.id }, rTabs.map { it.id })
        }
    }
    println("failures=$failures")
}
