package com.freellmapi.multitab

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists per-origin website notification permission and the opt-in background
 * keep-alive switch, backed by SharedPreferences `"web_notifications_prefs"`.
 *
 * A missing origin means `"default"` (ask the user). Only `"granted"` and
 * `"denied"` are stored.
 */
class NotificationPermissionStore(context: Context) {

    companion object {
        const val PREFS_NAME = "web_notifications_prefs"
        const val KEY_KEEP_ALIVE = "keep_alive_enabled"
        const val STATE_DEFAULT = "default"
        const val STATE_GRANTED = "granted"
        const val STATE_DENIED = "denied"
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** `"granted"`, `"denied"`, or `"default"` when the origin has no saved choice. */
    fun getState(origin: String): String {
        val raw = prefs.getString(origin, null)
        return when (raw) {
            STATE_GRANTED -> STATE_GRANTED
            STATE_DENIED -> STATE_DENIED
            else -> STATE_DEFAULT
        }
    }

    /** Store `"granted"` or `"denied"`; any other value clears the entry. */
    fun setState(origin: String, state: String) {
        val editor = prefs.edit()
        when (state) {
            STATE_GRANTED, STATE_DENIED -> editor.putString(origin, state)
            else -> editor.remove(origin)
        }
        editor.apply()
    }

    /** Forget one origin (back to `"default"` / ask). */
    fun removeOrigin(origin: String) {
        prefs.edit().remove(origin).apply()
    }

    /** Every origin with a saved `"granted"`/`"denied"` state, in key order. */
    fun getAllOrigins(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        for ((key, value) in prefs.all) {
            if (key == KEY_KEEP_ALIVE) continue
            val state = when (value) {
                STATE_GRANTED -> STATE_GRANTED
                STATE_DENIED -> STATE_DENIED
                else -> continue
            }
            out.add(key to state)
        }
        out.sortBy { it.first }
        return out
    }

    /** Drop every saved origin state; the keep-alive switch is preserved. */
    fun clearAll() {
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (key != KEY_KEEP_ALIVE) editor.remove(key)
        }
        editor.apply()
    }

    /** Opt-in background keep-alive switch; OFF by default. */
    fun isKeepAliveEnabled(): Boolean = prefs.getBoolean(KEY_KEEP_ALIVE, false)

    fun setKeepAliveEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_ALIVE, enabled).apply()
    }
}
