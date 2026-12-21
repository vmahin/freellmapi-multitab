package com.freellmapi.multitab

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Discovery model and pure-Kotlin fallback for the Rust port scanner.
 */
object PortScanner {

    /** Hosts pre-filled in the scanner dialog. */
    const val DEFAULT_HOSTS = "172.28.2.2, 127.0.0.1, 172.28.1.7"

    /** Ports probed when the dialog doesn't narrow them down. */
    val DEFAULT_PORTS = listOf(
        80, 443, 3000, 3001, 3002, 4000, 4001, 5000, 5173, 7860, 8000, 8080, 8081, 8443, 9000
    )

    data class Service(
        val host: String,
        val port: Int,
        val url: String,
        val name: String,
        val emoji: String,
        val latencyMs: Long?,
        val httpStatus: Int?,
        val title: String?,
        val server: String?,
        val alreadyAdded: Boolean
    ) {
        fun toJson(): JSONObject {
            val o = JSONObject()
            o.put("host", host)
            o.put("port", port)
            o.put("url", url)
            o.put("name", name)
            o.put("emoji", emoji)
            o.put("latencyMs", latencyMs ?: JSONObject.NULL)
            o.put("httpStatus", httpStatus ?: JSONObject.NULL)
            o.put("title", title ?: "")
            o.put("server", server ?: "")
            o.put("alreadyAdded", alreadyAdded)
            return o
        }

        companion object {
            fun fromJson(o: JSONObject): Service {
                return Service(
                    host = o.optString("host"),
                    port = o.optInt("port", 0),
                    url = o.optString("url"),
                    name = o.optString("name").ifEmpty { o.optString("url") },
                    emoji = o.optString("emoji"),
                    latencyMs = if (o.isNull("latencyMs")) null else o.optLong("latencyMs"),
                    httpStatus = if (o.isNull("httpStatus")) null else o.optInt("httpStatus"),
                    title = o.optString("title").takeIf { it.isNotEmpty() },
                    server = o.optString("server").takeIf { it.isNotEmpty() },
                    alreadyAdded = o.optBoolean("alreadyAdded", false)
                )
            }
        }
    }

    /** Split a comma/space separated host field into clean host tokens. */
    fun parseHosts(text: String): List<String> {
        return text.split(',', ' ', '\n', '\t')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    fun portsJson(ports: List<Int> = DEFAULT_PORTS): String {
        val arr = JSONArray()
        ports.forEach { arr.put(it) }
        return arr.toString()
    }

    /**
     * Connect-probe every host/port pair in parallel and return the contract JSON
     * array. Clients that answer with an HTTP status are reported as services.
     */
    fun scanPortsFallback(
        hostsJson: String,
        portsJson: String,
        existingUrlsJson: String,
        timeoutMs: Int
    ): String {
        val hosts = try {
            val arr = JSONArray(hostsJson)
            (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
        } catch (_: Throwable) {
            emptyList()
        }
        val ports = try {
            val arr = JSONArray(portsJson)
            (0 until arr.length()).map { arr.optInt(it, -1) }.filter { it in 1..65535 }
        } catch (_: Throwable) {
            DEFAULT_PORTS
        }
        val existing = try {
            val arr = JSONArray(existingUrlsJson)
            (0 until arr.length()).map { UrlRules.parseHostPort(arr.optString(it))?.let { hp -> "${hp.first}:${hp.second}" } }
                .filterNotNull().toSet()
        } catch (_: Throwable) {
            emptySet()
        }

        val pool = Executors.newFixedThreadPool(minOf(32, maxOf(1, hosts.size * ports.size)))
        val out = JSONArray()
        try {
            val futures = hosts.flatMap { host ->
                ports.map { port ->
                    pool.submit(Callable {
                        probe(host, port, timeoutMs, existing)
                    })
                }
            }
            for (f in futures) {
                val svc = try {
                    f.get(timeoutMs.toLong() + 500, TimeUnit.MILLISECONDS)
                } catch (_: Throwable) {
                    null
                }
                if (svc != null) out.put(svc.toJson())
            }
        } finally {
            pool.shutdownNow()
        }
        return out.toString()
    }

    private fun probe(host: String, port: Int, timeoutMs: Int, existing: Set<String>): Service? {
        val start = System.nanoTime()
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val latency = (System.nanoTime() - start) / 1_000_000
                var status: Int? = null
                var title: String? = null
                var server: String? = null
                try {
                    val req = "GET / HTTP/1.0\r\nHost: $host\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
                    socket.getOutputStream().flush()
                    val input = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    var line = input.readLine()
                    var remain = 40
                    while (line != null && remain-- > 0) {
                        if (line.startsWith("HTTP/")) {
                            status = line.split(' ').getOrNull(1)?.toIntOrNull()
                        } else if (line.startsWith("Server:", ignoreCase = true)) {
                            server = line.substringAfter(':').trim()
                        } else if (line.startsWith("<title>", ignoreCase = true)) {
                            title = line.substringAfter('>').substringBefore('<').trim()
                            break
                        }
                        line = input.readLine()
                    }
                } catch (_: Throwable) {
                    // Connected but not an HTTP service.
                }
                // Only HTTP servers are useful for a WebView tab; skip bare TCP listeners.
                if (status == null) return null
                val url = "http://$host:$port"
                val key = "$host:$port"
                return Service(
                    host = host,
                    port = port,
                    url = url,
                    name = nameFor(host, port, title),
                    emoji = emojiFor(port),
                    latencyMs = latency,
                    httpStatus = status,
                    title = title,
                    server = server,
                    alreadyAdded = existing.contains(key) || existing.contains("$host:$port")
                )
            }
        } catch (_: Throwable) {
            return null
        }
    }

    private fun nameFor(host: String, port: Int, title: String?): String {
        if (!title.isNullOrBlank()) return title
        return when (port) {
            3001 -> "Chat"
            3002 -> "CloudCLI"
            5173 -> "Vite"
            7860 -> "Gradio"
            8080 -> "HTTP $host"
            else -> "$host:$port"
        }
    }

    private fun emojiFor(port: Int): String = when (port) {
        3001 -> "💬"
        3002 -> "☁️"
        else -> "🌐"
    }
}