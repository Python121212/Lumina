package com.lumina.search

import android.content.Context
import org.json.JSONArray
import org.json.JSONException

/**
 * 既定の検索エンジンと検索履歴を SharedPreferences に保存します。
 */
class SearchPrefs(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var defaultEngineId: String
        get() = prefs.getString(KEY_ENGINE, SearchEngine.GOOGLE.id) ?: SearchEngine.GOOGLE.id
        set(value) {
            prefs.edit().putString(KEY_ENGINE, value).apply()
        }

    fun loadHistory(): MutableList<String> {
        val raw = prefs.getString(KEY_HISTORY, null) ?: return mutableListOf()
        return try {
            val array = JSONArray(raw)
            val items = mutableListOf<String>()
            for (i in 0 until array.length()) {
                val item = array.optString(i)
                if (item.isNotBlank()) {
                    items.add(item)
                }
            }
            items
        } catch (e: JSONException) {
            mutableListOf()
        }
    }

    fun addHistory(query: String) {
        val items = loadHistory()
        items.remove(query)
        items.add(0, query)
        while (items.size > MAX_HISTORY) {
            items.removeAt(items.size - 1)
        }
        saveHistory(items)
    }

    fun removeHistory(query: String) {
        val items = loadHistory()
        items.remove(query)
        saveHistory(items)
    }

    fun clearHistory() {
        saveHistory(emptyList())
    }

    private fun saveHistory(items: List<String>) {
        val array = JSONArray()
        items.forEach { array.put(it) }
        prefs.edit().putString(KEY_HISTORY, array.toString()).apply()
    }

    private companion object {
        const val PREFS_NAME = "lumina_search_prefs"
        const val KEY_ENGINE = "default_engine"
        const val KEY_HISTORY = "history"
        const val MAX_HISTORY = 20
    }
}
