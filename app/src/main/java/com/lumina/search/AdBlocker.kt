package com.lumina.search

import android.net.Uri
import java.util.concurrent.atomic.AtomicInteger

/**
 * WebView のリクエストを判定し、広告・トラッカーをブロックします。
 *
 * shouldInterceptRequest はバックグラウンドスレッドから呼ばれるため、ルールは不変のコレクションとして
 * 差し替え、ブロック数は AtomicInteger で数えます。
 */
class AdBlocker {

    private data class Rules(
        val hosts: Set<String>,
        val paths: List<String>,
        val segments: Set<String>,
        val allowedHosts: Set<String>
    )

    @Volatile
    private var rules = Rules(emptySet(), emptyList(), emptySet(), emptySet())

    private val blockedCount = AtomicInteger(0)

    fun updateRules(
        hosts: Set<String>,
        paths: List<String>,
        segments: Set<String>,
        allowedHosts: Set<String>
    ) {
        rules = Rules(
            hosts = hosts.map { normalizeHost(it) }.toSet(),
            paths = paths.map { it.lowercase() }.distinct(),
            segments = segments.map { it.lowercase() }.toSet(),
            allowedHosts = allowedHosts.map { normalizeHost(it) }.toSet()
        )
    }

    fun resetBlockedCount() {
        blockedCount.set(0)
    }

    fun blockedCount(): Int = blockedCount.get()

    fun isHostAllowed(host: String): Boolean =
        matchesHost(normalizeHost(host), rules.allowedHosts)

    /** [host] を許可している、許可リスト内のエントリを返します。 */
    fun allowedEntriesFor(host: String): Set<String> =
        domainChain(normalizeHost(host)).filter { rules.allowedHosts.contains(it) }.toSet()

    /**
     * [url] へのリクエストをブロックすべきかを返します。
     *
     * @param isMainFrame ページ本体の読み込みなら true（ページ本体はブロックしません）
     * @param pageHost 現在表示しているページのホスト
     */
    fun shouldBlock(url: String, isMainFrame: Boolean, pageHost: String?): Boolean {
        if (isMainFrame) return false
        val uri = try {
            Uri.parse(url)
        } catch (e: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = normalizeHost(uri.host ?: return false)

        val current = rules
        if (matchesHost(host, current.allowedHosts)) return false

        val page = pageHost?.let { normalizeHost(it) }
        val sameSite = page != null && isSameSite(host, page)
        val lowerUrl = url.lowercase()
        val blocked = when {
            // ページと同じサイトへのリクエストにはホスト単位のルールを適用しません。
            // (ads.google.com のような共有ドメインのサイト自体を壊さないため)
            !sameSite && matchesHost(host, current.hosts) -> true
            current.paths.any { lowerUrl.contains(it) } -> true
            // `/uploads/` のような無関係なパスに一致しないよう、セグメント単位で照合します。
            // 汎用的なルールなので、同じサイトには適用しません。
            !sameSite && pathSegments(uri).any { current.segments.contains(it) } -> true
            else -> false
        }
        if (blocked) {
            blockedCount.incrementAndGet()
        }
        return blocked
    }

    private fun pathSegments(uri: Uri): List<String> =
        uri.path?.lowercase()?.split('/')?.filter { it.isNotEmpty() } ?: emptyList()

    private fun isSameSite(host: String, pageHost: String): Boolean =
        host == pageHost || host.endsWith(".$pageHost") || pageHost.endsWith(".$host")

    private fun matchesHost(host: String, candidates: Set<String>): Boolean {
        if (candidates.isEmpty()) return false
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
