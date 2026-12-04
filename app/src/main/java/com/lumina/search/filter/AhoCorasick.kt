package com.lumina.search.filter

/** [AhoCorasick.scan] の一致結果（パターン ID と終了位置）を格納する再利用可能なバッファ。 */
class MatchSink {
    var data = IntArray(64)
        private set
    var size = 0
        private set

    fun add(patternId: Int, endExclusive: Int) {
        if (size + 2 > data.size) data = data.copyOf(data.size * 2)
        data[size] = patternId
        data[size + 1] = endExclusive
        size += 2
    }

    fun clear() {
        size = 0
    }
}

/**
 * Aho-Corasick オートマトン。複数のリテラル文字列を 1 回の走査で同時に検索します。
 *
 * 汎用ルール（`/ads/` や `adsbygoogle` など、URL のどこにでも現れうるパターン）の
 * 事前フィルタとして使います。遷移は「ノードごとのソート済み子リスト」を 1 本の配列に詰めた
 * CSR 形式で保持し、二分探索で引きます。ルートノードだけは ASCII の直接参照テーブルです。
 */
class AhoCorasick private constructor(
    private val childStart: IntArray,
    private val childKey: CharArray,
    private val childNode: IntArray,
    private val fail: IntArray,
    private val outputs: Array<IntArray?>,
    private val outputLink: IntArray,
    private val rootNext: IntArray
) {

    /** [text] の [from] から [to] までを走査し、一致するたびに [sink] へ (パターン ID, 終了位置) を追加します。 */
    fun scan(text: String, from: Int, to: Int, sink: MatchSink) {
        var node = 0
        var i = from
        while (i < to) {
            val c = text[i]
            var next = -1
            var current = node
            while (true) {
                next = child(current, c)
                if (next >= 0 || current == 0) break
                current = fail[current]
            }
            node = if (next >= 0) next else 0
            var out = node
            while (out != 0) {
                val list = outputs[out]
                if (list != null) {
                    for (id in list) sink.add(id, i + 1)
                }
                out = outputLink[out]
            }
            i++
        }
    }

    private fun child(node: Int, c: Char): Int {
        if (node == 0) {
            val code = c.code
            return if (code < ROOT_TABLE_SIZE) rootNext[code] else -1
        }
        var low = childStart[node]
        var high = childStart[node + 1] - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val key = childKey[mid]
            if (key == c) return childNode[mid]
            if (key < c) low = mid + 1 else high = mid - 1
        }
        return -1
    }

    companion object {
        private const val ROOT_TABLE_SIZE = 128

        fun build(patterns: List<String>): AhoCorasick {
            val firstChild = IntBuffer()
            val nextSibling = IntBuffer()
            val labels = CharBuffer()
            val terminal = ArrayList<MutableList<Int>?>()
            firstChild.add(-1)
            nextSibling.add(-1)
            labels.add(' ')
            terminal.add(null)

            // 子をキー順に並べた連結リストとしてトライを作ります。
            for ((id, pattern) in patterns.withIndex()) {
                var node = 0
                for (c in pattern) {
                    var previous = -1
                    var child = firstChild.data[node]
                    while (child != -1 && labels.data[child] < c) {
                        previous = child
                        child = nextSibling.data[child]
                    }
                    if (child != -1 && labels.data[child] == c) {
                        node = child
                    } else {
                        val created = firstChild.size
                        firstChild.add(-1)
                        nextSibling.add(child)
                        labels.add(c)
                        terminal.add(null)
                        if (previous == -1) {
                            firstChild.data[node] = created
                        } else {
                            nextSibling.data[previous] = created
                        }
                        node = created
                    }
                }
                val list = terminal[node] ?: mutableListOf<Int>().also { terminal[node] = it }
                list.add(id)
            }

            // CSR 形式へ変換します。
            val nodeCount = firstChild.size
            val childStart = IntArray(nodeCount + 1)
            var edgeCount = 0
            for (node in 0 until nodeCount) {
                var child = firstChild.data[node]
                while (child != -1) {
                    edgeCount++
                    child = nextSibling.data[child]
                }
                childStart[node + 1] = edgeCount
            }
            val childKey = CharArray(edgeCount)
            val childNode = IntArray(edgeCount)
            val cursor = childStart.copyOf(nodeCount)
            for (node in 0 until nodeCount) {
                var child = firstChild.data[node]
                while (child != -1) {
                    val position = cursor[node]++
                    childKey[position] = labels.data[child]
                    childNode[position] = child
                    child = nextSibling.data[child]
                }
            }

            val fail = IntArray(nodeCount)
            val outputLink = IntArray(nodeCount)
            val queue = IntArray(nodeCount)
            var head = 0
            var tail = 0
            for (index in childStart[0] until childStart[1]) {
                val child = childNode[index]
                fail[child] = 0
                queue[tail++] = child
            }
            while (head < tail) {
                val node = queue[head++]
                val failure = fail[node]
                outputLink[node] = if (terminal[failure] != null) failure else outputLink[failure]
                for (index in childStart[node] until childStart[node + 1]) {
                    val child = childNode[index]
                    val key = childKey[index]
                    var target = -1
                    var current = failure
                    while (true) {
                        target = childOf(childStart, childKey, childNode, current, key)
                        if (target >= 0 || current == 0) break
                        current = fail[current]
                    }
                    fail[child] = if (target >= 0) target else 0
                    queue[tail++] = child
                }
            }

            val outputs = Array(nodeCount) { index -> terminal[index]?.toIntArray() }
            val rootNext = IntArray(ROOT_TABLE_SIZE) { -1 }
            for (code in 0 until ROOT_TABLE_SIZE) {
                rootNext[code] = childOf(childStart, childKey, childNode, 0, code.toChar())
            }
            return AhoCorasick(childStart, childKey, childNode, fail, outputs, outputLink, rootNext)
        }

        private fun childOf(
            childStart: IntArray,
            childKey: CharArray,
            childNode: IntArray,
            node: Int,
            c: Char
        ): Int {
            var low = childStart[node]
            var high = childStart[node + 1] - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val key = childKey[mid]
                if (key == c) return childNode[mid]
                if (key < c) low = mid + 1 else high = mid - 1
            }
            return -1
        }

        private class IntBuffer(initialCapacity: Int = 4096) {
            var data = IntArray(initialCapacity)
            var size = 0

            fun add(value: Int): Int {
                if (size == data.size) data = data.copyOf(size * 2)
                data[size] = value
                return size++
            }
        }

        private class CharBuffer(initialCapacity: Int = 4096) {
            var data = CharArray(initialCapacity)
            var size = 0

            fun add(value: Char): Int {
                if (size == data.size) data = data.copyOf(size * 2)
                data[size] = value
                return size++
            }
        }
    }
}
