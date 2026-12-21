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
    val urls = listOf("", "x", "x.com", "x.com/a/b", "localhost", "localhost:4001", "localhost:4001/x",
        "localhostfoo", "127.0.0.1", "127.0.0.1:8080", "127.0.0.1:8080/a", "192.168.1.5",
        "192.168.1.5:3000/x", "1.2.3.4", "1.2.3.4.5:6", "1.2:3:4", "1.2:", "1.2:/x", "..", ".",
        "http://a", "https://a", "HTTP://a", "//a", "http:/a", "http://", "https://", "a/b",
        "10.0.0.1:port", "0", "0.0.0.0", ":80", "a:", "[::1]", "exa mple.com", "ünïcode",
        "a/b/c", "localhost/A/B", "127.0.0.1x", "1.2x", "9" .repeat(40))
    for (u in urls) check("normalize($u)", Legacy.normalizeUrl(u), RustCore.normalizeUrl(u))

    // Tab operations over a spread of inputs.
    val names = listOf("", " ", "Chat", "  New  ", " ünï ", "\u001Cx\u001C", "a\tb")
    val emojis = listOf(null, "", " ", "💬", " ☁️ ", "\u001F")
    val seeds = listOf(
        listOf(LTab("a", "Chat", "http://localhost:5173/models/chat", "💬"),
               LTab("b", "CloudCLI", "http://localhost:4001", "☁️")),
        listOf(LTab("a", "Only", "http://x", null)),
        emptyList(),
        listOf(LTab("a", "A", "u", null), LTab("b", "B", "v", null), LTab("c", "C", "w", null))
    )
    for (seed in seeds) for (n in names) for (u in urls.take(12)) for (e in emojis) {
        val l = seed.toMutableList(); val r = parseTabs(tabsJson(seed))
        val lr = Legacy.add(l, n, u, e)
        val rr = JSONObject(RustCore.addTab(tabsJson(seed), n, u, e))
        val rres = if (rr.optBoolean("ok")) "ok" else rr.optString("error")
        check("add(${seed.size},$n,$u,$e)", lr, rres)
        if (lr == "ok") {
            val rTabs = parseTabs(rr.getJSONArray("tabs").toString())
            check("add-tabs($n,$u,$e)", l.map { it.name to it.url to (it.emoji ?: "") }, rTabs.map { it.name to it.url to (it.emoji ?: "") })
        }
    }
    for (seed in seeds) for (i in -1..seed.size) for (n in names) for (u in urls.take(12)) {
        val l = seed.toMutableList()
        val lr = Legacy.edit(l, i, n, u, "x")
        val rr = JSONObject(RustCore.editTab(tabsJson(seed), i, n, u, "x"))
        val rres = if (rr.optBoolean("ok")) "ok" else rr.optString("error")
        check("edit($i,$n,$u)", lr, rres)
        if (lr == "ok") {
            val rTabs = parseTabs(rr.getJSONArray("tabs").toString())
            check("edit-tabs($i,$n,$u)", l.map { it.name to it.url to (it.emoji ?: "") }, rTabs.map { it.name to it.url to (it.emoji ?: "") })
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
