package com.speedpdf.reader.index

/**
 * The whole document as one flat char array, plus the structures that make search fast.
 *
 * - [text]      every page's folded text concatenated, pages separated by NUL so a match
 *               can never straddle a page boundary.
 * - [pageStart] pageStart[i] = index in [text] where page i begins; size is pageCount + 1.
 * - trigram index: maps a 3-character shingle to the sorted list of pages containing it.
 *                  Lets a query skip 95%+ of the document before any byte comparison runs.
 */
class DocIndex(
    val pageCount: Int,
    val text: CharArray,
    val pageStart: IntArray,
    val pageWidthPt: FloatArray,
    val pageHeightPt: FloatArray
) {
    private var triKeys: IntArray = IntArray(0)
    private var triPages: Array<IntArray> = emptyArray()

    val charCount: Int get() = text.size

    fun pageOf(offset: Int): Int {
        if (pageCount <= 0) return 0
        var lo = 0
        var hi = pageCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                offset < pageStart[mid] -> hi = mid - 1
                offset >= pageStart[mid + 1] -> lo = mid + 1
                else -> return mid
            }
        }
        return lo.coerceIn(0, pageCount - 1)
    }

    /** Postings for a shingle, or null when the shingle is unknown or too common to help. */
    fun postings(key: Int): IntArray? {
        var lo = 0
        var hi = triKeys.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val k = triKeys[mid]
            when {
                k < key -> lo = mid + 1
                k > key -> hi = mid - 1
                else -> return triPages[mid]
            }
        }
        return null
    }

    /** True when [key] was deliberately dropped for being present on most pages. */
    fun isCommon(key: Int): Boolean = commonKeys.binarySearch(key) >= 0
    private var commonKeys: IntArray = IntArray(0)

    fun buildTrigrams() {
        val map = HashMap<Int, IntBag>(1 shl 14)
        for (p in 0 until pageCount) {
            val s = pageStart[p]
            val e = pageStart[p + 1]
            var i = s
            val last = e - 3
            while (i <= last) {
                val k = key(text[i], text[i + 1], text[i + 2])
                val bag = map.getOrPut(k) { IntBag() }
                bag.addIfNew(p)
                i++
            }
        }

        // A shingle that appears nearly everywhere filters nothing but costs memory and
        // intersection time, so drop it and let the verifier handle those queries.
        val cutoff = (pageCount * 0.6).toInt().coerceAtLeast(8)
        val kept = ArrayList<Pair<Int, IntArray>>(map.size)
        val common = ArrayList<Int>()
        for ((k, bag) in map) {
            if (bag.size > cutoff) common.add(k) else kept.add(k to bag.toArray())
        }
        kept.sortBy { it.first }
        triKeys = IntArray(kept.size) { kept[it].first }
        triPages = Array(kept.size) { kept[it].second }
        commonKeys = common.toIntArray().also { it.sort() }
    }

    companion object {
        /**
         * Packs three chars into one int. Collisions are harmless: they can only widen the
         * candidate set, never hide a real match, and verification prunes the extras.
         */
        fun key(a: Char, b: Char, c: Char): Int =
            a.code * 1_000_003 + b.code * 10_007 + c.code
    }

    private class IntBag {
        var data = IntArray(8)
        var size = 0
        fun addIfNew(v: Int) {
            if (size > 0 && data[size - 1] == v) return
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
        fun toArray(): IntArray = data.copyOf(size)
    }
}
