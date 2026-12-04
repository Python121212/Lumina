package com.lumina.search.filter

/**
 * ネットワークルール（通信のブロック / 許可）。
 *
 * @param pattern URL パターン
 * @param allow true なら許可ルール（`@@`）
 * @param party [PARTY_ANY] / [PARTY_THIRD] / [PARTY_FIRST]
 * @param includeTypes 対象の種別（0 なら全種別）
 * @param excludeTypes 除外する種別
 * @param includeDomains `domain=` で指定されたページ（null なら全ページ）
 * @param excludeDomains `domain=~...` で除外されたページ
 */
class NetworkRule(
    val pattern: UrlPattern,
    val allow: Boolean,
    val party: Int,
    val includeTypes: Int,
    val excludeTypes: Int,
    val includeDomains: Set<String>?,
    val excludeDomains: Set<String>?
) {

    fun partyMatches(thirdParty: Boolean): Boolean = when (party) {
        PARTY_THIRD -> thirdParty
        PARTY_FIRST -> !thirdParty
        else -> true
    }

    fun typeMatches(type: Int): Boolean {
        if (includeTypes != 0 && (type == ResourceTypes.UNKNOWN || includeTypes and type == 0)) {
            return false
        }
        return excludeTypes and type == 0
    }

    fun domainMatches(pageChain: Array<String?>, size: Int): Boolean {
        val includes = includeDomains
        if (includes != null) {
            var found = false
            for (i in 0 until size) {
                if (includes.contains(pageChain[i])) {
                    found = true
                    break
                }
            }
            if (!found) return false
        }
        val excludes = excludeDomains
        if (excludes != null) {
            for (i in 0 until size) {
                if (excludes.contains(pageChain[i])) return false
            }
        }
        return true
    }

    companion object {
        const val PARTY_ANY = 0
        const val PARTY_THIRD = 1
        const val PARTY_FIRST = 2
    }
}
