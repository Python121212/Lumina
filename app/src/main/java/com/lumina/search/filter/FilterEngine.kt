package com.lumina.search.filter

import java.util.Locale

/** 1 リクエスト分の解析結果。スレッドごとに再利用して割り当てを減らします。 */
internal class RequestContext {

    var lower: String = ""
        private set
    var host: String = ""
        private set
    var hostEnd = 0
        private set
    var pathStart = 0
        private set
    var thirdParty = true
        private set
    var type = ResourceTypes.UNKNOWN
        private set

    /** リクエスト先が、表示中のページと同じホストか。 */
    var sameHost = false
        private set

    /** リクエスト先のホストとその親ドメイン。 */
    val chain = arrayOfNulls<String>(MAX_LABELS)
    var chainSize = 0
        private set

    /** 表示中のページのホストとその親ドメイン。 */
    val pageChain = arrayOfNulls<String>(MAX_LABELS)
    var pageChainSize = 0
        private set

    val sink = MatchSink()

    /** [GenericIndex] が複数パートのルールを数えるための作業領域（呼び出しのたびに 0 に戻します）。 */
    var partCounts = IntArray(0)
        private set
    var touchedRules = IntArray(0)
        private set

    fun ensureRuleScratch(size: Int) {
        if (partCounts.size < size) {
            partCounts = IntArray(size)
            touchedRules = IntArray(size)
        }
    }

    private var cachedPageHost: String? = null
    private var cachedPageSite: String? = null

    /** http / https 以外の URL は対象外として false を返します。 */
    fun prepare(url: String, pageHost: String?, type: Int): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        val schemeEnd = lower.indexOf("://")
        if (schemeEnd != 4 && schemeEnd != 5) return false
        if (schemeEnd == 4 && !lower.startsWith("http")) return false
        if (schemeEnd == 5 && !lower.startsWith("https")) return false

        var hostStart = schemeEnd + 3
        var hostEnd = hostStart
        val length = lower.length
        while (hostEnd < length) {
            val c = lower[hostEnd]
            if (c == '/' || c == '?' || c == '#') break
            hostEnd++
        }
        val authorityEnd = hostEnd
        val at = lower.lastIndexOf('@', authorityEnd - 1)
        if (at >= hostStart) hostStart = at + 1
        if (hostStart < authorityEnd && lower[hostStart] == '[') {
            val close = lower.indexOf(']', hostStart)
            if (close in hostStart until authorityEnd) {
                val colon = lower.indexOf(':', close + 1)
                hostEnd = if (colon in (close + 1) until authorityEnd) colon else close + 1
            }
        } else {
            val colon = lower.indexOf(':', hostStart)
            if (colon in hostStart until authorityEnd) hostEnd = colon
        }
        if (hostEnd <= hostStart) return false
        val requestHost = lower.substring(hostStart, hostEnd).removePrefix("www.")
        if (requestHost.isEmpty()) return false

        this.lower = lower
        this.host = requestHost
        this.hostEnd = hostEnd
        this.pathStart = authorityEnd
        this.type = type
        chainSize = fillChain(requestHost, chain)

        val normalizedPage = pageHost?.let { normalizeHost(it) }
        if (normalizedPage != cachedPageHost) {
            cachedPageHost = normalizedPage
            if (normalizedPage == null) {
                pageChainSize = 0
                cachedPageSite = null
            } else {
                pageChainSize = fillChain(normalizedPage, pageChain)
                cachedPageSite = siteOf(normalizedPage, pageChain, pageChainSize)
            }
        }
        thirdParty = cachedPageSite == null || siteOf(requestHost, chain, chainSize) != cachedPageSite
        sameHost = normalizedPage != null && requestHost == normalizedPage
        return true
    }

    fun chainContains(host: String): Boolean {
        for (i in 0 until chainSize) {
            if (chain[i] == host) return true
        }
        return false
    }

    companion object {
        const val MAX_LABELS = 8

        /** 2 階層の公開サフィックス（`co.jp` など）。完全な一覧ではありません。 */
        private val PUBLIC_SUFFIXES = setOf(
            "co.jp", "ne.jp", "or.jp", "ac.jp", "ad.jp", "ed.jp", "go.jp", "gr.jp", "lg.jp",
            "co.uk", "org.uk", "ac.uk", "gov.uk", "me.uk", "net.uk", "sch.uk",
            "com.au", "net.au", "org.au", "edu.au", "gov.au",
            "co.nz", "net.nz", "org.nz", "co.kr", "or.kr", "ne.kr", "re.kr", "pe.kr", "go.kr",
            "com.cn", "net.cn", "org.cn", "gov.cn", "com.tw", "org.tw", "idv.tw",
            "com.hk", "org.hk", "edu.hk", "com.sg", "com.my", "com.ph", "com.vn", "co.th", "in.th",
            "co.id", "co.in", "net.in", "org.in", "com.br", "net.br", "org.br", "com.mx", "org.mx",
            "com.ar", "net.ar", "org.ar", "com.co", "com.tr", "com.ua", "com.pl", "com.ru",
            "com.sa", "com.eg", "co.za", "org.za", "co.il", "com.pk", "com.bd", "com.np",
            "co.ke", "com.ng", "com.gh", "com.ec", "com.uy", "com.ve", "com.bo", "com.py",
            "com.pe", "com.do", "com.gt", "com.sv", "com.hn", "com.ni", "com.pa", "com.cu",
            "com.pr", "co.cr", "com.cy", "com.mt", "com.gr", "com.pt", "com.es", "com.de",
            "com.fr", "com.se", "com.no", "com.dk", "com.fi", "com.it", "com.nl", "com.be"
        )

        fun normalizeHost(host: String): String = host.lowercase(Locale.ROOT).removePrefix("www.")

        /** ホストとその親ドメインを [target] に格納し、件数を返します。 */
        fun fillChain(host: String, target: Array<String?>): Int {
            var count = 0
            var start = 0
            while (count < MAX_LABELS) {
                target[count++] = host.substring(start)
                val dot = host.indexOf('.', start)
                if (dot < 0) break
                start = dot + 1
            }
            return count
        }

        /** 登録可能ドメイン（サイト）を近似的に求めます。 */
        fun siteOf(host: String, chain: Array<String?>, size: Int): String {
            if (size == 0) return host
            val tld = chain[size - 1]!!
            if (tld.isNotEmpty() && tld.all { it in '0'..'9' }) return host
            if (size >= 3 && PUBLIC_SUFFIXES.contains(chain[size - 2] + "." + tld)) {
                return chain[size - 3]!!
            }
            return if (size >= 2) chain[size - 2]!! else host
        }
    }
}

/**
 * ドメイン固定でないルール（`/ads/`、`adsbygoogle` など）の索引。
 *
 * リテラルパートを Aho-Corasick オートマトンに入れておき、URL を 1 回走査するだけで
 * 候補を絞り込みます。
 */
internal class GenericIndex private constructor(
    private val rules: Array<NetworkRule>,
    private val automaton: AhoCorasick?,
    private val partRule: IntArray,
    private val partLength: IntArray,
    private val ruleParts: IntArray,
    private val always: IntArray
) {

    val isEmpty: Boolean
        get() = rules.isEmpty()

    /**
     * [ctx] の URL に一致するルールがあるかを返します。
     *
     * 複数パートのルールは、すべてのリテラルが URL に現れた時点で初めて照合します。
     * `*` をまたぐ短いリテラル（`.com/` など）だけでは照合しないので、無駄な検証が避けられます。
     */
    fun matchesAny(ctx: RequestContext): Boolean {
        if (rules.isEmpty()) return false
        for (i in always.indices) {
            if (matches(rules[always[i]], ctx, -1, 0)) return true
        }
        val ac = automaton ?: return false
        val sink = ctx.sink
        sink.clear()
        ac.scan(ctx.lower, 0, ctx.lower.length, sink)
        val data = sink.data
        val size = sink.size
        ctx.ensureRuleScratch(rules.size)
        val counts = ctx.partCounts
        val touched = ctx.touchedRules
        var touchedSize = 0
        var result = false
        var i = 0
        while (i < size) {
            val id = data[i]
            val end = data[i + 1]
            i += 2
            val ruleId = partRule[id]
            val count = counts[ruleId]
            if (count == 0) touched[touchedSize++] = ruleId
            counts[ruleId] = count + 1
            if (count + 1 == ruleParts[ruleId] && matches(rules[ruleId], ctx, id, end)) {
                result = true
                break
            }
        }
        for (j in 0 until touchedSize) counts[touched[j]] = 0
        return result
    }

    private fun matches(rule: NetworkRule, ctx: RequestContext, partId: Int, end: Int): Boolean {
        if (!rule.partyMatches(ctx.thirdParty)) return false
        if (!rule.typeMatches(ctx.type)) return false
        if (!rule.domainMatches(ctx.pageChain, ctx.pageChainSize)) return false
        val pattern = rule.pattern
        return if (partId < 0) {
            pattern.matchesGeneric(ctx.lower, ctx.pathStart)
        } else {
            pattern.matchesLiteralAt(ctx.lower, ctx.pathStart, end - partLength[partId], end)
        }
    }

    companion object {
        fun build(rules: List<NetworkRule>): GenericIndex {
            if (rules.isEmpty()) {
                return GenericIndex(emptyArray(), null, IntArray(0), IntArray(0), IntArray(0), IntArray(0))
            }
            val literals = ArrayList<String>(rules.size)
            val partRule = ArrayList<Int>(rules.size)
            val partLength = ArrayList<Int>(rules.size)
            val ruleParts = IntArray(rules.size)
            val always = ArrayList<Int>(0)
            for ((index, rule) in rules.withIndex()) {
                val pattern = rule.pattern
                var added = 0
                for (part in 0 until pattern.partCount) {
                    val literal = pattern.literalAt(part)
                    if (literal.isEmpty()) continue
                    literals.add(literal)
                    partRule.add(index)
                    partLength.add(literal.length)
                    added++
                }
                ruleParts[index] = added
                if (added == 0) always.add(index)
            }
            val automaton = if (literals.isEmpty()) null else AhoCorasick.build(literals)
            return GenericIndex(
                rules.toTypedArray(),
                automaton,
                partRule.toIntArray(),
                partLength.toIntArray(),
                ruleParts,
                always.toIntArray()
            )
        }
    }
}

/** ページ内の要素を隠す CSS セレクタ。 */
internal class GenericSelector(
    val selector: String,
    private val classes: Array<String>,
    private val ids: Array<String>,
    private val tag: String?
) {
    fun matches(pageClasses: Set<String>, pageIds: Set<String>, pageTags: Set<String>): Boolean {
        for (name in classes) if (!pageClasses.contains(name)) return false
        for (name in ids) if (!pageIds.contains(name)) return false
        return tag == null || pageTags.contains(tag)
    }
}

internal class SpecificRule(
    val selector: String,
    val excludes: Set<String>,
    val wildcardExcludes: Set<String>
)

internal class WildcardRule(
    val prefix: String,
    val selector: String,
    val excludes: Set<String>,
    val wildcardExcludes: Set<String>
)

/** 要素非表示ルールの索引。 */
internal class CosmeticRules private constructor(
    private val byClass: Map<String, List<GenericSelector>>,
    private val byId: Map<String, List<GenericSelector>>,
    private val byTag: Map<String, List<GenericSelector>>,
    private val unkeyed: List<GenericSelector>,
    private val specific: Map<String, List<SpecificRule>>,
    private val wildcardSpecific: List<WildcardRule>,
    private val exceptions: Map<String, Set<String>>,
    private val wildcardExceptions: List<WildcardRule>,
    private val genericHideDisabled: Set<String>,
    private val elemHideDisabled: Set<String>,
    private val genericHideDisabledGlobally: Boolean,
    private val elemHideDisabledGlobally: Boolean
) {

    val isEmpty: Boolean
        get() = byClass.isEmpty() && byId.isEmpty() && byTag.isEmpty() && unkeyed.isEmpty() &&
            specific.isEmpty() && wildcardSpecific.isEmpty()

    /**
     * [host] のページで非表示にするセレクタを返します。
     *
     * @param classes ページ内に存在する class 名
     * @param ids ページ内に存在する id
     * @param tags ページ内に存在するタグ名（小文字）
     */
    fun selectorsFor(
        host: String,
        classes: Set<String>,
        ids: Set<String>,
        tags: Set<String>
    ): List<String> {
        if (isEmpty) return emptyList()
        val normalized = RequestContext.normalizeHost(host)
        if (normalized.isEmpty()) return emptyList()
        val chain = arrayOfNulls<String>(RequestContext.MAX_LABELS)
        val chainSize = RequestContext.fillChain(normalized, chain)
        if (elemHideDisabledGlobally || containsAny(elemHideDisabled, chain, chainSize)) return emptyList()

        val result = LinkedHashSet<String>()
        for (i in 0 until chainSize) {
            val rules = specific[chain[i]] ?: continue
            for (rule in rules) {
                if (excluded(rule.excludes, rule.wildcardExcludes, chain, chainSize)) continue
                result.add(rule.selector)
            }
        }
        for (rule in wildcardSpecific) {
            if (!matchesWildcard(rule.prefix, chain, chainSize)) continue
            if (excluded(rule.excludes, rule.wildcardExcludes, chain, chainSize)) continue
            result.add(rule.selector)
        }
        if (!genericHideDisabledGlobally && !containsAny(genericHideDisabled, chain, chainSize)) {
            for (name in classes) {
                val list = byClass[name] ?: continue
                for (selector in list) {
                    if (selector.matches(classes, ids, tags)) result.add(selector.selector)
                }
            }
            for (name in ids) {
                val list = byId[name] ?: continue
                for (selector in list) {
                    if (selector.matches(classes, ids, tags)) result.add(selector.selector)
                }
            }
            for (name in tags) {
                val list = byTag[name] ?: continue
                for (selector in list) {
                    if (selector.matches(classes, ids, tags)) result.add(selector.selector)
                }
            }
            for (selector in unkeyed) {
                if (selector.matches(classes, ids, tags)) result.add(selector.selector)
            }
        }
        if (exceptions.isNotEmpty() || wildcardExceptions.isNotEmpty()) {
            val excludedSelectors = HashSet<String>()
            for (i in 0 until chainSize) {
                exceptions[chain[i]]?.let { excludedSelectors.addAll(it) }
            }
            for (rule in wildcardExceptions) {
                if (matchesWildcard(rule.prefix, chain, chainSize)) excludedSelectors.add(rule.selector)
            }
            if (excludedSelectors.isNotEmpty()) result.removeAll(excludedSelectors)
        }
        return result.toList()
    }

    private fun containsAny(domains: Set<String>, chain: Array<String?>, size: Int): Boolean {
        if (domains.isEmpty()) return false
        for (i in 0 until size) {
            if (domains.contains(chain[i])) return true
        }
        return false
    }

    private fun matchesWildcard(prefix: String, chain: Array<String?>, size: Int): Boolean {
        for (i in 0 until size) {
            val value = chain[i] ?: continue
            if (value == prefix || value.startsWith("$prefix.")) return true
        }
        return false
    }

    private fun excluded(
        excludes: Set<String>,
        wildcardExcludes: Set<String>,
        chain: Array<String?>,
        size: Int
    ): Boolean {
        if (excludes.isNotEmpty() && containsAny(excludes, chain, size)) return true
        if (wildcardExcludes.isNotEmpty()) {
            for (prefix in wildcardExcludes) {
                if (matchesWildcard(prefix, chain, size)) return true
            }
        }
        return false
    }

    class Builder {
        private val byClass = HashMap<String, MutableList<GenericSelector>>()
        private val byId = HashMap<String, MutableList<GenericSelector>>()
        private val byTag = HashMap<String, MutableList<GenericSelector>>()
        private val unkeyed = ArrayList<GenericSelector>()
        private val specific = HashMap<String, MutableList<SpecificRule>>()
        private val wildcardSpecific = ArrayList<WildcardRule>()
        private val exceptions = HashMap<String, MutableSet<String>>()
        private val wildcardExceptions = ArrayList<WildcardRule>()
        private val genericHideDisabled = HashSet<String>()
        private val elemHideDisabled = HashSet<String>()
        private var genericHideDisabledGlobally = false
        private var elemHideDisabledGlobally = false
        var count = 0
            private set

        fun addGeneric(selector: String, keys: SelectorKeys.Keys) {
            val entry = GenericSelector(selector, keys.classes, keys.ids, keys.tag)
            when {
                keys.classes.isNotEmpty() -> byClass.getOrPut(keys.classes[0]) { ArrayList() }.add(entry)
                keys.ids.isNotEmpty() -> byId.getOrPut(keys.ids[0]) { ArrayList() }.add(entry)
                keys.tag != null -> byTag.getOrPut(keys.tag) { ArrayList() }.add(entry)
                else -> unkeyed.add(entry)
            }
            count++
        }

        fun addSpecific(
            includes: List<String>,
            excludes: List<String>,
            wildcardIncludes: List<String>,
            wildcardExcludes: List<String>,
            selector: String,
            exception: Boolean
        ) {
            val excludeSet = if (excludes.isEmpty()) emptySet() else excludes.toSet()
            val wildcardExcludeSet = if (wildcardExcludes.isEmpty()) emptySet() else wildcardExcludes.toSet()
            if (exception) {
                for (domain in includes) {
                    exceptions.getOrPut(domain) { HashSet() }.add(selector)
                }
                for (prefix in wildcardIncludes) {
                    wildcardExceptions.add(WildcardRule(prefix, selector, excludeSet, wildcardExcludeSet))
                }
            } else {
                val rule = SpecificRule(selector, excludeSet, wildcardExcludeSet)
                for (domain in includes) {
                    specific.getOrPut(domain) { ArrayList() }.add(rule)
                }
                for (prefix in wildcardIncludes) {
                    wildcardSpecific.add(WildcardRule(prefix, selector, excludeSet, wildcardExcludeSet))
                }
            }
            count++
        }

        fun addControl(domain: String?, generichideOnly: Boolean) {
            if (domain == null) {
                if (generichideOnly) genericHideDisabledGlobally = true else elemHideDisabledGlobally = true
            } else if (generichideOnly) {
                genericHideDisabled.add(domain)
            } else {
                elemHideDisabled.add(domain)
            }
        }

        fun build(): CosmeticRules = CosmeticRules(
            byClass, byId, byTag, unkeyed, specific, wildcardSpecific,
            exceptions, wildcardExceptions, genericHideDisabled, elemHideDisabled,
            genericHideDisabledGlobally, elemHideDisabledGlobally
        )
    }
}

/**
 * 広告ブロックのルールをコンパイルした、照合用のエンジン。
 *
 * - ドメインルールはホストごとのフラグとルールのリストに分けたハッシュ表
 * - 汎用ルールは Aho-Corasick オートマトン
 * - 要素非表示ルールは class / id / tag ごとの索引
 *
 * を持つため、1 リクエストあたりの照合は数マイクロ秒で終わります。
 * インスタンスは不変で、スレッドをまたいで共有できます。
 */
class FilterEngine private constructor(
    private val hostFlags: HashMap<String, Int>,
    private val hostRules: Map<String, List<NetworkRule>>,
    private val domainRules: Map<String, List<NetworkRule>>,
    private val genericBlock: GenericIndex,
    private val genericAllow: GenericIndex,
    private val cosmetic: CosmeticRules,
    val networkRuleCount: Int,
    val cosmeticRuleCount: Int,
    val skippedRuleCount: Int
) {

    private val context = ThreadLocal.withInitial { RequestContext() }

    val isEmpty: Boolean
        get() = networkRuleCount == 0 && cosmeticRuleCount == 0

    /**
     * [url] へのリクエストに対する判定を返します（[NONE] / [BLOCK] / [ALLOW]）。
     *
     * @param pageHost 表示中のページのホスト（不明なら null）
     * @param type リソース種別（不明なら [ResourceTypes.UNKNOWN]）
     */
    fun decision(
        url: String,
        pageHost: String?,
        type: Int = ResourceTypes.UNKNOWN
    ): Int {
        if (hostFlags.isEmpty() && hostRules.isEmpty() && domainRules.isEmpty() && genericBlock.isEmpty) {
            return NONE
        }
        val ctx = context.get()
        if (!ctx.prepare(url, pageHost, type)) return NONE

        // ホスト単位のフラグ（オプションのない ||host^ など）
        if (hostFlags.isNotEmpty()) {
            val partyShift = if (ctx.thirdParty) 1 else 2
            val allowMask = ALLOW_ANY or (ALLOW_ANY shl partyShift)
            val blockMask = BLOCK_ANY or (BLOCK_ANY shl partyShift)
            var block = false
            for (i in 0 until ctx.chainSize) {
                val flags = hostFlags[ctx.chain[i]] ?: continue
                if (flags and allowMask != 0) return ALLOW
                // 表示中のページ自身のホストは、ホスト単位のルールではブロックしません
                // （共有ドメインのサイト自体が壊れないようにするため）。
                if (flags and blockMask != 0 && !ctx.sameHost) block = true
            }
            if (block) return BLOCK
        }

        // ドメイン固定のルール（パスやオプションあり）
        if (hostRules.isNotEmpty()) {
            var block = false
            for (i in 0 until ctx.chainSize) {
                val rules = hostRules[ctx.chain[i]] ?: continue
                for (rule in rules) {
                    if (!rule.partyMatches(ctx.thirdParty)) continue
                    if (!rule.typeMatches(ctx.type)) continue
                    if (!rule.domainMatches(ctx.pageChain, ctx.pageChainSize)) continue
                    if (!rule.pattern.matchesHostAnchored(ctx.lower, ctx.hostEnd)) continue
                    if (rule.allow) return ALLOW
                    block = true
                }
            }
            if (block) return BLOCK
        }

        // domain= で指定されたページだけで有効なルール
        if (domainRules.isNotEmpty()) {
            var block = false
            for (i in 0 until ctx.pageChainSize) {
                val rules = domainRules[ctx.pageChain[i]] ?: continue
                for (rule in rules) {
                    if (!rule.partyMatches(ctx.thirdParty)) continue
                    if (!rule.typeMatches(ctx.type)) continue
                    if (!rule.domainMatches(ctx.pageChain, ctx.pageChainSize)) continue
                    val pattern = rule.pattern
                    val host = pattern.host
                    val matched = if (host != null) {
                        ctx.chainContains(host) && pattern.matchesHostAnchored(ctx.lower, ctx.hostEnd)
                    } else {
                        pattern.matchesGeneric(ctx.lower, ctx.pathStart)
                    }
                    if (!matched) continue
                    if (rule.allow) return ALLOW
                    block = true
                }
            }
            if (block) return BLOCK
        }

        // 汎用ルール
        if (genericAllow.matchesAny(ctx)) return ALLOW
        return if (genericBlock.matchesAny(ctx)) BLOCK else NONE
    }

    /**
     * [url] へのリクエストをブロックすべきかを返します。
     *
     * @param pageHost 表示中のページのホスト（不明なら null）
     * @param type リソース種別（不明なら [ResourceTypes.UNKNOWN]）
     */
    fun shouldBlock(
        url: String,
        pageHost: String?,
        type: Int = ResourceTypes.UNKNOWN
    ): Boolean = decision(url, pageHost, type) == BLOCK

    /** [host] のページで非表示にするセレクタを返します。 */
    fun selectorsFor(
        host: String,
        classes: Set<String>,
        ids: Set<String>,
        tags: Set<String>
    ): List<String> = cosmetic.selectorsFor(host, classes, ids, tags)

    companion object {
        /** どのルールにも一致しなかった。 */
        const val NONE = 0

        /** ブロックするルールに一致した。 */
        const val BLOCK = 1

        /** 許可するルールに一致した。 */
        const val ALLOW = 2

        private const val BLOCK_ANY = 1
        private const val BLOCK_THIRD = 1 shl 1
        private const val BLOCK_FIRST = 1 shl 2
        private const val ALLOW_ANY = 1 shl 3
        private const val ALLOW_THIRD = 1 shl 4
        private const val ALLOW_FIRST = 1 shl 5

        val EMPTY: FilterEngine = compile(emptyList())

        /** フィルタリストのテキスト（複数可）からエンジンを作ります。 */
        fun compile(texts: List<String>): FilterEngine {
            val compiler = FilterCompiler()
            for (text in texts) FilterParser.parse(text, compiler)
            return compiler.build()
        }

        fun compile(text: String): FilterEngine = compile(listOf(text))
    }

    private class FilterCompiler : RuleSink {
        private val hostFlags = HashMap<String, Int>(4096)
        private val hostRules = HashMap<String, MutableList<NetworkRule>>()
        private val domainRules = HashMap<String, MutableList<NetworkRule>>()
        private val genericBlock = ArrayList<NetworkRule>()
        private val genericAllow = ArrayList<NetworkRule>()
        private val cosmetic = CosmeticRules.Builder()
        private var networkRuleCount = 0
        private var skippedRuleCount = 0

        override fun addHostFlag(host: String, allow: Boolean, party: Int) {
            val bit = when {
                allow && party == NetworkRule.PARTY_THIRD -> ALLOW_THIRD
                allow && party == NetworkRule.PARTY_FIRST -> ALLOW_FIRST
                allow -> ALLOW_ANY
                party == NetworkRule.PARTY_THIRD -> BLOCK_THIRD
                party == NetworkRule.PARTY_FIRST -> BLOCK_FIRST
                else -> BLOCK_ANY
            }
            val current = hostFlags[host]
            hostFlags[host] = if (current == null) bit else current or bit
            networkRuleCount++
        }

        override fun addHostRule(host: String, rule: NetworkRule) {
            hostRules.getOrPut(host) { ArrayList(2) }.add(rule)
            networkRuleCount++
        }

        override fun addDomainRule(domain: String, rule: NetworkRule) {
            domainRules.getOrPut(domain) { ArrayList(2) }.add(rule)
            networkRuleCount++
        }

        override fun addGenericRule(rule: NetworkRule) {
            if (rule.allow) genericAllow.add(rule) else genericBlock.add(rule)
            networkRuleCount++
        }

        override fun addGenericSelector(selector: String) {
            val keys = SelectorKeys.keysOf(selector) ?: return
            cosmetic.addGeneric(selector, keys)
        }

        override fun addSpecificSelector(
            includes: List<String>,
            excludes: List<String>,
            wildcardIncludes: List<String>,
            wildcardExcludes: List<String>,
            selector: String,
            exception: Boolean
        ) {
            cosmetic.addSpecific(includes, excludes, wildcardIncludes, wildcardExcludes, selector, exception)
        }

        override fun addCosmeticControl(domain: String?, generichideOnly: Boolean) {
            cosmetic.addControl(domain, generichideOnly)
        }

        override fun skipped() {
            skippedRuleCount++
        }

        fun build(): FilterEngine = FilterEngine(
            hostFlags,
            hostRules,
            domainRules,
            GenericIndex.build(genericBlock),
            GenericIndex.build(genericAllow),
            cosmetic.build(),
            networkRuleCount,
            cosmetic.count,
            skippedRuleCount
        )
    }
}
