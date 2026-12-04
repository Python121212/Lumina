package com.lumina.search.filter

import java.util.Locale

/**
 * 広告ブロックの URL パターン（EasyList / Adblock Plus 互換のサブセット）。
 *
 * - `||example.com/path` — ドメイン固定。ホスト以降だけを照合します。
 * - `*` — 任意長の一致。
 * - `^` — セパレータ 1 文字、または URL の末尾。
 * - `|` — URL の先頭 / 末尾へのアンカー。
 *
 * 照合は小文字化した URL に対して行います（既定では大文字と小文字を区別しないため）。
 * 照合は「最後に見つけた `*` まで戻る」貪欲法なので、パターン数や `*` の数が増えても
 * 計算量は URL の長さに対してほぼ線形です。
 */
class UrlPattern private constructor(
    /** ドメイン固定ルールのホスト。汎用ルールでは null。 */
    val host: String?,
    /** パターン中のリテラル（空でないもの）。 */
    private val literals: Array<String>,
    /** トークン列。0 以上は [literals] の添字、[SEPARATOR] は `^`、[STAR] は `*`。 */
    private val tokens: IntArray,
    /** 指定位置から始まるトークン列（末尾は `*` で absorbs します）。 */
    private val anchoredTokens: IntArray,
    /** URL のどこからでも一致できるトークン列。 */
    private val anywhereTokens: IntArray,
    /** URL の末尾で終わるトークン列。 */
    private val endAnchoredTokens: IntArray,
    private val startAnchored: Boolean,
    private val endAnchored: Boolean,
    /** 汎用ルールで先頭が `/` の場合、直前がセグメント境界（パス先頭または `/`）であること。 */
    private val segmentStart: Boolean,
    /** リテラルが 1 つだけのルールか（直後に `^` があっても構いません）。 */
    private val singleLiteral: Boolean,
    /** [singleLiteral] のとき、リテラルの直後に `^` が必要か。 */
    private val singleSeparatorAfter: Boolean
) {

    /** ホスト以降の条件がない（`||example.com` または `||example.com^`）。 */
    val isHostOnly: Boolean
        get() = host != null && (tokens.isEmpty() || (tokens.size == 1 && tokens[0] == SEPARATOR))

    /** リテラルパートの数。 */
    val partCount: Int
        get() = literals.size

    fun literalAt(index: Int): String = literals[index]

    /** ドメイン固定ルールとして、[hostEnd] 以降を照合します。 */
    fun matchesHostAnchored(lowerUrl: String, hostEnd: Int): Boolean =
        matchesTokens(anchoredTokens, lowerUrl, hostEnd)

    /** 汎用ルールとして、URL 全体を照合します。 */
    fun matchesGeneric(lowerUrl: String, pathStart: Int): Boolean {
        if (!segmentStart) {
            val pattern = when {
                startAnchored && endAnchored -> tokens
                startAnchored -> anchoredTokens
                endAnchored -> endAnchoredTokens
                else -> anywhereTokens
            }
            return matchesTokens(pattern, lowerUrl, 0)
        }
        val first = literals[0]
        val pattern = if (endAnchored) tokens else anchoredTokens
        var from = 0
        while (true) {
            val index = lowerUrl.indexOf(first, from)
            if (index < 0) return false
            if (index == pathStart || (index > 0 && lowerUrl[index - 1] == '/')) {
                if (matchesTokens(pattern, lowerUrl, index)) return true
            }
            from = index + 1
        }
    }

    /**
     * リテラルが 1 つのルールが、[start, end) の一致で成立するかを返します。
     * それ以外のルールでは [matchesGeneric] にフォールバックします。
     */
    fun matchesLiteralAt(lowerUrl: String, pathStart: Int, start: Int, end: Int): Boolean {
        if (!singleLiteral) return matchesGeneric(lowerUrl, pathStart)
        if (startAnchored && start != 0) return false
        if (segmentStart && start != pathStart && !(start > 0 && lowerUrl[start - 1] == '/')) return false
        if (singleSeparatorAfter && end < lowerUrl.length && !isSeparator(lowerUrl[end])) return false
        if (endAnchored) {
            if (end == lowerUrl.length) return true
            if (!(singleSeparatorAfter && end + 1 == lowerUrl.length && isSeparator(lowerUrl[end]))) {
                return false
            }
        }
        return true
    }

    private fun matchesTokens(pattern: IntArray, url: String, start: Int): Boolean {
        val length = url.length
        val tokenCount = pattern.size
        var ti = 0
        var si = start
        var starTi = -1
        var starSi = -1
        while (si < length) {
            if (ti < tokenCount) {
                val token = pattern[ti]
                when {
                    token == STAR -> {
                        starTi = ti
                        starSi = si
                        ti++
                        continue
                    }
                    token == SEPARATOR -> {
                        if (isSeparator(url[si])) {
                            si++
                            ti++
                            continue
                        }
                    }
                    else -> {
                        val literal = literals[token]
                        if (url.startsWith(literal, si)) {
                            si += literal.length
                            ti++
                            continue
                        }
                    }
                }
            }
            if (starTi < 0) return false
            ti = starTi + 1
            starSi++
            si = starSi
        }
        // URL の末尾まで来たので、残りは `*` と `^`（末尾に一致）だけなら成立します。
        while (ti < tokenCount) {
            if (pattern[ti] >= 0) return false
            ti++
        }
        return true
    }

    companion object {
        private const val SEPARATOR = -1
        private const val STAR = -2
        private const val MAX_WILDCARDS = 16

        /** 解析できないパターン（正規表現やワイルドカードを含むホストなど）の場合は null。 */
        fun parse(raw: String): UrlPattern? {
            var text = raw.lowercase(Locale.ROOT)
            var host: String? = null
            var startAnchored = false
            if (text.startsWith("||")) {
                text = text.substring(2)
                var i = 0
                while (i < text.length && isHostChar(text[i])) i++
                val parsedHost = text.substring(0, i)
                if (parsedHost.isEmpty() || parsedHost.contains('*')) return null
                host = parsedHost
                text = text.substring(i)
            } else if (text.startsWith("|")) {
                startAnchored = true
                text = text.substring(1)
            }
            var endAnchored = false
            if (text.endsWith("|")) {
                endAnchored = true
                text = text.substring(0, text.length - 1)
            }

            val literals = ArrayList<String>(4)
            val tokens = ArrayList<Int>(8)
            val builder = StringBuilder()
            var wildcards = 0
            for (c in text) {
                when (c) {
                    '*' -> {
                        flush(builder, literals, tokens)
                        if (tokens.isEmpty() || tokens[tokens.size - 1] != STAR) {
                            tokens.add(STAR)
                            wildcards++
                        }
                    }
                    '^' -> {
                        flush(builder, literals, tokens)
                        if (tokens.isEmpty() || tokens[tokens.size - 1] != SEPARATOR) {
                            tokens.add(SEPARATOR)
                        }
                    }
                    else -> builder.append(c)
                }
            }
            flush(builder, literals, tokens)
            if (wildcards > MAX_WILDCARDS) return null

            val tokenArray = tokens.toIntArray()
            val anchored = withTrailingStar(tokenArray)
            val anywhere = withTrailingStar(withLeadingStar(tokenArray))
            val endAnchoredTokens = withLeadingStar(tokenArray)
            val segmentStart = host == null && !startAnchored && text.startsWith("/")
            val singleLiteral = literals.size == 1 &&
                (tokenArray.size == 1 || (tokenArray.size == 2 && tokenArray[1] == SEPARATOR))
            val singleSeparatorAfter = singleLiteral && tokenArray.size == 2
            return UrlPattern(
                host,
                literals.toTypedArray(),
                tokenArray,
                anchored,
                anywhere,
                endAnchoredTokens,
                startAnchored,
                endAnchored,
                segmentStart,
                singleLiteral,
                singleSeparatorAfter
            )
        }

        private fun withLeadingStar(tokens: IntArray): IntArray {
            if (tokens.isNotEmpty() && tokens[0] == STAR) return tokens
            return IntArray(tokens.size + 1).also {
                it[0] = STAR
                tokens.copyInto(it, 1)
            }
        }

        private fun withTrailingStar(tokens: IntArray): IntArray {
            if (tokens.isNotEmpty() && tokens[tokens.size - 1] == STAR) return tokens
            return IntArray(tokens.size + 1).also {
                tokens.copyInto(it)
                it[tokens.size] = STAR
            }
        }

        private fun flush(builder: StringBuilder, literals: ArrayList<String>, tokens: ArrayList<Int>) {
            if (builder.isEmpty()) return
            tokens.add(literals.size)
            literals.add(builder.toString())
            builder.setLength(0)
        }

        private fun isHostChar(c: Char): Boolean =
            c.isLetterOrDigit() || c == '-' || c == '.' || c == '_'

        /** ABP のセパレータ定義: 英数字と `_ - . %` 以外。 */
        fun isSeparator(c: Char): Boolean =
            !(c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '%')
    }
}
