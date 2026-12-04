package com.lumina.search

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.lumina.search.filter.FilterCatalog
import com.lumina.search.filter.FilterListInfo
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * フィルタリストの取得とキャッシュ。
 *
 * - 取得したリストはアプリの内部ストレージ（`files/filters/`）へ保存します。
 * - `ETag` / `Last-Modified` を保存し、変更がない場合は 304 で通信を省きます。
 * - 取得した直後に [FilterCatalog.looksLikeFilterList] で内容を確認してから差し替えます。
 *
 * ネットワークを使うため、バックグラウンドスレッドから呼び出してください。
 */
class FilterListUpdater(
    context: Context,
    private val lists: List<FilterListInfo> = FilterCatalog.LISTS
) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val directory = File(appContext.filesDir, DIRECTORY)

    /** フィルタリスト 1 件の状態。 */
    class ListStatus(
        val info: FilterListInfo,
        val installed: Boolean,
        val bytes: Long,
        val updatedAt: Long
    )

    /** 更新の結果。 */
    class UpdateResult(val updated: Int, val unchanged: Int, val failed: Int)

    fun statuses(): List<ListStatus> = lists.map { info ->
        val file = fileOf(info)
        val exists = file.exists()
        ListStatus(info, exists, if (exists) file.length() else 0L, prefs.getLong(KEY_UPDATED + info.id, 0L))
    }

    /** 1 件でも保存済みのリストがあるかを返します。 */
    fun hasLists(): Boolean = lists.any { fileOf(it).exists() }

    /** 前回の取得から十分な時間が経っているかを返します。 */
    fun isStale(): Boolean {
        if (!hasLists()) return true
        val last = prefs.getLong(KEY_LAST_ATTEMPT, 0L)
        return System.currentTimeMillis() - last >= UPDATE_INTERVAL_MS
    }

    /** 保存済みのリストのテキストを返します（未取得のものは含みません）。 */
    fun cachedTexts(): List<String> = lists.mapNotNull { info ->
        val file = fileOf(info)
        if (!file.exists()) {
            null
        } else {
            try {
                file.readText()
            } catch (e: IOException) {
                null
            }
        }
    }

    /**
     * すべてのリストを取得します。
     *
     * @param unmeteredOnly true なら Wi-Fi など通信量の制限がない接続のときだけ取得します。
     */
    fun update(unmeteredOnly: Boolean): UpdateResult {
        prefs.edit().putLong(KEY_LAST_ATTEMPT, System.currentTimeMillis()).apply()
        if (!isOnline(unmeteredOnly)) return UpdateResult(0, 0, lists.size)
        var updated = 0
        var unchanged = 0
        var failed = 0
        for (info in lists) {
            when (download(info)) {
                DOWNLOADED -> updated++
                NOT_MODIFIED -> unchanged++
                else -> failed++
            }
        }
        return UpdateResult(updated, unchanged, failed)
    }

    private fun isOnline(unmeteredOnly: Boolean): Boolean {
        val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        return !unmeteredOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun download(info: FilterListInfo): Int {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(info.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "text/plain")
                setRequestProperty("Accept-Encoding", "gzip")
                prefs.getString(KEY_ETAG + info.id, null)?.let { setRequestProperty("If-None-Match", it) }
                prefs.getString(KEY_MODIFIED + info.id, null)?.let {
                    setRequestProperty("If-Modified-Since", it)
                }
            }
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) return NOT_MODIFIED
            if (code != HttpURLConnection.HTTP_OK) return FAILED

            if (!directory.exists()) directory.mkdirs()
            val temp = File(directory, info.id + ".tmp")
            val bytes = decoded(connection.inputStream).use { source ->
                FileOutputStream(temp).use { target -> copyLimited(source, target) }
            }
            if (bytes < 0 || !FilterCatalog.looksLikeFilterList(temp.readText())) {
                temp.delete()
                return FAILED
            }
            val target = fileOf(info)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            prefs.edit()
                .putString(KEY_ETAG + info.id, connection.getHeaderField("ETag"))
                .putString(KEY_MODIFIED + info.id, connection.getHeaderField("Last-Modified"))
                .putLong(KEY_UPDATED + info.id, System.currentTimeMillis())
                .apply()
            return DOWNLOADED
        } catch (e: Exception) {
            return FAILED
        } finally {
            connection?.disconnect()
        }
    }

    /** gzip 圧縮されたレスポンスを、形式を確かめてから展開します。 */
    private fun decoded(input: InputStream): InputStream {
        val buffered = BufferedInputStream(input)
        buffered.mark(2)
        val first = buffered.read()
        val second = buffered.read()
        buffered.reset()
        return if (first == 0x1f && second == 0x8b) GZIPInputStream(buffered) else buffered
    }

    /** [MAX_BYTES] を超える場合は -1 を返します。 */
    private fun copyLimited(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_BYTES) return -1
            output.write(buffer, 0, read)
        }
        return total
    }

    private fun fileOf(info: FilterListInfo): File = File(directory, info.id + ".txt")

    private companion object {
        const val PREFS_NAME = "lumina_filter_lists"
        const val DIRECTORY = "filters"
        const val KEY_ETAG = "etag_"
        const val KEY_MODIFIED = "modified_"
        const val KEY_UPDATED = "updated_"
        const val KEY_LAST_ATTEMPT = "last_attempt"
        const val UPDATE_INTERVAL_MS = 24L * 60 * 60 * 1000
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_BYTES = 16L * 1024 * 1024
        const val BUFFER_SIZE = 16 * 1024
        const val USER_AGENT = "LuminaSearch/1.2.0 (Android; filter list updater)"
        const val DOWNLOADED = 1
        const val NOT_MODIFIED = 2
        const val FAILED = 3
    }
}
