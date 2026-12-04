package com.lumina.search

import android.net.Uri
import java.util.Locale

private fun wikiLanguage(): String = if (Locale.getDefault().language == "ja") "ja" else "en"

/**
 * 利用できる検索エンジン。
 *
 * [searchUrl] は検索キーワードを受け取って検索ページの URL を返す関数です。
 */
enum class SearchEngine(
    val id: String,
    val label: String,
    private val searchUrl: (String) -> String
) {
    /** 端末内のインデックスを検索する独自のエンジン。 */
    LUMINA(
        "lumina",
        "Lumina",
        { "" }
    ),
    GOOGLE(
        "google",
        "Google",
        { query -> "https://www.google.com/search?q=${Uri.encode(query)}" }
    ),
    BING(
        "bing",
        "Bing",
        { query -> "https://www.bing.com/search?q=${Uri.encode(query)}" }
    ),
    DUCKDUCKGO(
        "duckduckgo",
        "DuckDuckGo",
        { query -> "https://duckduckgo.com/?q=${Uri.encode(query)}" }
    ),
    YAHOO_JAPAN(
        "yahoo_japan",
        "Yahoo! JAPAN",
        { query -> "https://search.yahoo.co.jp/search?p=${Uri.encode(query)}" }
    ),
    BRAVE(
        "brave",
        "Brave",
        { query -> "https://search.brave.com/search?q=${Uri.encode(query)}" }
    ),
    WIKIPEDIA(
        "wikipedia",
        "Wikipedia",
        { query ->
            val lang = wikiLanguage()
            "https://$lang.wikipedia.org/w/index.php?search=${Uri.encode(query)}"
        }
    ),
    YOUTUBE(
        "youtube",
        "YouTube",
        { query -> "https://www.youtube.com/results?search_query=${Uri.encode(query)}" }
    ),
    GITHUB(
        "github",
        "GitHub",
        { query -> "https://github.com/search?q=${Uri.encode(query)}" }
    );

    fun buildSearchUrl(query: String): String = searchUrl(query)

    /** 端末内で検索するエンジンか（検索結果の URL を持たない）。 */
    val isLocal: Boolean
        get() = this == LUMINA

    companion object {
        fun fromId(id: String): SearchEngine = entries.firstOrNull { it.id == id } ?: GOOGLE
    }
}
