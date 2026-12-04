package com.lumina.search.filter

import java.util.Locale

/**
 * 要素非表示セレクタから、ページ内に存在するか判定するためのキーを取り出します。
 *
 * 右端の複合セレクタ（`.a > .b` なら `.b`）に含まれる class / id / tag をキーとします。
 * ページ内に存在しないキーを持つセレクタは照合せずに済むため、汎用セレクタを数千件あっても
 * 実際にページへ注入するのは数十〜数百件で済みます。
 */
internal object SelectorKeys {

    private const val MAX_LENGTH = 1000

    private val UNSUPPORTED = arrayOf(
        ":has(", ":-abp-", ":matches-", ":xpath(", ":upward(", ":remove(", ":style(",
        ":if(", ":contains(", ":has-text(", "::", ":-moz-", "::-webkit-", "[-ext-",
        "+js(", "xpath(", "{", "}", ";", "<", "@", "`", "\n", "\r"
    )

    class Keys(val classes: Array<String>, val ids: Array<String>, val tag: String?)

    fun isSupported(selector: String): Boolean {
        if (selector.isEmpty() || selector.length > MAX_LENGTH) return false
        if (selector.endsWith("\\")) return false
        for (token in UNSUPPORTED) {
            if (selector.contains(token)) return false
        }
        return true
    }

    /** キーを取り出せない場合は null。 */
    fun keysOf(selector: String): Keys? {
        val compound = rightmostCompound(selector) ?: return null
        val classes = ArrayList<String>(2)
        val ids = ArrayList<String>(1)
        var tag: String? = null
        var i = 0
        val n = compound.length
        if (n > 0 && compound[0].isLetter()) {
            val start = i
            while (i < n && (compound[i].isLetterOrDigit() || compound[i] == '-')) i++
            tag = compound.substring(start, i).lowercase(Locale.ROOT)
        }
        while (i < n) {
            when (compound[i]) {
                '.', '#' -> {
                    val end = identEnd(compound, i + 1)
                    if (end <= i + 1) return null
                    val name = unescape(compound.substring(i + 1, end)) ?: return null
                    if (compound[i] == '.') classes.add(name) else ids.add(name)
                    i = end
                }
                '[' -> i = skipGroup(compound, i, '[', ']') ?: return null
                '(' -> i = skipGroup(compound, i, '(', ')') ?: return null
                ':' -> {
                    i++
                    while (i < n && (compound[i].isLetterOrDigit() || compound[i] == '-')) i++
                    if (i < n && compound[i] == '(') {
                        i = skipGroup(compound, i, '(', ')') ?: return null
                    }
                }
                else -> i++
            }
        }
        return Keys(classes.toTypedArray(), ids.toTypedArray(), tag)
    }

    private fun rightmostCompound(selector: String): String? {
        var depth = 0
        var i = selector.length - 1
        while (i >= 0) {
            val c = selector[i]
            when {
                c == ')' || c == ']' -> depth++
                c == '(' || c == '[' -> {
                    depth--
                    if (depth < 0) return null
                }
                c == '\\' -> i--
                depth == 0 && (c == ' ' || c == '\t' || c == '>' || c == '+' || c == '~') -> {
                    if (i == selector.length - 1) return null
                    return selector.substring(i + 1)
                }
            }
            i--
        }
        return if (depth == 0) selector else null
    }

    private fun identEnd(text: String, start: Int): Int {
        var i = start
        while (i < text.length) {
            val c = text[i]
            if (c == '.' || c == '#' || c == '[' || c == '(' || c == ':' || c == '>' ||
                c == '+' || c == '~' || c == ' ' || c == '\t' || c == '*'
            ) {
                break
            }
            i++
        }
        return i
    }

    /** CSS のエスケープ（`\.` など）を解除します。16 進エスケープは扱わず null を返します。 */
    private fun unescape(raw: String): String? {
        if (!raw.contains('\\')) return raw
        val builder = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\') {
                if (i + 1 >= raw.length) return null
                val next = raw[i + 1]
                if (next.isDigit() || next.isWhitespace()) return null
                builder.append(next)
                i += 2
            } else {
                builder.append(c)
                i++
            }
        }
        return builder.toString()
    }

    /** [start] にある開き括弧に対応する閉じ括弧の次の位置を返します。 */
    private fun skipGroup(text: String, start: Int, open: Char, close: Char): Int? {
        var depth = 0
        var i = start
        var quote = ' '
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\\' -> i++
                quote != ' ' -> if (c == quote) quote = ' '
                c == '"' || c == '\'' -> quote = c
                c == open -> depth++
                c == close -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
            i++
        }
        return null
    }
}
