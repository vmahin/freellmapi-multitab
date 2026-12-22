package com.freellmapi.multitab

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Completed/failed download metadata for the in-app Downloads sheet.
 *
 * Only metadata lives here: clearing the list never deletes files on disk.
 * Capped at [MAX_ENTRIES] entries, newest first.
 */
class DownloadHistory(context: Context) {

    data class Entry(
        val name: String,
        val mime: String,
        val bytes: Long,
        val uri: String?,
        val status: String,
        val timestamp: Long
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name)
            put("mime", mime)
            put("bytes", bytes)
            put("uri", uri ?: JSONObject.NULL)
            put("status", status)
            put("timestamp", timestamp)
        }

        companion object {
            fun fromJson(o: JSONObject): Entry = Entry(
                name = o.optNonNullString("name").orEmpty(),
                mime = o.optNonNullString("mime") ?: "application/octet-stream",
                bytes = o.optNullableLong("bytes") ?: 0L,
                uri = o.optNonNullString("uri"),
                status = o.optNonNullString("status") ?: "Saved",
                timestamp = o.optNullableLong("timestamp") ?: 0L
            )
        }
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun entries(): List<Entry> {
        val raw = prefs.getString(KEY, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                array.optJSONObject(i)?.let { Entry.fromJson(it) }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun add(entry: Entry) {
        val updated = (listOf(entry) + entries()).take(MAX_ENTRIES)
        save(updated)
    }

    fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    private fun save(entries: List<Entry>) {
        val array = JSONArray()
        entries.forEach { array.put(it.toJson()) }
        prefs.edit().putString(KEY, array.toString()).apply()
    }

    private companion object {
        const val PREFS = "downloads_history_prefs"
        const val KEY = "downloads_history"
        const val MAX_ENTRIES = 50
    }
}