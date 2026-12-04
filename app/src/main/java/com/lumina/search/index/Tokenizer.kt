package com.lumina.search.index

import java.text.Normalizer
import java.util.Locale

/**
 * 検索用のトークナイザ。
 *
 * クローラー（`search-engine/crawler.py` の `tokenize`）と同じ規則で、テキストを単語と
 * CJK バイグラムに分割します。インデックスとクエリで同じ規則を使うため、辞書を必要とせずに
 * 日本語の検索ができます。
 *
 * 1. NFKC 正規化（半角カナ・全角英数を統一）して小文字化します。
 * 2. 英数字の連続は 1 つの単語にします。
 * 3. 漢字・かなの連続は 2 文字ずつのバイグラムにします（1 文字だけならそのまま）。
 */
object Tokenizer {

    fun tokens(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val result = ArrayList<String>(normalized.length / 2 + 1)
        var index = 0
        val length = normalized.length
        while (index < length) {
            val c = normalized[index]
            if (isCjk(c)) {
                var end = index + 1
                while (end < length && isCjk(normalized[end])) end++
                if (end - index == 1) {
                    result.add(normalized.substring(index, end))
                } else {
                    for (start in index until end - 1) {
                        result.add(normalized.substring(start, start + 2))
                    }
                }
                index = end
            } else if (Character.isLetter(c) || Character.isDigit(c)) {
                var end = index + 1
                while (end < length) {
                    val next = normalized[end]
                    if (isCjk(next) || !(Character.isLetter(next) || Character.isDigit(next))) break
                    end++
                }
                result.add(normalized.substring(index, end))
                index = end
            } else {
                index++
            }
        }
        return result
    }

    /** 語の UTF-8 バイト列に対する FNV-1a 64 ビットハッシュ。 */
    fun hash(term: String): Long {
        var value = -0x340d631b7bdddcdbL
        for (byte in term.toByteArray(Charsets.UTF_8)) {
            value = value xor (byte.toLong() and 0xff)
            value *= 0x100000001b3L
        }
        return value
    }

    private fun isCjk(c: Char): Boolean {
        val code = c.code
        return (code in 0x3005..0x3006) || (code in 0x3041..0x309F) || (code in 0x30A0..0x30FF) ||
            (code in 0x31F0..0x31FF) || (code in 0x3400..0x4DBF) || (code in 0x4E00..0x9FFF) ||
            (code in 0xF900..0xFAFF) || (code in 0xFF66..0xFF9F) || (code in 0x1100..0x11FF) ||
            (code in 0xAC00..0xD7AF)
    }
}
