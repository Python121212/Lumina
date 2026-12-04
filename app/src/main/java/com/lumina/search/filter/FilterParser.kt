package com.lumina.search.filter

import java.util.Locale

/** [FilterParser] が解析したルールの追加先。 */
internal interface RuleSink {
    /** オプションのないドメインルール（`||example.com^`）。 */
    fun addHostFlag(host: String, allow: Boolean, party: Int)

    /** ドメイン固定のルール（パスやオプションあり）。 */
    fun addHostRule(host: String, rule: NetworkRule)

    /** `domain=` で指定されたページだけで有効なルール。 */
    fun addDomainRule(domain: String, rule: NetworkRule)

    /** ドメイン固定でないルール。 */
    fun addGenericRule(rule: NetworkRule)

    /** すべてのページで有効な要素非表示セレクタ（`##selector`）。 */
    fun addGenericSelector(selector: String)

    /**
     * 特定ページで有効な要素非表示セレクタ、またはその例外（`#@#`）。
     *
     * @param wildcardIncludes `example.*` のようなワイルドカードを含むページ
     * @param wildcardExcludes `~example.*` のようなワイルドカードで除外するページ
     */
    fun addSpecificSelector(
        includes: List<String>,
        excludes: List<String>,
        wildcardIncludes: List<String>,
        wildcardExcludes: List<String>,
        selector: String,
        exception: Boolean
    )

    /** 要素非表示の制御（`$generichide` / `$elemhide`）。[domain] が null なら全ページ。 */
    fun addCosmeticControl(domain: String?, generichideOnly: Boolean)

    /** 解析できなかった（または未対応の）ルール。 */
    fun skipped()
}

/**
 * EasyList / Adblock Plus 形式のフィルタリストを解析します。
 *
 * 対応するネットワークルール: `||domain^`、`||domain/path`、汎用パターン（`*` `^` `|`）、
 * 許可ルール（`@@`）、`$third-party` / `$~third-party` / `$domain=` / 種別指定。
 * 対応する要素非表示ルール: `##selector`、`domain##selector`、`domain#@#selector`。
 * 正規表現、scriptlet、拡張セレクタ（`:has()` など）、ポップアップやページ単位のルールは読み飛ばします。
 */
internal object FilterParser {

    private val UNSUPPORTED_OPTIONS = setOf(
        "popup", "popunder", "document", "csp", "redirect", "redirect-rule", "rewrite", "replace",
        "removeparam", "urltransform", "header", "removeheader", "permissions", "denyallow", "to",
        "from", "method", "ipaddress", "app", "network", "extension", "empty", "mp4", "badfilter",
        "match-case", "webrtc", "inline-script", "inline-font", "preload", "favicon", "csp_report",
        "jsonprune", "referrerpolicy", "modifyparties", "strict1p", "strict3p", "genericblock",
        "specifichide"
    )

    private val EXTENDED_COSMETIC_MARKERS = arrayOf("#?#", "#$#", "#%#", "#@?#", "#@$#", "#@%#")

    /** テキスト全体を行単位で解析します。 */
    fun parse(text: String, sink: RuleSink) {
        val length = text.length
        var start = 0
        while (start < length) {
            var end = text.indexOf('\n', start)
            if (end < 0) end = length
            var lineEnd = end
            if (lineEnd > start && text[lineEnd - 1] == '\r') lineEnd--
            if (lineEnd > start) {
                val c = text[start]
                if (c != '!' && c != '[' && c != ' ' && c != '\t') {
                    parseLine(text.substring(start, lineEnd), sink)
                }
            }
            start = end + 1
        }
    }

    private fun parseLine(line: String, sink: RuleSink) {
        if (line.indexOf('#') >= 0 && parseCosmetic(line, sink)) return
        parseNetwork(line, sink)
    }

    private fun parseNetwork(line: String, sink: RuleSink) {
        val allow = line.startsWith("@@")
        val body = if (allow) line.substring(2) else line
        if (body.isEmpty()) return
        if (body[0] == '/') {
            val last = body.lastIndexOf('/')
            if (last > 0 && (last == body.length - 1 || body[last + 1] == '$')) {
                sink.skipped()
                return
            }
        }
        val dollar = body.lastIndexOf('$')
        val hasOptions = dollar >= 0 && dollar + 1 < body.length &&
            (body[dollar + 1].isLetter() || body[dollar + 1] == '~')
        val patternText = if (hasOptions) body.substring(0, dollar) else body
        val optionsText = if (hasOptions) body.substring(dollar + 1) else ""

        // 高速パス: オプションのない ||host^ / ||host
        if (optionsText.isEmpty() && patternText.startsWith("||")) {
            val host = hostOf(patternText, 2)
            if (host != null) {
                val rest = patternText.length - 2 - host.length
                if (rest == 0 || (rest == 1 && patternText[patternText.length - 1] == '^')) {
                    sink.addHostFlag(host.lowercase(Locale.ROOT), allow, NetworkRule.PARTY_ANY)
                    return
                }
            }
        }

        var party = NetworkRule.PARTY_ANY
        var includeTypes = 0
        var excludeTypes = 0
        var includeDomains: MutableSet<String>? = null
        var excludeDomains: MutableSet<String>? = null
        var skip = false
        var cosmeticControl = 0
        var start = 0
        while (start <= optionsText.length) {
            var end = optionsText.indexOf(',', start)
            if (end < 0) end = optionsText.length
            if (end > start) {
                val token = optionsText.substring(start, end).trim().lowercase(Locale.ROOT)
                val negated = token.startsWith("~")
                var name = if (negated) token.substring(1) else token
                var value = ""
                val equals = name.indexOf('=')
                if (equals >= 0) {
                    value = name.substring(equals + 1)
                    name = name.substring(0, equals)
                }
                when {
                    name == "third-party" ->
                        party = if (negated) NetworkRule.PARTY_FIRST else NetworkRule.PARTY_THIRD
                    name == "all" -> Unit
                    name == "important" -> Unit
                    name == "domain" -> {
                        if (value.contains('*')) {
                            skip = true
                        } else {
                            var from = 0
                            while (from <= value.length) {
                                var to = value.indexOf('|', from)
                                if (to < 0) to = value.length
                                if (to > from) {
                                    val domain = value.substring(from, to)
                                    if (domain.startsWith("~")) {
                                        val excluded = domain.substring(1)
                                        if (excluded.isNotEmpty()) {
                                            (excludeDomains ?: mutableSetOf<String>().also { excludeDomains = it })
                                                .add(excluded)
                                        }
                                    } else if (domain.isNotEmpty()) {
                                        (includeDomains ?: mutableSetOf<String>().also { includeDomains = it })
                                            .add(domain)
                                    }
                                }
                                from = to + 1
                            }
                        }
                    }
                    name == "generichide" -> cosmeticControl = maxOf(cosmeticControl, 1)
                    name == "elemhide" -> cosmeticControl = 2
                    UNSUPPORTED_OPTIONS.contains(name) -> if (!negated) skip = true
                    else -> {
                        val bit = typeBit(name)
                        when {
                            bit == 0 -> if (!negated) skip = true
                            negated -> excludeTypes = excludeTypes or bit
                            else -> includeTypes = includeTypes or bit
                        }
                    }
                }
            }
            start = end + 1
        }

        if (cosmeticControl != 0) {
            val generichideOnly = cosmeticControl == 1
            if (patternText.startsWith("||")) {
                val host = hostOf(patternText, 2)
                if (host != null) {
                    sink.addCosmeticControl(host.lowercase(Locale.ROOT), generichideOnly)
                    return
                }
            }
            val includes = includeDomains
            if (includes != null) {
                for (domain in includes) sink.addCosmeticControl(domain, generichideOnly)
            } else if (patternText.isEmpty()) {
                sink.addCosmeticControl(null, generichideOnly)
            }
            // パターン付きのルール（`@@://localhost/$generichide` など）は対象外にします。
            return
        }
        if (skip) {
            sink.skipped()
            return
        }

        val pattern = UrlPattern.parse(patternText)
        if (pattern == null) {
            sink.skipped()
            return
        }
        val rule = NetworkRule(pattern, allow, party, includeTypes, excludeTypes, includeDomains, excludeDomains)
        val host = pattern.host
        val includes = includeDomains
        when {
            includes != null -> for (domain in includes) sink.addDomainRule(domain, rule)
            host == null -> sink.addGenericRule(rule)
            pattern.isHostOnly && includeTypes == 0 && excludeTypes == 0 && excludeDomains == null &&
                party != NetworkRule.PARTY_ANY -> sink.addHostFlag(host, allow, party)
            else -> sink.addHostRule(host, rule)
        }
    }

    /** `||` の直後に続くホストを返します。空またはワイルドカードを含む場合は null。 */
    private fun hostOf(pattern: String, start: Int): String? {
        var i = start
        while (i < pattern.length) {
            val c = pattern[i]
            if (!(c.isLetterOrDigit() || c == '-' || c == '.' || c == '_')) break
            i++
        }
        if (i == start) return null
        val host = pattern.substring(start, i)
        return if (host.contains('*')) null else host
    }

    private fun typeBit(name: String): Int = when (name) {
        "script" -> ResourceTypes.SCRIPT
        "image" -> ResourceTypes.IMAGE
        "stylesheet" -> ResourceTypes.STYLESHEET
        "xmlhttprequest", "xhr" -> ResourceTypes.XMLHTTPREQUEST
        "subdocument", "frame" -> ResourceTypes.SUBDOCUMENT
        "media" -> ResourceTypes.MEDIA
        "font" -> ResourceTypes.FONT
        "ping", "beacon" -> ResourceTypes.PING
        "other" -> ResourceTypes.OTHER
        "object" -> ResourceTypes.OBJECT
        "websocket" -> ResourceTypes.WEBSOCKET
        else -> 0
    }

    /** 要素非表示ルールとして処理した場合は true。 */
    private fun parseCosmetic(line: String, sink: RuleSink): Boolean {
        val plain = line.indexOf("##")
        val exception = line.indexOf("#@#")
        val marker: Int
        val isException: Boolean
        if (plain >= 0 && (exception < 0 || plain < exception)) {
            marker = plain
            isException = false
        } else if (exception >= 0) {
            marker = exception
            isException = true
        } else {
            for (extended in EXTENDED_COSMETIC_MARKERS) {
                if (line.contains(extended)) return true
            }
            return false
        }
        val selector = line.substring(marker + if (isException) 3 else 2).trim()
        if (!SelectorKeys.isSupported(selector)) return true
        val keys = SelectorKeys.keysOf(selector)
        if (keys == null) return true

        val domainsText = line.substring(0, marker)
        if (domainsText.isEmpty()) {
            if (isException) return true
            sink.addGenericSelector(selector)
            return true
        }

        val includes = ArrayList<String>(2)
        val excludes = ArrayList<String>(0)
        val wildcardIncludes = ArrayList<String>(0)
        val wildcardExcludes = ArrayList<String>(0)
        var start = 0
        while (start <= domainsText.length) {
            var end = domainsText.indexOf(',', start)
            if (end < 0) end = domainsText.length
            if (end > start) {
                val token = domainsText.substring(start, end).trim().lowercase(Locale.ROOT)
                val excluded = token.startsWith("~")
                val domain = if (excluded) token.substring(1) else token
                if (domain.isNotEmpty()) {
                    val wildcard = domain.endsWith(".*")
                    val normalized = if (wildcard) domain.substring(0, domain.length - 2) else domain
                    if (normalized.isNotEmpty()) {
                        when {
                            wildcard && excluded -> wildcardExcludes.add(normalized)
                            wildcard -> wildcardIncludes.add(normalized)
                            excluded -> excludes.add(normalized)
                            else -> includes.add(normalized)
                        }
                    }
                }
            }
            start = end + 1
        }
        if (includes.isEmpty() && wildcardIncludes.isEmpty()) {
            // 除外ドメインだけのルールは対象外にします。
            return true
        }
        sink.addSpecificSelector(includes, excludes, wildcardIncludes, wildcardExcludes, selector, isException)
        return true
    }
}
