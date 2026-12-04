package com.lumina.search

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 要素非表示（コスメティック）ルールの注入。
 *
 * 1. [COLLECT_SCRIPT] でページ内の class / id / タグ名を収集します。
 * 2. 集めたキーを [AdBlocker.selectorsFor] に渡し、そのページで有効なセレクタだけを選びます。
 * 3. [buildCss] で作った CSS を [injectScript] で `<style>` として注入します。
 *
 * ページごとに必要なセレクタだけを送るため、数万件あるルールでも注入するのは数十件です。
 */
object CosmeticInjector {

    /** ページ内の class / id / タグ名を JSON で返す JavaScript。 */
    const val COLLECT_SCRIPT: String =
        "(function(){try{var c={},i={},t={},a=document.getElementsByTagName('*')," +
            "n=Math.min(a.length,8000);for(var k=0;k<n;k++){var e=a[k],g=e.tagName;" +
            "if(g){t[g.toLowerCase()]=1;}var d=e.id;if(d){i[d]=1;}var l=e.classList;" +
            "if(l){for(var j=0;j<l.length;j++){c[l[j]]=1;}}}" +
            "return JSON.stringify({c:Object.keys(c),i:Object.keys(i),t:Object.keys(t)});}" +
            "catch(x){return '';}})();"

    class PageKeys(val classes: Set<String>, val ids: Set<String>, val tags: Set<String>)

    /**
     * `evaluateJavascript` の戻り値（JSON 文字列）から、収集したキーを取り出します。
     * 取得できなかった場合は null を返します。
     */
    fun parseKeys(result: String?): PageKeys? {
        if (result.isNullOrBlank() || result == "null") return null
        return try {
            val decoded = JSONArray("[$result]").optString(0, "")
            if (decoded.isEmpty() || decoded == "null") return null
            val json = JSONObject(decoded)
            PageKeys(
                json.optJSONArray("c").toStringSet(),
                json.optJSONArray("i").toStringSet(),
                json.optJSONArray("t").toStringSet()
            )
        } catch (e: JSONException) {
            null
        }
    }

    private fun JSONArray?.toStringSet(): Set<String> {
        if (this == null) return emptySet()
        val result = HashSet<String>()
        val count = minOf(length(), MAX_KEYS)
        for (index in 0 until count) {
            val value = optString(index)
            if (value.isNotEmpty()) result.add(value)
        }
        return result
    }

    /**
     * セレクタを `display: none` の CSS にします。
     *
     * 無効なセレクタが 1 つあると CSS の規則ごと無視されるため、少ない件数ずつに分けます。
     * CSS の構造を壊す文字を含むセレクタは除外します。
     */
    fun buildCss(selectors: List<String>): String {
        val builder = StringBuilder()
        var count = 0
        for (raw in selectors) {
            val selector = raw.trim()
            if (selector.isEmpty() || selector.length > MAX_SELECTOR_LENGTH) continue
            if (selector.any { it == '{' || it == '}' || it == ';' || it == '<' || it == '@' || it == '\n' || it == '\r' }) {
                continue
            }
            if (count > 0) builder.append(',')
            builder.append(selector)
            count++
            if (count == GROUP_SIZE) {
                builder.append(DISPLAY_NONE)
                count = 0
            }
        }
        if (count > 0) builder.append(DISPLAY_NONE)
        return builder.toString()
    }

    /** [css] を `<style>` 要素としてページへ注入する JavaScript。 */
    fun injectScript(css: String): String =
        "(function(){try{var id='lumina-adblock-style',s=document.getElementById(id);" +
            "if(!s){s=document.createElement('style');s.id=id;" +
            "(document.head||document.documentElement).appendChild(s);}" +
            "s.textContent=${JSONObject.quote(css)};}catch(x){}})();"

    private const val DISPLAY_NONE = "{display:none!important}"
    private const val GROUP_SIZE = 20
    private const val MAX_SELECTOR_LENGTH = 512
    private const val MAX_KEYS = 3000
}
