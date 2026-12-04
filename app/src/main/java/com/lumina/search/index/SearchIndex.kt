package com.lumina.search.index

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.ln
import kotlin.math.sqrt

/** 検索結果 1 件。 */
class SearchResult(
    val title: String,
    val url: String,
    val snippet: String,
    val score: Float
)

/**
 * 端末内に保存したインデックスを検索します（`search-engine/crawler.py` が書き出す形式）。
 *
 * ファイルをメモリマップして読み込むため、起動時に全体をメモリへ載せる必要がありません。
 * 語は FNV-1a ハッシュ表で探し、当たったpostingだけを読むので、検索は数ミリ秒で終わります。
 * スコアリングは BM25 に、照会語の一致率（多く一致するほど有利）を掛けています。
 */
class SearchIndex private constructor(private val buffer: ByteBuffer) {

    val documentCount: Int
    val termCount: Int
    private val tableSize: Int
    private val docDirOffset: Int
    private val docLenOffset: Int
    private val docDataOffset: Int
    private val tableOffset: Int
    private val postingsOffset: Int
    private val averageLength: Float

    private val lock = Any()

    // 検索ごとに使い回す作業領域（割り当てを避けるため、足りなければ広げます）。
    private var scores = FloatArray(0)
    private var matched = IntArray(0)
    private var touched = IntArray(0)
    private var postingOffsets = IntArray(0)
    private var postingSizes = IntArray(0)
    private var postingDfs = IntArray(0)
    private var bestIds = IntArray(0)
    private var bestScores = FloatArray(0)

    /** 文書ごとの長さの正規化項（`K1 * (1 - B + B * 長さ / 平均長)`）。 */
    private val norms: FloatArray

    init {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        documentCount = buffer.getInt(12)
        termCount = buffer.getInt(16)
        tableSize = buffer.getInt(20)
        docDirOffset = buffer.getInt(24)
        docLenOffset = buffer.getInt(28)
        docDataOffset = buffer.getInt(32)
        tableOffset = buffer.getInt(36)
        postingsOffset = buffer.getInt(40)
        averageLength = (buffer.getInt(44) / 100f).coerceAtLeast(1f)
        val computed = FloatArray(documentCount.coerceAtLeast(0))
        for (docId in computed.indices) {
            val length = buffer.getShort(docLenOffset + docId * 2).toInt() and 0xffff
            computed[docId] = K1 * (1f - B + B * length / averageLength)
        }
        norms = computed
    }

    /**
     * [query] を検索し、スコアの高い順に最大 [limit] 件返します。
     * 検索は 1 つのスレッドから呼び出してください（内部で作業領域を共有します）。
     */
    fun search(query: String, limit: Int = DEFAULT_LIMIT): List<SearchResult> {
        if (documentCount == 0 || limit <= 0) return emptyList()
        val terms = Tokenizer.tokens(query)
        if (terms.isEmpty()) return emptyList()

        synchronized(lock) {
            if (scores.size < documentCount) {
                scores = FloatArray(documentCount)
                matched = IntArray(documentCount)
                touched = IntArray(documentCount)
            }
            if (postingOffsets.size < terms.size) {
                postingOffsets = IntArray(terms.size)
                postingSizes = IntArray(terms.size)
                postingDfs = IntArray(terms.size)
            }
            if (bestIds.size < limit) {
                bestIds = IntArray(limit)
                bestScores = FloatArray(limit)
            }
            val scores = this.scores
            val matched = this.matched
            val touched = this.touched
            val norms = this.norms
            val offsets = this.postingOffsets
            val sizes = this.postingSizes
            val dfs = this.postingDfs
            val best = this.bestIds
            val bestScores = this.bestScores
            var touchedSize = 0

            // 照会語を重複なくハッシュ表から探します。
            var postingCount = 0
            for (index in terms.indices) {
                val term = terms[index]
                var duplicate = false
                for (previous in 0 until index) {
                    if (terms[previous] == term) {
                        duplicate = true
                        break
                    }
                }
                if (duplicate) continue
                val slot = slotOf(term)
                if (slot < 0) continue
                offsets[postingCount] = buffer.getInt(slot + 8)
                sizes[postingCount] = buffer.getInt(slot + 12)
                dfs[postingCount] = buffer.getInt(slot + 16)
                postingCount++
            }
            if (postingCount == 0) return emptyList()

            for (index in 0 until postingCount) {
                val df = dfs[index]
                val idf = ln(1.0 + (documentCount - df + 0.5) / (df + 0.5)).toFloat()
                var pos = postingsOffset + offsets[index]
                val end = pos + sizes[index]
                var docId = 0
                while (pos < end) {
                    var byte = buffer.get(pos++).toInt() and 0xff
                    var value = byte and 0x7f
                    if (byte >= 0x80) {
                        var shift = 7
                        while (true) {
                            byte = buffer.get(pos++).toInt() and 0xff
                            value = value or ((byte and 0x7f) shl shift)
                            if (byte < 0x80) break
                            shift += 7
                        }
                    }
                    docId += value
                    byte = buffer.get(pos++).toInt() and 0xff
                    var frequency = byte and 0x7f
                    if (byte >= 0x80) {
                        var shift = 7
                        while (true) {
                            byte = buffer.get(pos++).toInt() and 0xff
                            frequency = frequency or ((byte and 0x7f) shl shift)
                            if (byte < 0x80) break
                            shift += 7
                        }
                    }
                    if (docId < 0 || docId >= documentCount) break
                    val tf = frequency.toFloat()
                    val score = idf * (tf * (K1 + 1f)) / (tf + norms[docId])
                    if (matched[docId] == 0) touched[touchedSize++] = docId
                    matched[docId]++
                    scores[docId] += score
                }
            }

            // スコアの高い順に limit 件だけ残します（挿入ソート）。
            var bestSize = 0
            val total = postingCount.toFloat()
            for (i in 0 until touchedSize) {
                val docId = touched[i]
                val coordination = matched[docId] / total
                val score = scores[docId] * coordination * sqrt(coordination)
                scores[docId] = 0f
                matched[docId] = 0
                if (bestSize == limit && score <= bestScores[bestSize - 1]) continue
                var insert = minOf(bestSize, limit - 1)
                while (insert > 0 && bestScores[insert - 1] < score) {
                    bestScores[insert] = bestScores[insert - 1]
                    best[insert] = best[insert - 1]
                    insert--
                }
                bestScores[insert] = score
                best[insert] = docId
                if (bestSize < limit) bestSize++
            }

            val results = ArrayList<SearchResult>(bestSize)
            for (i in 0 until bestSize) {
                val document = try {
                    document(best[i])
                } catch (e: RuntimeException) {
                    null
                } ?: continue
                val snippet = excerpt(document.snippet, terms)
                results.add(SearchResult(document.title, document.url, snippet, bestScores[i]))
            }
            return results
        }
    }

    /** 文書 ID からタイトル・URL・説明・スニペットを読み出します。 */
    fun document(docId: Int): IndexDocument? {
        if (docId < 0 || docId >= documentCount) return null
        val start = docDataOffset + buffer.getInt(docDirOffset + docId * 4)
        val cursor = Cursor(start)
        val title = cursor.string(buffer)
        val description = cursor.string(buffer)
        val url = cursor.string(buffer)
        val snippet = cursor.string(buffer)
        return IndexDocument(title, url, if (description.isNotEmpty()) description else snippet)
    }

    /** 照会語が現れる位置を中心にスニペットを切り出します。 */
    private fun excerpt(text: String, terms: List<String>): String {
        if (text.isEmpty()) return text
        var index = -1
        for (term in terms) {
            val found = text.indexOf(term, ignoreCase = true)
            if (found >= 0 && (index < 0 || found < index)) index = found
        }
        if (index <= EXCERPT_LEAD) return text
        return "…" + text.substring(index - EXCERPT_LEAD)
    }

    /** [term] を含むハッシュ表の枠の位置を返します（見つからない場合は -1）。 */
    private fun slotOf(term: String): Int {
        if (tableSize <= 0) return -1
        val hash = Tokenizer.hash(term)
        val mask = tableSize - 1
        var slot = (hash and mask.toLong()).toInt()
        for (attempt in 0 until tableSize) {
            val base = tableOffset + slot * SLOT_SIZE
            if (buffer.getInt(base + 16) == 0) return -1
            if (buffer.getLong(base) == hash) return base
            slot = (slot + 1) and mask
        }
        return -1
    }

    private class Cursor(var pos: Int) {
        fun varint(buffer: ByteBuffer): Int {
            var value = 0
            var shift = 0
            while (true) {
                val byte = buffer.get(pos++).toInt() and 0xff
                value = value or ((byte and 0x7f) shl shift)
                if (byte < 0x80) return value
                shift += 7
                if (shift > 28) return value
            }
        }

        fun string(buffer: ByteBuffer): String {
            val length = varint(buffer)
            if (length <= 0) return ""
            if (length > buffer.limit() - pos) throw IllegalArgumentException("truncated index")
            val bytes = ByteArray(length)
            val view = buffer.duplicate()
            view.position(pos)
            view.get(bytes)
            pos += length
            return String(bytes, Charsets.UTF_8)
        }
    }

    companion object {
        const val DEFAULT_LIMIT = 20
        private const val HEADER_SIZE = 48
        private const val SLOT_SIZE = 20
        private const val K1 = 1.2f
        private const val B = 0.75f
        private const val EXCERPT_LEAD = 30

        /** インデックスファイルを開きます。形式が合わない場合は null を返します。 */
        fun open(file: File): SearchIndex? {
            if (!file.isFile) return null
            return try {
                val channel = RandomAccessFile(file, "r").channel
                val mapped = channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
                open(mapped)
            } catch (e: Exception) {
                null
            }
        }

        /** 読み取り専用のバッファからインデックスを開きます。 */
        fun open(buffer: ByteBuffer): SearchIndex? {
            if (buffer.limit() < HEADER_SIZE) return null
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(8)
            for (i in 0 until 8) magic[i] = buffer.get(i)
            if (!magic.contentEquals(MAGIC)) return null
            if (buffer.getInt(8) != VERSION) return null
            val index = SearchIndex(buffer)
            val limit = buffer.limit()
            val docs = index.documentCount.toLong()
            val slots = index.tableSize.toLong()
            if (index.documentCount < 0 || index.tableSize <= 0 ||
                index.docDirOffset < HEADER_SIZE || index.docLenOffset < index.docDirOffset ||
                index.docDataOffset < index.docLenOffset || index.tableOffset < index.docDataOffset ||
                index.postingsOffset < index.tableOffset ||
                index.docDirOffset + (docs + 1) * 4 > limit ||
                index.docLenOffset + docs * 2 > limit ||
                index.tableOffset + slots * SLOT_SIZE > limit ||
                index.postingsOffset > limit
            ) {
                return null
            }
            return index
        }

        private val MAGIC = byteArrayOf(
            'L'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(), 'I'.code.toByte(),
            'D'.code.toByte(), 'X'.code.toByte(), '1'.code.toByte(), 0
        )
        private const val VERSION = 1
    }
}

/** インデックス内の文書。 */
class IndexDocument(val title: String, val url: String, val snippet: String)
