package com.freellmapi.multitab

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Streaming download engine.
 *
 * Three paths feed one sink:
 *  - a chunked JS blob streamer ([beginStreamDownload] / [writeStreamChunk] / [finishStreamDownload]),
 *  - a native `HttpURLConnection` streamer for `http(s)` URLs (cookies, referer, redirects),
 *  - the system `DownloadManager` for public URLs, whose result is now queried properly.
 *
 * Every path writes straight to `MediaStore` (API 29+) or a temp file in
 * Downloads (API <= 28), so file size never matters: memory stays flat.
 */
class DownloadEngine(
    private val activity: Activity,
    private val executor: ExecutorService,
    private val isAllowed: (tabId: String) -> Boolean,
    private val toast: (String) -> Unit
) {

    private val appContext: Context get() = activity.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val sessions = ConcurrentHashMap<String, Session>()
    private val history = DownloadHistory(activity)

    /** Filename hints from `a.download`, keyed by URL, consumed once. */
    private val nextFilename = ConcurrentHashMap<String, String>()

    /** Blob URLs a page already handed to the chunked streamer (skip duplicate events). */
    private val handledBlobs = ConcurrentHashMap<String, Long>()

    private val notificationPermissionRequested = AtomicBoolean(false)
    private val dmReceiverRegistered = AtomicBoolean(false)

    private var dmReceiver: BroadcastReceiver? = null

    /** One in-flight transfer. */
    private class Session(
        val id: String,
        val tabId: String,
        val displayName: String,
        val mime: String,
        var totalBytes: Long,
        val notificationId: Int
    ) {
        var stream: OutputStream? = null
        var mediaStoreUri: Uri? = null
        var legacyFile: File? = null
        var written: Long = 0
        var cancelled = false
        var lastNotified = 0L
        var failedReason: String? = null
    }

    companion object {
        private const val TAG = "FreeLLMDownload"
        private const val CHANNEL_ID = "downloads"
        private const val NOTIFICATION_BASE = 4200
        private const val FREE_SPACE_BUFFER = 64L * 1024L * 1024L
        private const val HTTP_BUFFER = 64 * 1024
        private const val PROGRESS_INTERVAL_MS = 400L
        private const val ACTION_CANCEL = "com.freellmapi.multitab.CANCEL_DOWNLOAD"
        private const val EXTRA_SESSION = "session"
        private const val PERMISSION_POST_NOTIFICATIONS = 3003
    }

    init {
        ensureChannel()
    }

    // ---------------------------------------------------------------- history

    /** Number of entries currently in the in-app list. */
    fun historySize(): Int = history.entries().size

    fun historyEntries(): List<DownloadHistory.Entry> = history.entries()

    fun clearHistory() = history.clear()

    // ------------------------------------------------------- JS bridge entry

    /**
     * Start a chunked transfer. Returns JSON
     * `{"ok":true,"sessionId":..,"fileName":..}` or `{"ok":false,"error":..}`.
     */
    fun beginStreamDownload(tabId: String, suggestedName: String?, mime: String?, totalBytes: Long): String {
        if (!isAllowed(tabId)) return errorJson("Downloads are only allowed from local/private hosts")
        val type = mime?.takeIf { it.isNotBlank() } ?: guessMimeFromName(suggestedName)
        val name = CoreBridge.sanitizeFilename(suggestedName, type, "download_${System.currentTimeMillis()}")
        val needed = if (totalBytes > 0) totalBytes else 0L
        val spaceError = checkFreeSpace(needed)
        if (spaceError != null) return errorJson(spaceError)

        val id = "s${System.nanoTime()}"
        val session = Session(id, tabId, name, type, totalBytes, NOTIFICATION_BASE + sessions.size)
        return try {
            openSink(session)
            sessions[id] = session
            requestNotificationPermissionOnce()
            updateProgressNotification(session, force = true)
            val body = org.json.JSONObject()
                .put("ok", true)
                .put("sessionId", id)
                .put("fileName", name)
            body.toString()
        } catch (t: Throwable) {
            Log.w(TAG, "begin failed", t)
            cleanupSession(session, deleteFile = true)
            errorJson("Could not start the download: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Write one base64 chunk. Returns false when the transfer must stop. */
    fun writeStreamChunk(sessionId: String, base64Chunk: String): Boolean {
        val session = sessions[sessionId] ?: return false
        if (session.cancelled) return false
        val stream = session.stream ?: return false
        return try {
            val bytes = android.util.Base64.decode(base64Chunk, android.util.Base64.DEFAULT)
            stream.write(bytes)
            session.written += bytes.size
            updateProgressNotification(session, force = false)
            true
        } catch (t: Throwable) {
            session.failedReason = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "chunk write failed", t)
            false
        }
    }

    /** Flush, publish the entry and post the completion notification. */
    fun finishStreamDownload(sessionId: String): Boolean {
        val session = sessions.remove(sessionId) ?: return false
        return try {
            session.stream?.flush()
            session.stream?.close()
            val uri = publish(session)
            notifyComplete(session, uri)
            history.add(DownloadHistory.Entry(session.displayName, session.mime, session.written, uri?.toString(), "Saved", System.currentTimeMillis()))
            toast("Saved: ${session.displayName}")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "finish failed", t)
            abort(session, "Could not finish the file: ${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    /** Stop a transfer, remove the partial entry and tell the user why. */
    fun abortStreamDownload(sessionId: String, reason: String?) {
        val session = sessions.remove(sessionId) ?: return
        abort(session, reason ?: "Cancelled")
    }

    /** Decode a `data:` URL and write it through the same sink, off the UI thread. */
    fun saveDataUrl(tabId: String, url: String) {
        if (!isAllowed(tabId)) {
            toast("Downloads are only allowed from local/private hosts")
            return
        }
        val meta = CoreBridge.parseDataUrlMeta(url)
        val mime = meta.optNonNullString("mime") ?: "application/octet-stream"
        executor.execute {
            var session: Session? = null
            try {
                val bytes = CoreBridge.decodeDataUrl(url)
                val spaceError = checkFreeSpace(bytes.size.toLong())
                if (spaceError != null) { onDownloadError(spaceError); return@execute }
                val name = CoreBridge.sanitizeFilename("download_${System.currentTimeMillis()}", mime, "download")
                val id = "d${System.nanoTime()}"
                val s = Session(id, tabId, name, mime, bytes.size.toLong(), NOTIFICATION_BASE + sessions.size)
                openSink(s)
                sessions[id] = s
                session = s
                s.stream?.write(bytes)
                s.written = bytes.size.toLong()
                s.stream?.flush()
                s.stream?.close()
                sessions.remove(id)
                val uri = publish(s)
                notifyComplete(s, uri)
                history.add(DownloadHistory.Entry(name, mime, bytes.size.toLong(), uri?.toString(), "Saved", System.currentTimeMillis()))
                toast("Saved: $name")
            } catch (t: Throwable) {
                Log.w(TAG, "data url download failed", t)
                session?.let { s ->
                    sessions.remove(s.id)
                    abort(s, describe(t))
                } ?: onDownloadError(describe(t))
            }
        }
    }

    /** Exact failure text for the page (replaces the old generic toast). */
    fun onDownloadError(reason: String?) {
        val text = reason?.takeIf { it.isNotBlank() } ?: "unknown error"
        toast("Download failed: $text")
    }

    fun markBlobHandled(url: String) {
        handledBlobs[url] = System.currentTimeMillis()
        pruneHandledBlobs()
    }

    fun wasBlobHandled(url: String): Boolean =
        handledBlobs[url]?.let { System.currentTimeMillis() - it < 5000 } == true

    fun registerNextFilename(url: String, name: String?) {
        val hint = name?.takeIf { it.isNotBlank() } ?: return
        nextFilename[url] = hint
    }

    private fun pruneHandledBlobs() {
        val cutoff = System.currentTimeMillis() - 10_000
        handledBlobs.entries.removeIf { it.value < cutoff }
    }

    // -------------------------------------------------------------- native HTTP

    /** Stream an `http(s)` URL with cookies, referer and exact error reporting. */
    fun downloadWithHttp(tabId: String, url: String, userAgent: String?, referer: String?, mime: String?, disposition: String?) {
        if (!isAllowed(tabId)) {
            toast("Downloads are only allowed from local/private hosts")
            return
        }
        executor.execute {
            var connection: HttpURLConnection? = null
            var session: Session? = null
            try {
                connection = openFollowingRedirects(url, userAgent, referer)
                val status = connection.responseCode
                if (status !in 200..299) {
                    val message = connection.responseMessage?.takeIf { it.isNotBlank() } ?: httpStatusText(status)
                    onDownloadError("HTTP $status $message")
                    return@execute
                }
                val type = connection.contentType?.substringBefore(';')?.trim()
                    ?.takeIf { it.isNotBlank() } ?: mime ?: guessMimeFromName(url)
                val total = connection.contentLengthLong
                val spaceError = checkFreeSpace(if (total > 0) total else 0)
                if (spaceError != null) { onDownloadError(spaceError); return@execute }

                val hinted = nextFilename.remove(url)
                val headerName = CoreBridge.parseContentDispositionFilename(connection.getHeaderField("Content-Disposition"))
                    ?: CoreBridge.parseContentDispositionFilename(disposition)
                val guessed = android.webkit.URLUtil.guessFileName(url, disposition, type)
                val name = CoreBridge.sanitizeFilename(headerName ?: hinted ?: guessed, type, "download")

                val id = "h${System.nanoTime()}"
                session = Session(id, tabId, name, type, if (total > 0) total else 0L, NOTIFICATION_BASE + sessions.size)
                openSink(session)
                sessions[id] = session
                requestNotificationPermissionOnce()
                updateProgressNotification(session, force = true)

                connection.inputStream.use { input ->
                    copyWithProgress(input, session)
                }
                session.stream?.flush()
                session.stream?.close()
                if (session.cancelled) {
                    abort(session, "Cancelled")
                    return@execute
                }
                sessions.remove(id)
                val uri = publish(session)
                notifyComplete(session, uri)
                history.add(DownloadHistory.Entry(session.displayName, session.mime, session.written, uri?.toString(), "Saved", System.currentTimeMillis()))
                toast("Saved: ${session.displayName}")
            } catch (t: Throwable) {
                Log.w(TAG, "http download failed", t)
                val current = session
                if (current != null) {
                    sessions.remove(current.id)
                    abort(current, describe(t))
                } else {
                    onDownloadError(describe(t))
                }
            } finally {
                try { connection?.disconnect() } catch (_: Throwable) {}
            }
        }
    }

    private fun copyWithProgress(input: InputStream, session: Session) {
        val buffer = ByteArray(HTTP_BUFFER)
        while (true) {
            if (session.cancelled) return
            val read = input.read(buffer)
            if (read <= 0) break
            session.stream?.write(buffer, 0, read)
            session.written += read
            updateProgressNotification(session, force = false)
        }
    }

    private fun openFollowingRedirects(url: String, userAgent: String?, referer: String?): HttpURLConnection {
        var current = url
        var redirects = 0
        while (true) {
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                requestMethod = "GET"
                setRequestProperty("Accept", "*/*")
                userAgent?.takeIf { it.isNotBlank() }?.let { setRequestProperty("User-Agent", it) }
                referer?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Referer", it) }
                CookieManager.getInstance().getCookie(current)?.let { setRequestProperty("Cookie", it) }
            }
            val status = connection.responseCode
            if (status in 300..399 && redirects < 5) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) return connection
                current = URL(URL(current), location).toString()
                redirects++
                continue
            }
            return connection
        }
    }

    /**
     * Public URLs handed to the system DownloadManager. The completion receiver
     * queries the real status instead of assuming success.
     */
    fun downloadWithManager(tabId: String, url: String, userAgent: String?, disposition: String?, mime: String?) {
        if (!isAllowed(tabId)) {
            toast("Downloads are only allowed from local/private hosts")
            return
        }
        val type = mime?.takeIf { it.isNotBlank() } ?: guessMimeFromName(url)
        val suggested = CoreBridge.parseContentDispositionFilename(disposition)
            ?: nextFilename.remove(url)
            ?: android.webkit.URLUtil.guessFileName(url, disposition, type)
        val name = CoreBridge.sanitizeFilename(suggested, type, "download")
        try {
            val request = android.app.DownloadManager.Request(Uri.parse(url)).apply {
                userAgent?.takeIf { it.isNotBlank() }?.let { addRequestHeader("User-Agent", it) }
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                setMimeType(type)
                setTitle(name)
                setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            }
            val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as? android.app.DownloadManager ?: run {
                onDownloadError("DownloadManager unavailable")
                return
            }
            val id = dm.enqueue(request)
            registerDownloadManagerReceiver(dm, id, name, type)
            toast("Downloading: $name")
        } catch (t: Throwable) {
            Log.w(TAG, "enqueue failed", t)
            onDownloadError(describe(t))
        }
    }

    private fun registerDownloadManagerReceiver(dm: android.app.DownloadManager, id: Long, name: String, mime: String) {
        if (dmReceiverRegistered.compareAndSet(false, true)) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val finished = intent?.getLongExtra(android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: return
                    executor.execute { resolveManagerResult(dm, finished) }
                }
            }
            dmReceiver = receiver
            val filter = IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    appContext.registerReceiver(receiver, filter)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "receiver registration failed", t)
                dmReceiverRegistered.set(false)
                dmReceiver = null
            }
        }
        pendingManagerNames[id] = Pair(name, mime)
    }

    private val pendingManagerNames = ConcurrentHashMap<Long, Pair<String, String>>()

    private fun resolveManagerResult(dm: android.app.DownloadManager, id: Long) {
        val (name, mime) = pendingManagerNames.remove(id) ?: Pair("download", "application/octet-stream")
        var status = -1
        var reason = -1
        var localUri: Uri? = null
        try {
            dm.query(android.app.DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val statusIdx = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_STATUS)
                    val reasonIdx = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_REASON)
                    val uriIdx = cursor.getColumnIndex(android.app.DownloadManager.COLUMN_LOCAL_URI)
                    if (statusIdx >= 0) status = cursor.getInt(statusIdx)
                    if (reasonIdx >= 0) reason = cursor.getInt(reasonIdx)
                    if (uriIdx >= 0) localUri = cursor.getString(uriIdx)?.let { Uri.parse(it) }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "query failed", t)
        }
        when (status) {
            android.app.DownloadManager.STATUS_SUCCESSFUL -> {
                history.add(DownloadHistory.Entry(name, mime, 0, localUri?.toString(), "Saved", System.currentTimeMillis()))
                toast("Saved: $name")
            }
            android.app.DownloadManager.STATUS_FAILED -> {
                val text = managerFailureText(reason)
                history.add(DownloadHistory.Entry(name, mime, 0, null, "Failed: $text", System.currentTimeMillis()))
                toast("Download failed: $text")
            }
            else -> { /* pending; nothing to report */ }
        }
    }

    private fun managerFailureText(reason: Int): String = when (reason) {
        android.app.DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough storage space"
        android.app.DownloadManager.ERROR_HTTP_DATA_ERROR -> "Network error while downloading"
        android.app.DownloadManager.ERROR_DEVICE_NOT_FOUND -> "Storage not available"
        android.app.DownloadManager.ERROR_CANNOT_RESUME -> "Download could not be resumed"
        android.app.DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Too many redirects"
        android.app.DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Unexpected HTTP response"
        android.app.DownloadManager.ERROR_FILE_ERROR -> "Could not write the file"
        android.app.DownloadManager.ERROR_UNKNOWN -> "Unknown error"
        in 400..599 -> "HTTP $reason"
        else -> "Error $reason"
    }

    // ---------------------------------------------------------------- plumbing

    private fun openSink(session: Session) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, session.displayName)
                put(MediaStore.Downloads.MIME_TYPE, session.mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = appContext.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Could not create the Downloads entry")
            session.mediaStoreUri = uri
            val out = appContext.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open the Downloads entry")
            session.stream = BufferedOutputStream(out, HTTP_BUFFER)
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists()) dir.mkdirs()
            val file = uniqueFile(dir, session.displayName)
            session.legacyFile = file
            session.stream = BufferedOutputStream(FileOutputStream(file), HTTP_BUFFER)
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists() && i < 1000) {
            candidate = File(dir, "$stem ($i)$ext")
            i++
        }
        return candidate
    }

    /** Publish a finished session and return the URI (null for legacy failure). */
    private fun publish(session: Session): Uri? {
        val uri = session.mediaStoreUri
        if (uri != null) {
            val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            try { appContext.contentResolver.update(uri, values, null, null) } catch (t: Throwable) { Log.w(TAG, "publish failed", t) }
            return uri
        }
        session.legacyFile?.let { file ->
            try {
                android.media.MediaScannerConnection.scanFile(appContext, arrayOf(file.absolutePath), arrayOf(session.mime), null)
            } catch (_: Throwable) {}
        }
        return session.legacyFile?.let { Uri.fromFile(it) }
    }

    private fun abort(session: Session, reason: String) {
        session.cancelled = true
        cleanupSession(session, deleteFile = true)
        cancelNotification(session)
        history.add(DownloadHistory.Entry(session.displayName, session.mime, session.written, null, "Failed: $reason", System.currentTimeMillis()))
        toast("Download failed: $reason")
    }

    private fun cleanupSession(session: Session, deleteFile: Boolean) {
        try { session.stream?.close() } catch (_: Throwable) {}
        session.stream = null
        if (deleteFile) {
            session.mediaStoreUri?.let { uri ->
                try { appContext.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            }
            session.legacyFile?.let { file -> try { file.delete() } catch (_: Throwable) {} }
        }
    }

    private fun checkFreeSpace(needed: Long): String? {
        return try {
            val stat = StatFs(Environment.getExternalStorageDirectory().absolutePath)
            val available = stat.availableBytes
            if (available < needed + FREE_SPACE_BUFFER) {
                val mb = available / (1024 * 1024)
                "Not enough storage space (${mb} MB free, need ${needed / (1024 * 1024)} MB)"
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun describe(t: Throwable): String = when (t) {
        is java.net.SocketTimeoutException -> "Connection timed out"
        is java.net.UnknownHostException -> "Host not found"
        is java.net.ConnectException -> "Connection refused"
        is java.io.IOException -> t.message ?: "Network error"
        else -> t.message ?: t.javaClass.simpleName
    }

    private fun httpStatusText(status: Int): String = when (status) {
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        408 -> "Request Timeout"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Download failed"
    }

    private fun guessMimeFromName(name: String?): String {
        val ext = name?.substringAfterLast('.', "")?.lowercase()
        if (!ext.isNullOrEmpty()) {
            val fromMap = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (!fromMap.isNullOrBlank()) return fromMap
            TransferRules.extensionForMime(ext)?.let { return it }
            val mapped = TransferRules.sanitizeFilename("x.$ext", null, "x")
            if (mapped != "x.$ext") return "application/octet-stream"
        }
        return "application/octet-stream"
    }

    // ---------------------------------------------------------- notifications

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
            description = "File download progress"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotificationChannelLow() { /* channel importance is fixed once created */ }

    private fun requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (!notificationPermissionRequested.compareAndSet(false, true)) return
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        // Never block the download on this; a denial only hides progress.
        try {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSION_POST_NOTIFICATIONS)
        } catch (_: Throwable) {}
    }

    private fun updateProgressNotification(session: Session, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - session.lastNotified < PROGRESS_INTERVAL_MS) return
        session.lastNotified = now
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(session.displayName)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, 0, true)
        val text = if (session.totalBytes > 0) {
            val percent = ((session.written * 100) / session.totalBytes).coerceIn(0, 100).toInt()
            builder.setProgress(100, percent, false)
            "Saving $percent%"
        } else {
            "Saving ${formatBytes(session.written)}"
        }
        builder.setContentText(text)
        cancelIntent(session)?.let { builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", it) }
        try { manager.notify(session.notificationId, builder.build()) } catch (_: Throwable) {}
    }

    private fun notifyComplete(session: Session, uri: Uri?) {
        cancelNotification(session)
        if (uri == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        val open = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, session.mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pending = PendingIntent.getActivity(
            appContext, session.notificationId, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Saved: ${session.displayName}")
            .setContentText(formatBytes(session.written))
            .setAutoCancel(true)
            .setContentIntent(pending)
        try { manager.notify(session.notificationId, builder.build()) } catch (_: Throwable) {}
    }

    private fun cancelIntent(session: Session): PendingIntent? {
        val intent = Intent(ACTION_CANCEL).setPackage(appContext.packageName).putExtra(EXTRA_SESSION, session.id)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.getBroadcast(appContext, session.notificationId, intent, flags)
        } else null
    }

    private fun cancelNotification(session: Session) {
        try {
            appContext.getSystemService(NotificationManager::class.java)?.cancel(session.notificationId)
        } catch (_: Throwable) {}
    }

    /** Register the cancel-action receiver; call once from the activity. */
    fun registerCancelReceiver() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val id = intent?.getStringExtra(EXTRA_SESSION) ?: return
                executor.execute { abortStreamDownload(id, "Cancelled") }
            }
        }
        val filter = IntentFilter(ACTION_CANCEL)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cancel receiver failed", t)
        }
    }

    /**
     * Abort every in-flight transfer (leaving no `IS_PENDING = 1` orphans) and
     * unregister receivers. Safe to call twice.
     */
    fun shutdown() {
        sessions.keys.toList().forEach { id ->
            sessions.remove(id)?.let { session ->
                session.cancelled = true
                cleanupSession(session, deleteFile = true)
                cancelNotification(session)
            }
        }
        try {
            dmReceiver?.let { appContext.unregisterReceiver(it) }
        } catch (_: Throwable) {}
        dmReceiver = null
        dmReceiverRegistered.set(false)
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.1f MB", mb)
        return String.format("%.2f GB", mb / 1024.0)
    }

    /** Open a saved file through `ACTION_VIEW`, falling back to a clear toast. */
    fun open(uriString: String?, mime: String) {
        val uri = uriString?.let { Uri.parse(it) } ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            activity.startActivity(intent)
        } catch (_: Exception) {
            toast("No app can open this file")
        }
    }

    /** Share a saved file through `ACTION_SEND`. */
    fun share(entry: DownloadHistory.Entry) {
        val uri = entry.uri?.let { Uri.parse(it) } ?: return
        val clip = ClipData.newUri(appContext.contentResolver, entry.name, uri)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = entry.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(Intent.createChooser(intent, "Share ${entry.name}"))
        } catch (_: Exception) {
            toast("No app can share this file")
        }
    }

    /** Run a body on the engine's executor (used by the JS bridge for writes). */
    fun runAsync(body: () -> Unit) {
        try { executor.execute(body) } catch (_: Throwable) {}
    }

    /** Create an executor for HTTP transfers; kept for callers that own it. */
    fun newExecutor(): ExecutorService = Executors.newFixedThreadPool(2)

    private fun errorJson(message: String): String {
        val obj = org.json.JSONObject().put("ok", false).put("error", message)
        return obj.toString()
    }
}