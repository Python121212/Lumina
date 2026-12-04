package com.lumina.search.filter

/**
 * 広告ブロックのルールが対象とするリソース種別（ビットマスク）。
 *
 * WebView からは正確な種別が分からないため、判定できない場合は [UNKNOWN] を使います。
 * 種別を指定したルールは、種別が [UNKNOWN] のリクエストには適用しません（誤ブロックを防ぐため）。
 */
object ResourceTypes {
    const val UNKNOWN = 0
    const val SCRIPT = 1
    const val IMAGE = 1 shl 1
    const val STYLESHEET = 1 shl 2
    const val XMLHTTPREQUEST = 1 shl 3
    const val SUBDOCUMENT = 1 shl 4
    const val MEDIA = 1 shl 5
    const val FONT = 1 shl 6
    const val PING = 1 shl 7
    const val OTHER = 1 shl 8
    const val OBJECT = 1 shl 9
    const val WEBSOCKET = 1 shl 10
    const val ALL = (1 shl 11) - 1

    /**
     * WebView から渡されたヘッダーと URL から、リソース種別を推測します。
     *
     * 1. `Sec-Fetch-Dest` があれば最も正確な種別として使います。
     * 2. `Accept` ヘッダーで判別できるもの（画像・CSS・フォント・メディア・HTML・JSON/XML）を判定します。
     * 3. どちらでも分からない場合は URL の拡張子から推測します。
     * 最後まで分からない場合は [UNKNOWN] を返します（種別を指定したルールは適用されません）。
     */
    fun guess(url: String, headers: Map<String, String>?): Int {
        if (headers != null) {
            for ((key, value) in headers) {
                if (key.equals("Sec-Fetch-Dest", ignoreCase = true)) {
                    val type = fromFetchDest(value)
                    if (type != UNKNOWN) return type
                }
            }
            for ((key, value) in headers) {
                if (key.equals("Accept", ignoreCase = true)) {
                    val type = fromAccept(value)
                    if (type != UNKNOWN) return type
                }
            }
        }
        return fromExtension(url)
    }

    private fun fromFetchDest(dest: String): Int = when (dest.trim().lowercase()) {
        "document", "iframe", "frame", "fencedframe" -> SUBDOCUMENT
        "script", "audioworklet", "paintworklet" -> SCRIPT
        "style" -> STYLESHEET
        "image" -> IMAGE
        "font" -> FONT
        "audio", "video", "track" -> MEDIA
        "empty" -> XMLHTTPREQUEST
        "object", "embed" -> OBJECT
        "worker", "sharedworker", "serviceworker" -> OTHER
        "ping", "report" -> PING
        "websocket" -> WEBSOCKET
        else -> UNKNOWN
    }

    private fun fromAccept(accept: String): Int {
        val value = accept.lowercase()
        return when {
            value.startsWith("image/") -> IMAGE
            value.contains("text/css") -> STYLESHEET
            value.contains("font/") -> FONT
            value.startsWith("video/") || value.startsWith("audio/") -> MEDIA
            value.contains("text/html") -> SUBDOCUMENT
            value.contains("application/json") || value.contains("/xml") -> XMLHTTPREQUEST
            else -> UNKNOWN
        }
    }

    private fun fromExtension(url: String): Int {
        val end = url.indexOf('?').let { if (it < 0) url.length else it }
            .let { val hash = url.indexOf('#'); if (hash in 0 until it) hash else it }
        val path = url.substring(0, end).lowercase()
        return when {
            path.endsWith(".js") || path.endsWith(".mjs") -> SCRIPT
            path.endsWith(".css") -> STYLESHEET
            path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
                path.endsWith(".gif") || path.endsWith(".webp") || path.endsWith(".svg") ||
                path.endsWith(".ico") || path.endsWith(".bmp") || path.endsWith(".avif") ||
                path.endsWith(".apng") -> IMAGE
            path.endsWith(".woff") || path.endsWith(".woff2") || path.endsWith(".ttf") ||
                path.endsWith(".otf") || path.endsWith(".eot") -> FONT
            path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".ogg") ||
                path.endsWith(".mp3") || path.endsWith(".m4a") || path.endsWith(".wav") ||
                path.endsWith(".m3u8") -> MEDIA
            path.endsWith(".html") || path.endsWith(".htm") || path.endsWith(".xhtml") -> SUBDOCUMENT
            path.endsWith(".json") || path.endsWith(".xml") -> XMLHTTPREQUEST
            else -> UNKNOWN
        }
    }
}
