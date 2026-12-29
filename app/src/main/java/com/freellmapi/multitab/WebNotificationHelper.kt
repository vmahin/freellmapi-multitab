package com.freellmapi.multitab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Notification channels, posting, active-notification bookkeeping, rate limiting,
 * icon loading and the dismiss receiver for website notifications.
 *
 * Every posted notification uses the deterministic ID from the Rust/Kotlin
 * notification policy (`10_000..=Int.MAX_VALUE`), so it never collides with the
 * reserved app IDs used by downloads, keep-alive and the test notification.
 */
object WebNotificationHelper {

    private const val TAG = "FreeLLMNotify"

    const val CHANNEL_WEB = "web_notifications"
    const val CHANNEL_KEEP_ALIVE = "keep_alive"
    const val CHANNEL_DOWNLOADS = "downloads"

    /** Reserved app notification IDs (outside the website `10_000..=MAX` range). */
    const val TEST_NOTIFICATION_ID = 1000
    const val KEEP_ALIVE_NOTIFICATION_ID = 1001

    const val ACTION_NOTIFY_DISMISS = "com.freellmapi.multitab.NOTIFY_DISMISS"
    const val EXTRA_CLIENT_ID = "clientId"
    const val EXTRA_ORIGIN = "origin"
    const val EXTRA_TAB_ID = "tabId"

    const val EXTRA_OPEN_TAB_ID = "open_tab_id"
    const val EXTRA_NOTIF_CLIENT_ID = "notif_client_id"
    const val EXTRA_NOTIF_ORIGIN = "notif_origin"

    private const val MAX_PER_WINDOW = 5
    private const val WINDOW_MS = 10_000L
    private const val MAX_ACTIVE_PER_ORIGIN = 10
    private const val DUPLICATE_WINDOW_MS = 300L
    private const val CLICK_SUPPRESS_MS = 5_000L

    private const val MAX_ICON_BYTES = 256 * 1024
    private const val ICON_MAX_DIMENSION = 192
    private const val ICON_TIMEOUT_MS = 2_000

    /** Fires JS events back into the page. Set by MainActivity; called from any thread. */
    @Volatile
    var eventSink: ((tabId: String, clientId: String, event: String) -> Unit)? = null

    /** One posted website notification. */
    data class ActiveEntry(
        val clientId: String,
        val notifId: Int,
        val origin: String,
        val tabId: String,
        val tag: String,
        val title: String,
        val body: String,
        val silent: Boolean,
        val requireInteraction: Boolean,
        val renotify: Boolean,
        val dataJson: String?,
        val timestamp: Long
    )

    private val lock = Any()
    private val active = LinkedHashMap<String, ActiveEntry>()
    private val rateWindows = HashMap<String, ArrayDeque<Long>>()
    private val lastPayload = HashMap<String, Pair<String, Long>>()
    private val clickedAt = HashMap<String, Long>()
    private val seq = AtomicInteger(1)
    private val iconExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freellm-notif-icon").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Create the website and keep-alive channels (idempotent; API 26+). */
    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_WEB) == null) {
            val web = NotificationChannel(
                CHANNEL_WEB,
                "Website Notifications",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts and messages from websites open in FreeLLM Multi"
                enableVibration(true)
                enableLights(true)
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            try { manager.createNotificationChannel(web) } catch (t: Throwable) { Log.w(TAG, "channel", t) }
        }
        if (manager.getNotificationChannel(CHANNEL_KEEP_ALIVE) == null) {
            val keep = NotificationChannel(
                CHANNEL_KEEP_ALIVE,
                "Background Connection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps open AI/CLI tabs connected for live notifications"
                setShowBadge(false)
            }
            try { manager.createNotificationChannel(keep) } catch (t: Throwable) { Log.w(TAG, "channel", t) }
        }
    }

    fun nextFallbackSeq(): Int = seq.getAndIncrement()

    /** True when the OS currently allows this app to post notifications. */
    fun osNotificationsEnabled(context: Context): Boolean {
        val compat = NotificationManagerCompat.from(context)
        return try {
            compat.areNotificationsEnabled()
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * Spam protection: reject duplicate payloads within 300 ms, more than 5 per
     * origin in 10 s, or more than 10 active notifications per origin.
     */
    fun allowShow(origin: String, tag: String, title: String, body: String): Boolean {
        val now = System.currentTimeMillis()
        val key = buildString {
            append(origin).append('\u0000').append(tag).append('\u0000').append(title).append('\u0000').append(body)
        }
        synchronized(lock) {
            val last = lastPayload[origin]
            if (last != null && last.first == key && now - last.second < DUPLICATE_WINDOW_MS) {
                return false
            }
            val window = rateWindows.getOrPut(origin) { ArrayDeque() }
            while (window.isNotEmpty() && now - window.first() >= WINDOW_MS) window.removeFirst()
            if (window.size >= MAX_PER_WINDOW) return false
            var activeForOrigin = 0
            for (entry in active.values) if (entry.origin == origin) activeForOrigin++
            if (activeForOrigin >= MAX_ACTIVE_PER_ORIGIN) return false
            window.addLast(now)
            lastPayload[origin] = key to now
            return true
        }
    }

    /**
     * Build and post a website notification. The caller has already validated
     * permission and sanitized the payload (`notifId`, `title`, `body`, `tag`).
     */
    fun postNotification(
        context: Context,
        tabId: String,
        origin: String,
        clientId: String,
        notifId: Int,
        title: String,
        body: String,
        tag: String,
        silent: Boolean,
        renotify: Boolean,
        requireInteraction: Boolean,
        dataJson: String?,
        iconUrl: String?
    ): Boolean {
        ensureChannels(context)
        val timestamp = System.currentTimeMillis()
        val entry = ActiveEntry(
            clientId = clientId,
            notifId = notifId,
            origin = origin,
            tabId = tabId,
            tag = tag,
            title = title,
            body = body,
            silent = silent,
            requireInteraction = requireInteraction,
            renotify = renotify,
            dataJson = dataJson,
            timestamp = timestamp
        )
        val notification = buildNotification(context, entry, largeIcon = null)
            ?: return false
        val manager = NotificationManagerCompat.from(context)
        val posted = try {
            manager.notify(notifId, notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (t: Throwable) {
            Log.w(TAG, "post failed", t)
            false
        }
        if (!posted) return false
        synchronized(lock) {
            // If a previous notification used the same clientId, drop its stale entry.
            active.remove(clientId)?.let { }
            active[clientId] = entry
        }
        if (!iconUrl.isNullOrBlank()) {
            loadIconAsync(context, origin, iconUrl, clientId)
        }
        eventSink?.invoke(tabId, clientId, "show")
        return true
    }

    private fun buildNotification(context: Context, entry: ActiveEntry, largeIcon: Bitmap?): Notification? {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_OPEN_TAB_ID, entry.tabId)
            putExtra(EXTRA_NOTIF_CLIENT_ID, entry.clientId)
            putExtra(EXTRA_NOTIF_ORIGIN, entry.origin)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = PendingIntent.getActivity(context, entry.notifId, openIntent, piFlags)
        val deleteIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = ACTION_NOTIFY_DISMISS
            putExtra(EXTRA_CLIENT_ID, entry.clientId)
            putExtra(EXTRA_ORIGIN, entry.origin)
            putExtra(EXTRA_TAB_ID, entry.tabId)
        }
        val deletePending = PendingIntent.getBroadcast(context, entry.notifId, deleteIntent, piFlags)
        val host = NotificationRules.shortHost(entry.origin)
        val builder = NotificationCompat.Builder(context, CHANNEL_WEB)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(entry.title)
            .setContentText(entry.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(entry.body))
            .setSubText(host)
            .setAutoCancel(true)
            .setOnlyAlertOnce(entry.tag.isNotEmpty() && !entry.renotify)
            .setSilent(entry.silent)
            .setContentIntent(contentIntent)
            .setDeleteIntent(deletePending)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setWhen(entry.timestamp)
            .setShowWhen(true)
        if (largeIcon != null) builder.setLargeIcon(largeIcon)
        return try {
            builder.build()
        } catch (t: Throwable) {
            Log.w(TAG, "build failed", t)
            null
        }
    }

    /** Cancel a notification by clientId, falling back to the deterministic tag ID. */
    fun cancelNotification(context: Context, origin: String?, clientId: String?, tag: String?): Boolean {
        val cid = clientId ?: ""
        var entry: ActiveEntry?
        synchronized(lock) {
            entry = active.remove(cid)
        }
        if (entry != null) {
            try {
                NotificationManagerCompat.from(context).cancel(entry!!.notifId)
            } catch (_: Throwable) {}
            eventSink?.invoke(entry!!.tabId, cid, "close")
            return true
        }
        // JS may close a notification it did not keep a clientId map for (or after a
        // process restart): with a tag, the ID is deterministic from origin+tag.
        if (!tag.isNullOrEmpty() && !origin.isNullOrBlank()) {
            val id = CoreBridge.notificationIdFor(origin, tag, 0)
            try {
                NotificationManagerCompat.from(context).cancel(id)
            } catch (_: Throwable) {}
            return true
        }
        return false
    }

    /** JSON array of active notifications for one origin (optionally filtered by tag). */
    fun activeForOrigin(origin: String, tagFilter: String?): String {
        val array = JSONArray()
        synchronized(lock) {
            for (entry in active.values) {
                if (entry.origin != origin) continue
                if (!tagFilter.isNullOrEmpty() && entry.tag != tagFilter) continue
                val obj = JSONObject()
                    .put("clientId", entry.clientId)
                    .put("tag", entry.tag)
                    .put("title", entry.title)
                    .put("body", entry.body)
                    .put("silent", entry.silent)
                    .put("requireInteraction", entry.requireInteraction)
                    .put("renotify", entry.renotify)
                    .put("timestamp", entry.timestamp)
                    .put("origin", entry.origin)
                val data: Any? = try {
                    if (entry.dataJson != null) JSONObject("{\"v\":${entry.dataJson}}").opt("v") else null
                } catch (_: Throwable) {
                    null
                }
                obj.put("data", data ?: JSONObject.NULL)
                array.put(obj)
            }
        }
        return array.toString()
    }

    /** Mark a clientId as clicked so the delete intent does not also fire `close`. */
    fun markClicked(clientId: String) {
        synchronized(lock) {
            clickedAt[clientId] = System.currentTimeMillis()
            active.remove(clientId)
        }
    }

    fun wasClickedRecently(clientId: String): Boolean {
        synchronized(lock) {
            val t = clickedAt[clientId] ?: return false
            if (System.currentTimeMillis() - t > CLICK_SUPPRESS_MS) {
                clickedAt.remove(clientId)
                return false
            }
            return true
        }
    }

    /** Handle a swipe-away dismissal from [NotificationActionReceiver]. */
    fun handleDismiss(clientId: String) {
        val entry: ActiveEntry?
        synchronized(lock) {
            if (wasClickedRecently(clientId)) return
            entry = active.remove(clientId)
            clickedAt.remove(clientId)
        }
        if (entry != null) {
            eventSink?.invoke(entry.tabId, clientId, "close")
        }
    }

    /** Post a sample notification so the user can verify sound, pop-up and tap routing. */
    fun postTestNotification(context: Context, tabId: String?): Boolean {
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            if (!tabId.isNullOrBlank()) putExtra(EXTRA_OPEN_TAB_ID, tabId)
            putExtra(EXTRA_NOTIF_CLIENT_ID, "test")
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = PendingIntent.getActivity(context, TEST_NOTIFICATION_ID, openIntent, piFlags)
        val notification = NotificationCompat.Builder(context, CHANNEL_WEB)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Test notification")
            .setContentText("Website notifications are working. Tap to open FreeLLM Multi.")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("Website notifications are working — Bengali text ও emoji 🚀 render safely. Tap to open the app.")
            )
            .setSubText("FreeLLM Multi")
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(TEST_NOTIFICATION_ID, notification)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "test notification failed", t)
            false
        }
    }

    // ------------------------------------------------------------ icon loading

    private fun loadIconAsync(context: Context, origin: String, iconUrl: String, clientId: String) {
        val appContext = context.applicationContext
        try {
            iconExecutor.execute {
                val bitmap = try {
                    decodeIcon(appContext, origin, iconUrl)
                } catch (_: Throwable) {
                    null
                } ?: return@execute
                updateNotificationIcon(appContext, clientId, bitmap)
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateNotificationIcon(context: Context, clientId: String, bitmap: Bitmap) {
        val entry: ActiveEntry?
        synchronized(lock) {
            entry = active[clientId]
            if (entry == null) return
            // Keep the entry but do not re-alert or re-emit show.
            val notification = buildNotification(context, entry, bitmap) ?: return
            val builder = NotificationCompat.Builder(context, CHANNEL_WEB)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(entry.title)
                .setContentText(entry.body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(entry.body))
                .setSubText(NotificationRules.shortHost(entry.origin))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setSilent(entry.silent)
                .setLargeIcon(bitmap)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setWhen(entry.timestamp)
                .setShowWhen(true)
                .setContentIntent(notification.contentIntent)
            val deleteIntent = Intent(context, NotificationActionReceiver::class.java).apply {
                action = ACTION_NOTIFY_DISMISS
                putExtra(EXTRA_CLIENT_ID, entry.clientId)
                putExtra(EXTRA_ORIGIN, entry.origin)
                putExtra(EXTRA_TAB_ID, entry.tabId)
            }
            builder.setDeleteIntent(
                PendingIntent.getBroadcast(
                    context,
                    entry.notifId,
                    deleteIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            try {
                NotificationManagerCompat.from(context).notify(entry.notifId, builder.build())
            } catch (_: Throwable) {
            }
        }
    }

    private fun decodeIcon(context: Context, origin: String, rawUrl: String): Bitmap? {
        val url = rawUrl.trim()
        if (url.isEmpty()) return null
        val bytes: ByteArray = when {
            url.startsWith("data:image/", ignoreCase = true) -> decodeDataImage(url) ?: return null
            url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true) -> {
                val iconOrigin = CoreBridge.normalizeOrigin(url) ?: return null
                if (iconOrigin != origin) return null
                fetchIconBytes(url) ?: return null
            }
            else -> return null // never file:// or content://
        }
        if (bytes.isEmpty() || bytes.size > MAX_ICON_BYTES) return null
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return scaleIcon(decoded)
    }

    private fun decodeDataImage(url: String): ByteArray? {
        val comma = url.indexOf(',')
        if (comma < 0) return null
        val header = url.substring(0, comma)
        val payload = url.substring(comma + 1)
        if (payload.length > MAX_ICON_BYTES * 2) return null
        if (header.contains(";base64", ignoreCase = true)) {
            return try {
                Base64.decode(payload, Base64.DEFAULT)
            } catch (_: Throwable) {
                null
            }
        }
        return try {
            Uri.decode(payload).toByteArray(Charsets.ISO_8859_1)
        } catch (_: Throwable) {
            null
        }
    }

    private fun fetchIconBytes(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = ICON_TIMEOUT_MS
                readTimeout = ICON_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val type = conn.contentType ?: ""
            if (!type.startsWith("image/", ignoreCase = true)) return null
            conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_ICON_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun scaleIcon(source: Bitmap): Bitmap {
        val maxDim = maxOf(source.width, source.height)
        if (maxDim <= ICON_MAX_DIMENSION) return source
        val scale = ICON_MAX_DIMENSION.toFloat() / maxDim.toFloat()
        val w = maxOf(1, (source.width * scale).toInt())
        val h = maxOf(1, (source.height * scale).toInt())
        val scaled = Bitmap.createScaledBitmap(source, w, h, true)
        if (scaled !== source) source.recycle()
        return scaled
    }
}

/**
 * Non-exported receiver targeted by the notification DeleteIntent. Runs briefly
 * off the main thread so a tap (which also cancels the notification) is not
 * mistaken for a swipe-away dismissal.
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WebNotificationHelper.ACTION_NOTIFY_DISMISS) return
        val clientId = intent.getStringExtra(WebNotificationHelper.EXTRA_CLIENT_ID) ?: return
        val pending = goAsync()
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                WebNotificationHelper.handleDismiss(clientId)
            } finally {
                try { pending.finish() } catch (_: Throwable) {}
            }
        }, 400L)
    }
}
