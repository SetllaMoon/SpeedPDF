package com.speedpdf.reader.search

import com.speedpdf.reader.index.DocIndex
import com.speedpdf.reader.index.TextFold

class Hits(
    val query: String,
    val offsets: IntArray,
    val truncated: Boolean,
    val scannedChars: Int,
    val micros: Long
) {
    val size: Int get() = offsets.size

    companion object {
        val EMPTY = Hits("", IntArray(0), false, 0, 0)
    }
}

/**
 * Three tiers, cheapest first:
 *
 *  1. Incremental narrowing. While you type, every keystroke extends the query, so the new
 *     hit set is a subset of the previous one. Re-verifying ~200 known offsets costs
 *     microseconds regardless of how big the document is.
 *  2. Trigram prefilter. A cold query is broken into 3-char shingles; the rarest ones are
 *     intersected to get candidate pages. If any shingle is missing from the document we
 *     return zero hits without touching the text at all.
 *  3. Boyer-Moore-Horspool over the candidate ranges, which skips ahead by up to the query
 *     length per step instead of comparing every character.
 */
class SearchEngine(private val index: DocIndex) {

    fun search(
        rawQuery: String,
        wholeWord: Boolean = false,
        previous: Hits? = null,
        ensureActive: () -> Unit = {}
    ): Hits {
        val t0 = System.nanoTime()
        val q = TextFold.foldQuery(rawQuery)
        if (q.isEmpty()) return Hits.EMPTY

        val pattern = q.toCharArray()
        val text = index.text

        // ---- Tier 1: narrow the previous result set -------------------------------
        if (previous != null && !previous.truncated &&
            previous.query.length >= 2 && q.length > previous.query.length &&
            q.startsWith(previous.query)
        ) {
            val out = IntBag(previous.size)
            for (off in previous.offsets) {
                if (matchesAt(text, off, pattern) && (!wholeWord || isWholeWord(text, off, pattern.size))) {
                    out.add(off)
                }
            }
            return Hits(q, out.toArray(), false, previous.size * pattern.size, us(t0))
        }

        // ---- Tier 2: trigram prefilter --------------------------------------------
        var candidates: IntArray? = null
        if (pattern.size >= 3) {
            val lists = ArrayList<IntArray>(4)
            for (i in 0..pattern.size - 3) {
                val k = DocIndex.key(pattern[i], pattern[i + 1], pattern[i + 2])
                val p = index.postings(k)
                if (p == null) {
                    // Unknown shingle: either absent from the document (no match possible)
                    // or too common to be worth indexing (no filtering value).
                    if (!index.isCommon(k)) return Hits(q, IntArray(0), false, 0, us(t0))
                } else {
                    lists.add(p)
                }
            }
            if (lists.isNotEmpty()) {
                lists.sortBy { it.size }
                var acc = lists[0]
                var used = 1
                while (used < lists.size && used < 3 && acc.size > 1) {
                    acc = intersect(acc, lists[used]); used++
                }
                candidates = acc
            }
        }

        // ---- Tier 3: verify ---------------------------------------------------------
        val skip = horspoolTable(pattern)
        val out = IntBag(256)
        var scanned = 0
        var truncated = false

        if (candidates != null) {
            for (page in candidates) {
                ensureActive()
                val from = index.pageStart[page]
                val to = index.pageStart[page + 1]
                scanned += to - from
                if (!scanRange(text, from, to, pattern, skip, wholeWord, out, ensureActive)) {
                    truncated = true; break
                }
            }
        } else {
            scanned = text.size
            if (!scanRange(text, 0, text.size, pattern, skip, wholeWord, out, ensureActive)) {
                truncated = true
            }
        }

        val offsets = out.toArray()
        offsets.sort()
        return Hits(q, offsets, truncated, scanned, us(t0))
    }

    // -------------------------------------------------------------------------------

    private fun scanRange(
        text: CharArray, from: Int, to: Int,
        pattern: CharArray, skip: IntArray,
        wholeWord: Boolean, out: IntBag, ensureActive: () -> Unit
    ): Boolean {
        val m = pattern.size
        val lastChar = pattern[m - 1]
        var i = from
        val limit = to - m
        var guard = 0
        while (i <= limit) {
            if ((++guard and 0x1FFF) == 0) ensureActive()
            val windowEnd = text[i + m - 1]
            if (windowEnd == lastChar) {
                var j = m - 2
                while (j >= 0 && text[i + j] == pattern[j]) j--
                if (j < 0) {
                    if (!wholeWord || isWholeWord(text, i, m)) {
                        out.add(i)
                        if (out.size >= MAX_HITS) return false
                    }
                    // Step by one so overlapping occurrences are never skipped. That keeps
                    // the hit set exactly "every offset where the query occurs", which is
                    // what makes incremental narrowing correct.
                    i++
                    continue
                }
            }
            i += skip[windowEnd.code and 0xFF]
        }
        return true
    }

    private fun horspoolTable(pattern: CharArray): IntArray {
        val m = pattern.size
        val skip = IntArray(256) { m }
        for (j in 0 until m - 1) skip[pattern[j].code and 0xFF] = m - 1 - j
        return skip
    }

    private fun matchesAt(text: CharArray, off: Int, pattern: CharArray): Boolean {
        if (off < 0 || off + pattern.size > text.size) return false
        for (j in pattern.indices) if (text[off + j] != pattern[j]) return false
        return true
    }

    private fun isWholeWord(text: CharArray, off: Int, len: Int): Boolean {
        val before = if (off == 0) ' ' else text[off - 1]
        val after = if (off + len >= text.size) ' ' else text[off + len]
        return !before.isLetterOrDigit() && !after.isLetterOrDigit()
    }

    private fun intersect(a: IntArray, b: IntArray): IntArray {
        val out = IntArray(minOf(a.size, b.size))
        var i = 0; var j = 0; var n = 0
        while (i < a.size && j < b.size) {
            val x = a[i]; val y = b[j]
            when {
                x < y -> i++
                x > y -> j++
                else -> { out[n++] = x; i++; j++ }
            }
        }
        return out.copyOf(n)
    }

    private fun us(t0: Long) = (System.nanoTime() - t0) / 1000

    private class IntBag(cap: Int) {
        var data = IntArray(cap.coerceAtLeast(16))
        var size = 0
        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
        fun toArray(): IntArray = data.copyOf(size)
    }

    companion object {
        const val MAX_HITS = 20_000
    }
}
