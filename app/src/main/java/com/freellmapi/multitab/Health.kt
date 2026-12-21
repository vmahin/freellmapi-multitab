package com.freellmapi.multitab

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL

/**
 * Pure-Kotlin fallback for the Rust health checks plus the shared status model
 * used by the drawer dots and latency labels.
 */
object Health {

    /** Health result for one URL, as returned by RustCore.checkUrlHealth / checkTabsHealth. */
    data class Result(
        val tabId: String?,
        val name: String?,
        val url: String,
        val host: String,
        val port: Int,
        val reachable: Boolean,
        val latencyMs: Long?,
        val httpStatus: Int?,
        val error: String?
    ) {
        fun toJson(withTab: Boolean): JSONObject {
            val o = JSONObject()
            o.put("url", url)
            o.put("host", host)
            o.put("port", port)
            o.put("reachable", reachable)
            o.put("latencyMs", latencyMs ?: JSONObject.NULL)
            o.put("httpStatus", httpStatus ?: JSONObject.NULL)
            o.put("error", error ?: JSONObject.NULL)
            if (withTab) {
                o.put("tabId", tabId ?: "")
                o.put("name", name ?: "")
            }
            return o
        }

        companion object {
            fun fromJson(o: JSONObject, requireTab: Boolean): Result? {
                val url = o.optString("url")
                if (url.isEmpty()) return null
                if (requireTab && o.optString("tabId").isEmpty()) return null
                val host = o.optString("host")
                val port = o.optInt("port", 0)
                return Result(
                    tabId = if (requireTab) o.optString("tabId") else null,
                    name = if (requireTab) o.optString("name") else null,
                    url = url,
                    host = host,
                    port = port,
                    reachable = o.optBoolean("reachable", false),
                    latencyMs = if (o.isNull("latencyMs")) null else o.optLong("latencyMs"),
                    httpStatus = if (o.isNull("httpStatus")) null else o.optInt("httpStatus"),
                    error = if (o.isNull("error")) null else o.optString("error")
                )
            }
        }
    }

    /** UI status for a tab's health dot. */
    enum class Status { CHECKING, ONLINE, OFFLINE, UNKNOWN }

    /** Formats the secondary label under a tab name, e.g. "12ms", "Refused", "Timeout". */
    fun statusLabel(result: Result?): String {
        if (result == null) return "Checking…"
        if (result.reachable) {
            val ms = result.latencyMs
            return if (ms != null) "${ms}ms" else "Online"
        }
        val err = result.error?.lowercase() ?: ""
        val label = when {
            err.contains("refused") -> "Refused"
            err.contains("timeout") || err.contains("timed out") -> "Timeout"
            err.contains("host") || err.contains("resolve") || err.contains("lookup") -> "No host"
            err.contains("cleartext") -> "Blocked"
            err.contains("reset") -> "Reset"
            else -> "Offline"
        }
        val status = result.httpStatus
        return if (status != null && status > 0) "$label ($status)" else label
    }

    fun statusOf(result: Result?): Status = when {
        result == null -> Status.CHECKING
        result.reachable -> Status.ONLINE
        else -> Status.OFFLINE
    }

    /** Probe a URL with a socket connect and a best-effort HTTP GET. */
    fun checkUrlHealthFallback(url: String, timeoutMs: Int): String {
        return probe(null, null, url, timeoutMs).toJson(withTab = false).toString()
    }

    /** Probe every tab in the JSON array. */
    fun checkTabsHealthFallback(tabsJson: String, timeoutMs: Int): String {
        val array = JSONArray()
        try {
            val tabs = JSONArray(tabsJson)
            for (i in 0 until tabs.length()) {
                val tab = tabs.optJSONObject(i) ?: continue
                val url = tab.optString("url")
                if (url.isEmpty()) continue
                val res = probe(tab.optString("id"), tab.optString("name"), url, timeoutMs)
                array.put(res.toJson(withTab = true))
            }
        } catch (_: Throwable) {
            // Return whatever we collected.
        }
        return array.toString()
    }

    /** True when the given URL answers a TCP connection within the timeout. */
    fun isReachableFallback(url: String, timeoutMs: Int): Boolean {
        val hp = UrlRules.parseHostPort(url) ?: return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(hp.first, hp.second), timeoutMs)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun probe(tabId: String?, name: String?, url: String, timeoutMs: Int): Result {
        val hp = UrlRules.parseHostPort(url)
            ?: return Result(tabId, name, url, "", 0, false, null, null, "Invalid URL")
        val host = hp.first
        val port = hp.second
        val start = System.nanoTime()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val latency = (System.nanoTime() - start) / 1_000_000
                var httpStatus: Int? = null
                try {
                    val path = runCatching { URL(url).file.ifEmpty { "/" } }.getOrDefault("/")
                    val req = "HEAD $path HTTP/1.0\r\nHost: $host\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                    val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    val statusLine = reader.readLine() ?: ""
                    val parts = statusLine.split(' ')
                    if (parts.size >= 2) httpStatus = parts[1].toIntOrNull()
                } catch (_: Throwable) {
                    // Socket is reachable even if HTTP status is unavailable.
                }
                return Result(tabId, name, url, host, port, true, latency, httpStatus, null)
            }
        } catch (t: Throwable) {
            val msg = when {
                t is java.net.SocketTimeoutException -> "timeout"
                t is java.net.ConnectException -> "connection refused"
                t is java.net.UnknownHostException -> "host not found"
                else -> t.message ?: t.javaClass.simpleName
            }
            return Result(tabId, name, url, host, port, false, null, null, msg)
        }
    }
}
