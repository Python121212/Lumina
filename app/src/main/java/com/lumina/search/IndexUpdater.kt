package com.lumina.search

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.lumina.search.index.SearchIndex
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * 検索インデックスの取得と保存。
 *
 * インデックスは GitHub Actions のクローラー（`search-engine/crawler.py`）が作成し、
 * Releases の `search-index` タグへ公開しています。アプリはそのファイルをダウンロードし、
 * 端末内で [SearchIndex] を使って検索します。
 *
 * ネットワークを使うため、バックグラウンドスレッドから呼び出してください。
 */
class IndexUpdater(context: Context, private val baseUrl: String = BASE_URL) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val directory = File(appContext.filesDir, DIRECTORY)

    /** インストール済みのインデックスの状態。 */
    class State(val installed: Boolean, val documents: Int, val generated: String, val bytes: Long)

    /** 更新の結果。 */
    class Result(val updated: Boolean, val failed: Boolean, val documents: Int)

    fun state(): State {
        val file = indexFile()
        return State(
            installed = file.isFile,
            documents = prefs.getInt(KEY_DOCUMENTS, 0),
            generated = prefs.getString(KEY_GENERATED, "").orEmpty(),
            bytes = if (file.isFile) file.length() else 0L
        )
    }

    /** 保存済みのインデックスを開きます（未インストールなら null）。 */
    fun open(): SearchIndex? = SearchIndex.open(indexFile())

    /** 通信量の制限がない接続（Wi-Fi など）かを返します。 */
    fun isUnmetered(): Boolean {
        val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /**
     * 公開されているインデックスを取得します。
     * メタ情報が同じなら何もしません（[Result.updated] が false）。
     */
    fun update(): Result {
        val manifest = fetchManifest() ?: return Result(updated = false, failed = true, documents = state().documents)
        val generated = manifest.optString("generated")
        val documents = manifest.optInt("documents", 0)
        if (generated.isEmpty() || generated == prefs.getString(KEY_GENERATED, "")) {
            return Result(updated = false, failed = false, documents = state().documents)
        }
        if (!download(manifest)) {
            return Result(updated = false, failed = true, documents = state().documents)
        }
        prefs.edit()
            .putString(KEY_GENERATED, generated)
            .putInt(KEY_DOCUMENTS, documents)
            .apply()
        return Result(updated = true, failed = false, documents = documents)
    }

    private fun fetchManifest(): JSONObject? {
        var connection: HttpURLConnection? = null
        return try {
            connection = open(baseUrl + MANIFEST_NAME)
            prefs.getString(KEY_ETAG, null)?.let { connection.setRequestProperty("If-None-Match", it) }
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) return null
            val text = decoded(connection.inputStream).bufferedReader().use { it.readText() }
            connection.getHeaderField("ETag")?.let { etag ->
                prefs.edit().putString(KEY_ETAG, etag).apply()
            }
            JSONObject(text)
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    private fun download(manifest: JSONObject): Boolean {
        var connection: HttpURLConnection? = null
        val temp = File(directory, "lumina-index.tmp")
        try {
            connection = open(baseUrl + manifest.optString("file", "lumina-index.bin.gz"))
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return false
            if (!directory.exists()) directory.mkdirs()
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            decoded(connection.inputStream).use { source ->
                FileOutputStream(temp).use { target ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_BYTES) return false
                        digest.update(buffer, 0, read)
                        target.write(buffer, 0, read)
                    }
                }
            }
            val expected = manifest.optString("sha256")
            if (expected.isEmpty() || !toHex(digest.digest()).equals(expected, ignoreCase = true)) {
                return false
            }
            val target = indexFile()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            return true
        } catch (e: Exception) {
            return false
        } finally {
            connection?.disconnect()
            if (temp.exists()) temp.delete()
        }
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = CONNECT_TIMEOUT_MS
        readTimeout = READ_TIMEOUT_MS
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", USER_AGENT)
        setRequestProperty("Accept-Encoding", "gzip")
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

    private fun indexFile(): File = File(directory, "lumina-index.bin")

    private fun toHex(bytes: ByteArray): String {
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            builder.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return builder.toString()
    }

    companion object {
        /** インデックスを公開している Releases の URL。 */
        const val BASE_URL = "https://github.com/Python121212/Lumina/releases/download/search-index/"
        private const val MANIFEST_NAME = "lumina-index.json"
        private const val PREFS_NAME = "lumina_search_index"
        private const val DIRECTORY = "search"
        private const val KEY_ETAG = "manifest_etag"
        private const val KEY_GENERATED = "generated"
        private const val KEY_DOCUMENTS = "documents"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val MAX_BYTES = 200L * 1024 * 1024
        private const val BUFFER_SIZE = 32 * 1024
        private const val USER_AGENT = "LuminaSearch/1.2.0 (Android; search index updater)"
        private val HEX = "0123456789abcdef".toCharArray()
    }
}
