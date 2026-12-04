package com.lumina.search.filter

/**
 * 取得するフィルタリストの定義。
 *
 * リストは端末へ保存し、アプリ起動時に読み込んで [FilterEngine.compile] でコンパイルします。
 * リストそのものはアプリに同梱せず、実行時に取得します（各リストのライセンスは次のとおりです）。
 */
data class FilterListInfo(
    val id: String,
    val title: String,
    val url: String,
    val license: String
)

object FilterCatalog {

    /** 既定で取得するフィルタリスト。 */
    val LISTS: List<FilterListInfo> = listOf(
        FilterListInfo(
            id = "easylist",
            title = "EasyList",
            url = "https://easylist.to/easylist/easylist.txt",
            license = "GPL-3.0 以降 または CC BY-SA 3.0 以降（EasyList authors）"
        ),
        FilterListInfo(
            id = "easyprivacy",
            title = "EasyPrivacy",
            url = "https://easylist.to/easylist/easyprivacy.txt",
            license = "GPL-3.0 以降 または CC BY-SA 3.0 以降（EasyList authors）"
        ),
        FilterListInfo(
            id = "japanese",
            title = "AdGuard Japanese filter",
            url = "https://filters.adtidy.org/extension/ublock/filters/7.txt",
            license = "GPL-3.0（AdGuard）"
        )
    )

    /** 取得したテキストがフィルタリストらしいかを確かめます（HTML のエラーページなどを弾きます）。 */
    fun looksLikeFilterList(text: String): Boolean {
        if (text.length < MIN_LENGTH) return false
        val head = text.substring(0, minOf(text.length, 2048))
        if (head.startsWith("<") || head.startsWith("{") || head.startsWith("<!DOCTYPE", ignoreCase = true)) {
            return false
        }
        var rules = 0
        var lineStart = 0
        val length = text.length
        while (lineStart < length && rules < MIN_RULES) {
            var end = text.indexOf('\n', lineStart)
            if (end < 0) end = length
            if (end > lineStart && text[lineStart] != '!' && text[lineStart] != '[') rules++
            lineStart = end + 1
        }
        return rules >= MIN_RULES
    }

    private const val MIN_LENGTH = 1024
    private const val MIN_RULES = 100
}
