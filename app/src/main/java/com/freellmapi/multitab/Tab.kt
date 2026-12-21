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
        if (RustCore.available) {
            try {
                return JSONObject(RustCore.tabToJson(id, name, url, emoji ?: ""))
            } catch (_: Throwable) {
                // Fall back to the original Kotlin implementation.
            }
        }
        return toJsonLegacy()
    }

    private fun toJsonLegacy(): JSONObject {
        val json = JSONObject()
        json.put("id", id)
        json.put("name", name)
        json.put("url", url)
        json.put("emoji", emoji ?: "")
        return json
    }

    companion object {
        fun fromJson(json: JSONObject): Tab {
            if (RustCore.available) {
                try {
                    val canonical = JSONObject(RustCore.tabFromJson(json.toString()))
                    return fromJsonLegacy(canonical)
                } catch (_: Throwable) {
                    // Fall back to the original Kotlin implementation.
                }
            }
            return fromJsonLegacy(json)
        }

        private fun fromJsonLegacy(json: JSONObject): Tab {
            return Tab(
                id = json.getString("id"),
                name = json.getString("name"),
                url = json.getString("url"),
                // optNonNullString: Android's optString() turns a JSON null into "null".
                emoji = json.optNonNullString("emoji")
            )
        }
    }
}
