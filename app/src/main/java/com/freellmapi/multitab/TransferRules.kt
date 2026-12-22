package com.freellmapi.multitab

import org.json.JSONArray
import java.net.URLDecoder

/**
 * Pure-JVM port of `rust/freellmapi-core/src/transfer.rs`.
 *
 * These are the rules behind the file picker and the download engine: MIME
 * resolution that never locks a user out of a file, filename sanitizing, and
 * `Content-Disposition` parsing. The Rust core is preferred at runtime; this
 * fallback keeps the app working when the native library is absent.
 *
 * Kept free of Android types so it can be unit tested on a desktop JVM.
 */
object TransferRules {

    /** Extension → MIME type, mirroring the Rust table. */
    private val EXTENSION_MIME = mapOf(
        // Images
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
        "webp" to "image/webp", "gif" to "image/gif", "bmp" to "image/bmp",
        "svg" to "image/svg+xml", "ico" to "image/x-icon", "heic" to "image/heic",
        "heif" to "image/heif", "avif" to "image/avif",
        // Video
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mkv" to "video/x-matroska",
        "webm" to "video/webm", "mov" to "video/quicktime", "avi" to "video/x-msvideo",
        "3gp" to "video/3gpp", "ts" to "video/mp2t",
        // Audio
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "m4a" to "audio/mp4",
        "ogg" to "audio/ogg", "opus" to "audio/opus", "flac" to "audio/flac",
        "aac" to "audio/aac",
        // Documents
        "pdf" to "application/pdf", "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "epub" to "application/epub+zip", "rtf" to "application/rtf",
        // Subtitles and plain text
        "srt" to "application/x-subrip", "vtt" to "text/vtt",
        "ass" to "text/x-ssa", "ssa" to "text/x-ssa",
        "txt" to "text/plain", "log" to "text/plain",
        "md" to "text/markdown", "markdown" to "text/markdown",
        // Data / config
        "json" to "application/json", "jsonl" to "application/x-ndjson",
        "ndjson" to "application/x-ndjson", "csv" to "text/csv",
        "tsv" to "text/tab-separated-values", "yaml" to "application/yaml",
        "yml" to "application/yaml", "toml" to "application/toml",
        "ini" to "text/plain", "conf" to "text/plain", "cfg" to "text/plain",
        "env" to "text/plain", "xml" to "application/xml",
        "html" to "text/html", "htm" to "text/html", "css" to "text/css",
        "sql" to "application/sql", "sh" to "application/x-sh",
        "bash" to "application/x-sh", "zsh" to "application/x-sh",
        "py" to "text/x-python", "js" to "text/javascript",
        "mjs" to "text/javascript", "cjs" to "text/javascript",
        "jsx" to "text/javascript", "tsx" to "text/typescript",
        "rs" to "text/rust", "kt" to "text/x-kotlin", "kts" to "text/x-kotlin",
        "java" to "text/x-java-source", "c" to "text/x-c", "h" to "text/x-c",
        "cpp" to "text/x-c++", "cc" to "text/x-c++", "hpp" to "text/x-c++",
        "go" to "text/x-go", "rb" to "text/x-ruby", "php" to "text/x-php",
        "swift" to "text/x-swift", "lua" to "text/x-lua",
        // Archives and packages
        "zip" to "application/zip", "tar" to "application/x-tar",
        "gz" to "application/gzip", "tgz" to "application/gzip",
        "bz2" to "application/x-bzip2", "xz" to "application/x-xz",
        "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar",
        "apk" to "application/vnd.android.package-archive", "jar" to "application/java-archive",
        // Fonts
        "ttf" to "font/ttf", "otf" to "font/otf",
        "woff" to "font/woff", "woff2" to "font/woff2"
    )

    private val PREFERRED_EXTENSION = mapOf(
        "image/jpeg" to "jpg", "video/mp4" to "mp4", "audio/mpeg" to "mp3",
        "text/plain" to "txt", "text/markdown" to "md", "application/json" to "json",
        "text/csv" to "csv", "application/zip" to "zip", "application/gzip" to "gz",
        "application/yaml" to "yaml", "text/javascript" to "js",
        "text/x-c" to "c", "text/x-c++" to "cpp", "application/x-sh" to "sh"
    )

    private val SAFE_FAMILIES = setOf("image/*", "video/*", "audio/*")

    private val MIME_RE = Regex("^[A-Za-z0-9.+_-]+/[A-Za-z0-9.+_*-]+$")

    /** Preferred extension for a MIME type, or null. */
    fun extensionForMime(mime: String): String? {
        val key = mime.trim().lowercase()
        return PREFERRED_EXTENSION[key] ?: EXTENSION_MIME.entries.firstOrNull { it.value == key }?.key
    }

    /**
     * Turn a WebView `accept` list into MIME types.
     *
     * Returns the any-file wildcard for empty/blank input, an explicit wildcard, an unknown
     * extension, or a malformed MIME string — never a filter that could hide a
     * file the user wants to pick.
     */
    fun resolveAcceptTypes(rawTypes: Array<String>?): List<String> {
        val out = LinkedHashSet<String>()
        var wildcard = false
        rawTypes?.forEach { raw ->
            raw.split(',').forEach { part ->
                val token = part.trim().lowercase()
                if (token.isEmpty() || token == "*/*") {
                    wildcard = true
                } else if (token.contains('/')) {
                    if (isValidMime(token)) out.add(token) else wildcard = true
                } else {
                    val ext = token.trimStart('.')
                    val mime = EXTENSION_MIME[ext]
                    if (mime != null) out.add(mime) else wildcard = true
                }
            }
        }
        return if (wildcard || out.isEmpty()) listOf("*/*") else out.toList()
    }

    /** True only for pure media families, the one filter safe for OEM pickers. */
    fun isSafePickerFilter(resolved: List<String>): Boolean =
        resolved.isNotEmpty() && resolved.all { it in SAFE_FAMILIES }

    /** The MIME types to pass to the picker: a media-only filter when that is
     * safe, otherwise the any-file wildcard (and the caller omits EXTRA_MIME_TYPES). */
    fun pickerMimeTypes(rawTypes: Array<String>?): List<String> {
        val resolved = resolveAcceptTypes(rawTypes)
        return if (isSafePickerFilter(resolved)) resolved else listOf("*/*")
    }

    private fun isIllegal(c: Char): Boolean =
        c.isISOControl() || c in "/\\<>:\"|?*"

    private fun truncate(name: String, max: Int): String {
        if (name.length <= max) return name
        val dot = name.lastIndexOf('.')
        val hasExt = dot > 0 && dot < name.length - 1
        val suffix = if (hasExt) name.substring(dot) else ""
        val keep = (max - suffix.length).coerceAtLeast(1)
        val stem = name.substring(0, if (hasExt) dot else name.length)
            .take(keep)
            .trimEnd('.', ' ')
            .ifEmpty { "_" }
        return stem + suffix
    }

    /** Safe display name for Downloads: no paths, no traversal, capped at 180 chars. */
    fun sanitizeFilename(input: String?, mime: String?, fallback: String = "download"): String {
        val leaf = (input ?: "").replace('\\', '/').substringAfterLast('/')
        var name = leaf.replace("..", "")
            .map { if (isIllegal(it)) '_' else it }
            .joinToString("")
            .trim('.', ' ')
        if (name.isEmpty()) name = fallback.trim()
        if (name.isEmpty()) name = "download"
        val hasExt = name.lastIndexOf('.').let { it > 0 && it < name.length - 1 }
        if (!hasExt) {
            val ext = mime?.let { extensionForMime(it) }
            if (!ext.isNullOrBlank() && !name.lowercase().endsWith(".$ext")) name = "$name.$ext"
        }
        return truncate(name, 180)
    }

    private fun percentDecode(value: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3)
                val v = hex.toIntOrNull(16)
                if (v != null) { out.write(v); i += 3; continue }
            }
            out.write(c.code and 0xFF)
            i++
        }
        return out.toByteArray()
    }

    private fun decodeName(raw: String): String? {
        val name = raw.trim().trim('"').trim()
        return name.ifEmpty { null }
    }

    /**
     * Filename from a `Content-Disposition` header: RFC 5987 `filename*=`
     * first, then quoted `filename="…"`, then unquoted `filename=…`.
     */
    fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val lower = header.lowercase()

        var from = 0
        while (true) {
            val pos = lower.indexOf("filename*=", from)
            if (pos < 0) break
            val start = pos + "filename*=".length
            val rest = header.substring(start)
            val end = rest.indexOf(';').let { if (it < 0) rest.length else it }
            val value = rest.substring(0, end).trim().trim('"')
            val parts = value.split("'", limit = 3)
            if (parts.size == 3) {
                val charset = parts[0].trim().lowercase()
                if (charset.isEmpty() || charset == "utf-8") {
                    val decoded = String(percentDecode(parts[2]), Charsets.UTF_8)
                    decodeName(decoded)?.let { return it }
                }
            }
            from = start
            if (from >= header.length) break
        }

        from = 0
        while (true) {
            val pos = lower.indexOf("filename=", from)
            if (pos < 0) break
            val start = pos + "filename=".length
            val rest = header.substring(start)
            val result = if (rest.startsWith("\"")) {
                val q = rest.indexOf('"', 1)
                if (q >= 0) {
                    Pair(rest.substring(1, q), q + 2)
                } else {
                    Pair(rest.substring(1), rest.length)
                }
            } else {
                val end = rest.indexOf(';').let { if (it < 0) rest.length else it }
                Pair(rest.substring(0, end).trim(), end)
            }
            val value = result.first
            val consumed = result.second
            decodeName(value)?.let { return it }
            from = start + consumed
            if (from >= header.length) break
        }
        return null
    }

    /** Build the JSON array string the native side accepts for [resolveAcceptTypes]. */
    fun acceptTypesJson(rawTypes: Array<String>?): String {
        val arr = JSONArray()
        rawTypes?.forEach { arr.put(it) }
        return arr.toString()
    }

    /** Decode a URI-encoded `a.download` hint defensively ("" when absent). */
    fun decodeDownloadHint(name: String?): String? {
        if (name.isNullOrBlank()) return null
        return try { URLDecoder.decode(name, "UTF-8") } catch (_: Throwable) { name }
    }

    private fun isValidMime(value: String): Boolean {
        val parts = value.split('/', limit = 2)
        if (parts.size != 2) return false
        val (kind, subtype) = parts[0] to parts[1]
        if (kind.isEmpty() || subtype.isEmpty() || subtype.contains('/')) return false
        val ok = { s: String -> s.all { it.isLetterOrDigit() || it in ".+-_*" } }
        return ok(kind) && ok(subtype)
    }
}