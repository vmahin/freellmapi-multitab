package com.freellmapi.multitab

import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONObject

/**
 * Host callbacks the [AndroidNotify] bridge needs from the activity.
 * Every method here is called from the `@JavascriptInterface` background thread,
 * so implementations must post to the UI thread themselves.
 */
interface NotificationBridgeHost {
    /** Main-frame origin for a tab (updated on the UI thread on navigation). */
    fun notificationOriginForTab(tabId: String): String?

    /** Ask the user (UI thread) to allow notifications for [origin] for [requestId]. */
    fun requestWebNotificationPermission(tabId: String, origin: String, requestId: String)

    /** Resolve a pending JS `requestPermission` promise (UI thread). */
    fun resolveWebNotificationPermission(tabId: String, requestId: String, state: String)
}

/**
 * Per-tab `@JavascriptInterface` bridge exposed to pages as `window.AndroidNotify`.
 *
 * Security model (no `androidx.webkit`, so no `sourceOrigin`):
 *  - `@JavascriptInterface` objects are reachable from every frame, so every
 *    method requires the random per-tab token embedded only in the main-frame
 *    polyfill script. Cross-origin iframes cannot read it (same-origin policy).
 *  - The origin is never read from `WebView.getUrl()` here (background thread);
 *    it comes from the UI-thread map via [NotificationBridgeHost].
 *  - Every notification fails closed unless the origin is `"granted"` AND the
 *    OS allows notifications; payloads are validated/sanitized through the Rust
 *    core ([CoreBridge.prepareNotificationPayload]).
 */
class AndroidNotify(
    context: Context,
    private val tabId: String,
    private val token: String,
    private val host: NotificationBridgeHost
) {
    private val appContext: Context = context.applicationContext
    private val store = NotificationPermissionStore(appContext)

    private fun authorized(candidate: String?): Boolean =
        candidate != null && candidate.isNotEmpty() && candidate == token

    private fun currentOrigin(): String? = host.notificationOriginForTab(tabId)

    @JavascriptInterface
    fun getPermissionState(candidate: String?): String {
        if (!authorized(candidate)) {
            Log.i("FreeLLMNotify", "getPermissionState unauthorized token")
            return NotificationPermissionStore.STATE_DEFAULT
        }
        val origin = currentOrigin()
        if (origin == null) {
            Log.i("FreeLLMNotify", "getPermissionState no origin")
            return NotificationPermissionStore.STATE_DEFAULT
        }
        val state = store.getState(origin)
        val result = when {
            state == NotificationPermissionStore.STATE_DENIED -> NotificationPermissionStore.STATE_DENIED
            state == NotificationPermissionStore.STATE_GRANTED &&
                WebNotificationHelper.osNotificationsEnabled(appContext) -> NotificationPermissionStore.STATE_GRANTED
            // Granted for the origin but the OS toggle is off: report "default" so the
            // site can trigger the flow again (which routes to Android Settings).
            else -> NotificationPermissionStore.STATE_DEFAULT
        }
        Log.i("FreeLLMNotify", "getPermissionState origin=$origin stored=$state -> $result")
        return result
    }

    @JavascriptInterface
    fun requestPermission(candidate: String?, requestId: String?) {
        if (!authorized(candidate)) {
            Log.w("FreeLLMNotify", "requestPermission unauthorized token")
            return
        }
        val rid = requestId?.takeIf { it.isNotEmpty() } ?: return
        val origin = currentOrigin()
        if (origin == null) {
            Log.i("FreeLLMNotify", "requestPermission $rid no origin -> default")
            host.resolveWebNotificationPermission(tabId, rid, NotificationPermissionStore.STATE_DEFAULT)
            return
        }
        val state = store.getState(origin)
        if (state == NotificationPermissionStore.STATE_DENIED) {
            Log.i("FreeLLMNotify", "requestPermission $rid origin=$origin denied -> denied")
            host.resolveWebNotificationPermission(tabId, rid, NotificationPermissionStore.STATE_DENIED)
            return
        }
        if (state == NotificationPermissionStore.STATE_GRANTED &&
            WebNotificationHelper.osNotificationsEnabled(appContext)
        ) {
            Log.i("FreeLLMNotify", "requestPermission $rid origin=$origin already granted -> granted")
            host.resolveWebNotificationPermission(tabId, rid, NotificationPermissionStore.STATE_GRANTED)
            return
        }
        Log.i("FreeLLMNotify", "requestPermission $rid origin=$origin stored=$state -> prompting host")
        host.requestWebNotificationPermission(tabId, origin, rid)
    }

    @JavascriptInterface
    fun showNotification(
        candidate: String?,
        clientId: String?,
        optionsJson: String?,
        sessionId: String?
    ): Boolean {
        if (!authorized(candidate)) return false
        val cid = clientId?.takeIf { it.isNotEmpty() } ?: return false
        val origin = currentOrigin() ?: return false
        val permission = store.getState(origin)
        if (permission != NotificationPermissionStore.STATE_GRANTED) return false
        if (!WebNotificationHelper.osNotificationsEnabled(appContext)) return false
        val options = try {
            JSONObject(optionsJson ?: "{}")
        } catch (_: Throwable) {
            return false
        }
        val title = options.optNonNullString("title") ?: ""
        val body = options.optNonNullString("body") ?: ""
        val tagRaw = options.optNonNullString("tag")
        val silent = options.optBoolean("silent", false)
        val requireInteraction = options.optBoolean("requireInteraction", false)
        val renotify = options.optBoolean("renotify", false)
        val icon = options.optNonNullString("icon") ?: ""
        val dataJson: String? = if (options.has("data") && !options.isNull("data")) {
            options.opt("data")?.toString()
        } else {
            null
        }
        val seq = WebNotificationHelper.nextFallbackSeq()
        val prepared = CoreBridge.prepareNotificationPayload(
            origin = origin,
            permissionState = permission,
            title = title,
            body = body,
            tag = tagRaw,
            fallbackSeq = seq
        )
        if (!prepared.optBoolean("ok")) return false
        val notifId = prepared.optInt("notifId", -1)
        if (notifId < NotificationRules.MIN_NOTIFICATION_ID) return false
        val cleanTitle = prepared.optNonNullString("title") ?: return false
        val cleanBody = prepared.optNonNullString("body") ?: ""
        val cleanTag = prepared.optNonNullString("tag") ?: ""
        if (!WebNotificationHelper.allowShow(origin, cleanTag, cleanTitle, cleanBody)) return false
        return try {
            WebNotificationHelper.postNotification(
                context = appContext,
                tabId = tabId,
                origin = origin,
                clientId = cid,
                notifId = notifId,
                title = cleanTitle,
                body = cleanBody,
                tag = cleanTag,
                silent = silent,
                renotify = renotify,
                requireInteraction = requireInteraction,
                dataJson = dataJson,
                iconUrl = icon
            )
        } catch (t: Throwable) {
            Log.w("FreeLLMNotify", "showNotification failed", t)
            false
        }
    }

    @JavascriptInterface
    fun closeNotification(
        candidate: String?,
        clientId: String?,
        tag: String?,
        sessionId: String?
    ): Boolean {
        if (!authorized(candidate)) return false
        val origin = currentOrigin()
        return WebNotificationHelper.cancelNotification(
            appContext,
            origin,
            clientId?.takeIf { it.isNotEmpty() },
            tag?.takeIf { it.isNotEmpty() }
        )
    }

    @JavascriptInterface
    fun getActiveNotifications(candidate: String?, tagFilter: String?, sessionId: String?): String {
        if (!authorized(candidate)) return "[]"
        val origin = currentOrigin() ?: return "[]"
        return WebNotificationHelper.activeForOrigin(origin, tagFilter?.takeIf { it.isNotEmpty() })
    }
}
