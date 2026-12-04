package com.lumina.search

import android.content.Context
import com.lumina.search.filter.BuiltinRules
import com.lumina.search.filter.FilterCatalog
import com.lumina.search.filter.FilterEngine
import com.lumina.search.filter.ResourceTypes
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * WebView のリクエストを判定し、広告・トラッカーをブロックします。
 *
 * 判定には [FilterEngine] を使います。起動直後は内蔵ルールだけで動くので待ち時間がなく、
 * 保存済みのフィルタリストはバックグラウンドでコンパイルして差し替えます。
 *
 * shouldInterceptRequest はバックグラウンドスレッドから呼ばれるため、エンジンは不変のオブジェクトを
 * 差し替え、ブロック数は AtomicInteger で数えます。
 */
class AdBlocker(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = SearchPrefs(appContext)
    private val updater = FilterListUpdater(appContext)

    /** 内蔵ルールと、取得したフィルタリスト。バックグラウンドでコンパイルして差し替えます。 */
    @Volatile
    private var baseEngine: FilterEngine = FilterEngine.compile(BuiltinRules.TEXT)

    /** カスタムルール。数が少ないので、設定の保存時にその場でコンパイルします。 */
    @Volatile
    private var customEngine: FilterEngine = FilterEngine.compile(customRulesText(prefs.customBlockRules))

    @Volatile
    private var allowedHosts: Set<String> = prefs.allowedHosts.map { normalizeHost(it) }.toSet()

    private val blockedCount = AtomicInteger(0)

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "lumina-filter").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    init {
        worker.execute {
            loadCachedLists()
            if (updater.isStale()) {
                // 自動更新は Wi-Fi など通信量の制限がない接続のときだけ行います。
                if (updater.update(unmeteredOnly = true).updated > 0) loadCachedLists()
            }
        }
    }

    fun resetBlockedCount() {
        blockedCount.set(0)
    }

    fun blockedCount(): Int = blockedCount.get()

    fun isHostAllowed(host: String): Boolean =
        matchesHost(normalizeHost(host), allowedHosts)

    /** [host] を許可している、許可リスト内のエントリを返します。 */
    fun allowedEntriesFor(host: String): Set<String> =
        domainChain(normalizeHost(host)).filter { allowedHosts.contains(it) }.toSet()

    /** ネットワークルールと要素非表示ルールの件数。 */
    fun networkRuleCount(): Int = baseEngine.networkRuleCount + customEngine.networkRuleCount

    fun cosmeticRuleCount(): Int = baseEngine.cosmeticRuleCount + customEngine.cosmeticRuleCount

    fun listStatuses(): List<FilterListUpdater.ListStatus> = updater.statuses()

    /**
     * [url] へのリクエストをブロックすべきかを返します。
     *
     * @param isMainFrame ページ本体の読み込みなら true（ページ本体はブロックしません）
     * @param pageHost 現在表示しているページのホスト
     * @param type リソース種別（[ResourceTypes.guess] で推測した値）
     */
    fun shouldBlock(
        url: String,
        isMainFrame: Boolean,
        pageHost: String?,
        type: Int = ResourceTypes.UNKNOWN
    ): Boolean {
        if (isMainFrame) return false
        val current = allowedHosts
        if (current.isNotEmpty()) {
            // 広告を許可したサイト上では、他サイトへのリクエストもブロックしません。
            if (pageHost != null && matchesHost(normalizeHost(pageHost), current)) return false
            val host = hostOf(url)
            if (host != null && matchesHost(host, current)) return false
        }
        // カスタムルールを優先し、許可ルールはフィルタリストのブロックより強いものとして扱います。
        val custom = customEngine.decision(url, pageHost, type)
        if (custom == FilterEngine.ALLOW) return false
        if (custom == FilterEngine.BLOCK) {
            blockedCount.incrementAndGet()
            return true
        }
        if (baseEngine.decision(url, pageHost, type) != FilterEngine.BLOCK) return false
        blockedCount.incrementAndGet()
        return true
    }

    /** [host] のページで非表示にするセレクタを返します。 */
    fun selectorsFor(
        host: String,
        classes: Set<String>,
        ids: Set<String>,
        tags: Set<String>
    ): List<String> {
        if (isHostAllowed(host)) return emptyList()
        val custom = customEngine.selectorsFor(host, classes, ids, tags)
        val base = baseEngine.selectorsFor(host, classes, ids, tags)
        if (custom.isEmpty()) return base
        if (base.isEmpty()) return custom
        return LinkedHashSet(base).apply { addAll(custom) }.toList()
    }

    /** 設定（カスタムルールと許可サイト）の変更を反映します。 */
    fun refresh() {
        allowedHosts = prefs.allowedHosts.map { normalizeHost(it) }.toSet()
        customEngine = FilterEngine.compile(customRulesText(prefs.customBlockRules))
    }

    /**
     * フィルタリストを取得して反映します。ネットワークを使うため、バックグラウンドスレッドから
     * 呼び出してください。
     */
    fun updateLists(): FilterListUpdater.UpdateResult {
        val result = updater.update(unmeteredOnly = false)
        if (result.updated > 0) loadCachedLists()
        return result
    }

    private fun loadCachedLists() {
        val texts = ArrayList<String>(FilterCatalog.LISTS.size + 1)
        texts.add(BuiltinRules.TEXT)
        texts.addAll(updater.cachedTexts())
        baseEngine = FilterEngine.compile(texts)
    }

    /**
     * カスタムルールを EasyList 形式のテキストへ変換します。
     *
     * - ドメイン（`ads.example.com`）は `||ads.example.com^` になります。
     * - URL の一部（`/ads/banner`）はそのまま汎用ルールになります。
     * - `##` を含む行（要素非表示）や `||`・`@@`・`$` を含む行は、EasyList 形式としてそのまま使います。
     */
    private fun customRulesText(raw: String): String {
        val builder = StringBuilder()
        for (line in raw.lineSequence()) {
            val rule = line.trim()
            if (rule.isEmpty()) continue
            if (rule.contains("##")) {
                builder.append(rule).append('\n')
                continue
            }
            if (rule.startsWith("#") || rule.startsWith("!")) continue
            val hasOptions = rule.contains('$')
            if (hasOptions || rule.startsWith("||") || rule.startsWith("@@")) {
                builder.append(rule).append('\n')
            } else if (rule.contains('/')) {
                val pattern = rule.lowercase()
                // `/ads/` は正規表現と区別できないため、`*` を付けてパターンとして扱えるようにします。
                if (!hasOptions && pattern.startsWith("/") && pattern.endsWith("/")) {
                    builder.append(pattern).append('*')
                } else {
                    builder.append(pattern)
                }
                builder.append('\n')
            } else {
                val host = rule.lowercase().removePrefix("*.").removePrefix(".").removeSuffix("^")
                if (host.isNotEmpty()) builder.append("||").append(host).append("^\n")
            }
        }
        return builder.toString()
    }

    private fun hostOf(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return null
        var end = schemeEnd + 3
        while (end < url.length) {
            val c = url[end]
            if (c == '/' || c == '?' || c == '#') break
            end++
        }
        val authority = url.substring(schemeEnd + 3, end)
        val at = authority.lastIndexOf('@')
        val hostPort = authority.substring(at + 1)
        if (hostPort.isEmpty() || hostPort.startsWith("[")) return null
        return normalizeHost(hostPort.substringBefore(':'))
    }

    private fun matchesHost(host: String, candidates: Set<String>): Boolean {
        if (candidates.isEmpty() || host.isEmpty()) return false
        return domainChain(host).any { candidates.contains(it) }
    }

    /** ホスト自身と、その親ドメインを順に返すシーケンス。 */
    private fun domainChain(host: String): Sequence<String> = sequence {
        var current = host
        while (true) {
            yield(current)
            val dot = current.indexOf('.')
            if (dot == -1) break
            current = current.substring(dot + 1)
        }
    }

    private fun normalizeHost(host: String): String =
        host.lowercase().removePrefix("www.")
}
