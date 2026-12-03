package com.lumina.search

import org.json.JSONObject

/**
 * 広告・トラッカーの既定のブロックルールと、ページ内の広告要素を隠す CSS。
 */
object AdBlockRules {

    /** ブロックするドメイン。サブドメインも対象です。 */
    val defaultHosts: Set<String> = setOf(
        // Google 広告
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "googletagservices.com",
        "2mdn.net",
        "adservice.google.com",
        "ads.google.com",
        "imasdk.googleapis.com",
        // 広告ネットワーク
        "adnxs.com",
        "adsrvr.org",
        "advertising.com",
        "amazon-adsystem.com",
        "adform.net",
        "adroll.com",
        "criteo.com",
        "criteo.net",
        "taboola.com",
        "outbrain.com",
        "revcontent.com",
        "mgid.com",
        "zedo.com",
        "zergnet.com",
        "rubiconproject.com",
        "pubmatic.com",
        "openx.net",
        "openx.com",
        "casalemedia.com",
        "indexexchange.com",
        "sharethrough.com",
        "teads.tv",
        "3lift.com",
        "smartadserver.com",
        "adition.com",
        "appnexus.com",
        "bidswitch.net",
        "contextweb.com",
        "districtm.io",
        "emxdgt.com",
        "improvedigital.com",
        "lkqd.net",
        "loopme.me",
        "media.net",
        "mediavine.com",
        "moatads.com",
        "nend.net",
        "playwire.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "pubmine.com",
        "richaudience.com",
        "richpush.co",
        "serving-sys.com",
        "sovrn.com",
        "spotxchange.com",
        "spotx.tv",
        "themoneytizer.com",
        "tidaltv.com",
        "trafficjunky.net",
        "trafficstars.com",
        "undertone.com",
        "yieldmo.com",
        "yieldone.com",
        "adblade.com",
        "adcash.com",
        "adglare.net",
        "admaven.com",
        "admixer.net",
        "adocean.pl",
        "adskeeper.com",
        "adsterra.com",
        "adstir.com",
        "adingo.jp",
        "i-mobile.co.jp",
        "microad.jp",
        "microad.net",
        "yads.yahoo.co.jp",
        "adservice.yahoo.co.jp",
        "ads.yahoo.com",
        // トラッカー・解析
        "google-analytics.com",
        "analytics.google.com",
        "scorecardresearch.com",
        "quantserve.com",
        "chartbeat.com",
        "chartbeat.net",
        "hotjar.com",
        "mouseflow.com",
        "fullstory.com",
        "crazyegg.com",
        "statcounter.com",
        "clicky.com",
        "histats.com",
        "clarity.ms",
        "mc.yandex.ru",
        "counter.yadro.ru",
        "bat.bing.com",
        "ads-twitter.com",
        "static.ads-twitter.com",
        "analytics.tiktok.com"
    )

    /** URL に含まれていたらブロックする文字列（サイトに関係なく適用します）。 */
    val defaultPaths: List<String> = listOf(
        "/pagead/",
        "adsbygoogle",
        "/adserver/",
        "/adservice/",
        "/adview/",
        "/adframe",
        "/adjs/",
        "/ads.js",
        "/adscript",
        "/adslot",
        "/adtag",
        "/adunit",
        "/adcontent",
        "/adbanner",
        "/advert/",
        "/advertising/",
        "facebook.com/tr"
    )

    /**
     * URL パスのセグメント（`/` で区切った要素）に一致したらブロックする語。
     * `/uploads/` のような無関係なパスに一致しないよう、完全一致で照合します。
     * 汎用的なルールなので、表示中のページと同じサイトには適用しません。
     */
    val defaultSegments: Set<String> = setOf(
        "ad",
        "ads",
        "adsense",
        "adsbygoogle",
        "adserver",
        "adservice",
        "adview",
        "adframe",
        "adjs",
        "advert",
        "advertising",
        "adbanner",
        "adscript",
        "adslot",
        "sponsor",
        "sponsored",
        "popup",
        "popunder"
    )

    /** ページ内の広告要素を隠す CSS。 */
    val cosmeticCss: String = """
        .adsbygoogle, ins.adsbygoogle, [data-ad-slot], [data-ad-client],
        div[id^="div-gpt-ad"], iframe[src*="doubleclick"], iframe[src*="googlesyndication"],
        iframe[src*="amazon-adsystem"], .ad-banner, .advertisement, .ad-container, .ad-wrapper,
        .adsbox, .adslot, .ad-slot, .ad-unit, .dfp-ad,
        #tads, #bottomads, div[data-text-ad], div[aria-label="Ads"],
        .b_ad, .results--ads, .result--ad {
            display: none !important;
        }
    """.trimIndent()

    /** 広告要素を隠すスタイルをページへ注入する JavaScript。 */
    val cosmeticScript: String = """
        (function () {
            var id = 'lumina-adblock-style';
            if (document.getElementById(id)) { return; }
            var style = document.createElement('style');
            style.id = id;
            style.textContent = ${JSONObject.quote(cosmeticCss)};
            var parent = document.head || document.documentElement;
            if (parent) { parent.appendChild(style); }
        })();
    """.trimIndent()

    /**
     * カスタムルールを解析します。
     * 1 行に 1 つずつ、ドメイン（`ads.example.com`）または URL の一部（`/ads/banner`）を書きます。
     * `#` と `!` で始まる行はコメントとして無視します。
     */
    fun parseCustomRules(text: String): Pair<Set<String>, List<String>> {
        val hosts = mutableSetOf<String>()
        val paths = mutableListOf<String>()
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("!") }
            .forEach { line ->
                val rule = line.lowercase().removePrefix("||").removeSuffix("^")
                if (rule.isEmpty()) return@forEach
                if (rule.contains('/')) {
                    paths.add(rule)
                } else {
                    hosts.add(rule.removePrefix("*.").removePrefix("."))
                }
            }
        return hosts to paths
    }
}
