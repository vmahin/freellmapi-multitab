package com.freellmapi.multitab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class TabManager(context: Context) {
    private val prefs = context.getSharedPreferences("tabs_prefs", Context.MODE_PRIVATE)

    fun getTabs(): MutableList<Tab> {
        val jsonStr = prefs.getString("tabs_list", null)
        if (RustCore.available) {
            try {
                val canonical = RustCore.tabsFromJson(jsonStr)
                val tabs = parseArray(JSONArray(canonical))
                if (jsonStr == null) saveTabs(tabs)
                return tabs
            } catch (_: Throwable) {
                // Fall back to the original Kotlin implementation.
            }
        }
        if (jsonStr == null) {
            val defaults = mutableListOf(
                Tab(name = "Chat", url = "http://172.28.2.2:3001/models/chat", emoji = "💬"),
                Tab(name = "CloudCLI", url = "http://172.28.2.2:3002", emoji = "☁️")
            )
            saveTabs(defaults)
            return defaults
        }
        return parseArray(JSONArray(jsonStr))
    }

    private fun parseArray(array: JSONArray): MutableList<Tab> {
        val tabs = mutableListOf<Tab>()
        for (i in 0 until array.length()) {
            tabs.add(Tab.fromJson(array.getJSONObject(i)))
        }
        return tabs
    }

    fun saveTabs(tabs: List<Tab>) {
        val array = JSONArray()
        tabs.forEach { array.put(it.toJson()) }
        val json = if (RustCore.available) {
            try {
                RustCore.tabsToJson(array.toString())
            } catch (_: Throwable) {
                array.toString()
            }
        } else {
            array.toString()
        }
        prefs.edit().putString("tabs_list", json).apply()
    }

    fun getLastActiveTabId(): String? {
        return prefs.getString("last_active_tab_id", null)
    }

    fun setLastActiveTabId(id: String) {
        prefs.edit().putString("last_active_tab_id", id).apply()
    }
}
