package com.freellmapi.multitab

import org.json.JSONObject
import java.util.UUID

data class Tab(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val emoji: String? = null
) {
    fun toJson(): JSONObject {
        val json = JSONObject()
        json.put("id", id)
        json.put("name", name)
        json.put("url", url)
        json.put("emoji", emoji ?: "")
        return json
    }

    companion object {
        fun fromJson(json: JSONObject): Tab {
            return Tab(
                id = json.getString("id"),
                name = json.getString("name"),
                url = json.getString("url"),
                emoji = json.optString("emoji").takeIf { it.isNotEmpty() }
            )
        }
    }
}
