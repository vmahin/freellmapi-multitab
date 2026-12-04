package com.freellmapi.multitab

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

class TabManager(context: Context) {
    private val prefs = context.getSharedPreferences("tabs_prefs", Context.MODE_PRIVATE)

    fun getTabs(): MutableList<Tab> {
        val jsonStr = prefs.getString("tabs_list", null)
        if (jsonStr == null) {
            val defaults = mutableListOf(
                Tab(name = "Chat", url = "http://localhost:5173/models/chat", emoji = "💬"),
                Tab(name = "CloudCLI", url = "http://localhost:4001", emoji = "☁️")
            )
            saveTabs(defaults)
            return defaults
        }
        val tabs = mutableListOf<Tab>()
        val array = JSONArray(jsonStr)
        for (i in 0 until array.length()) {
            tabs.add(Tab.fromJson(array.getJSONObject(i)))
        }
        return tabs
    }

    fun saveTabs(tabs: List<Tab>) {
        val array = JSONArray()
        tabs.forEach { array.put(it.toJson()) }
        prefs.edit().putString("tabs_list", array.toString()).apply()
    }

    fun getLastActiveTabId(): String? {
        return prefs.getString("last_active_tab_id", null)
    }

    fun setLastActiveTabId(id: String) {
        prefs.edit().putString("last_active_tab_id", id).apply()
    }
}
