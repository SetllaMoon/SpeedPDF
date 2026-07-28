package com.speedpdf.reader.ui

import android.graphics.RectF
import com.speedpdf.reader.index.DocIndex
import com.speedpdf.reader.index.Indexer
import kotlin.math.abs

class PageHighlights(val rects: List<RectF>, val activeFrom: Int, val activeCount: Int) {
    companion object {
        val NONE = PageHighlights(emptyList(), -1, 0)
    }
}

/**
 * Turns global match offsets into rectangles in normalised page space (0..1), merging the
 * per-glyph boxes of a match into one box per line so a hit reads as a single highlight.
 */
class Highlighter(
    private val index: DocIndex,
    private val indexer: Indexer
) {

    suspend fun forPage(
        page: Int,
        hits: IntArray,
        queryLength: Int,
        activeOffset: Int
    ): PageHighlights {
        if (hits.isEmpty() || queryLength <= 0) return PageHighlights.NONE

        val start = index.pageStart[page]
        val end = index.pageStart[page + 1]
        var i = lowerBound(hits, start)
        if (i >= hits.size || hits[i] >= end) return PageHighlights.NONE

        val boxes = indexer.boxes(page)
        val glyphs = boxes.size / 4
        if (glyphs == 0) return PageHighlights.NONE

        val out = ArrayList<RectF>(8)
        var activeFrom = -1
        var activeCount = 0

        while (i < hits.size && hits[i] < end) {
            val local = hits[i] - start
            if (local >= 0 && local + queryLength <= glyphs) {
                val before = out.size
                merge(boxes, local, queryLength, out)
                if (hits[i] == activeOffset && out.size > before) {
                    activeFrom = before
                    activeCount = out.size - before
                }
            }
            i++
        }

        val pw = index.pageWidthPt[page]
        val ph = index.pageHeightPt[page]
        if (pw <= 0f || ph <= 0f) return PageHighlights.NONE
        for (r in out) r.set(r.left / pw, r.top / ph, r.right / pw, r.bottom / ph)

        return PageHighlights(out, activeFrom, activeCount)
    }

    private fun merge(b: FloatArray, from: Int, len: Int, out: MutableList<RectF>) {
        var cur: RectF? = null
        for (g in from until from + len) {
            val o = g * 4
            val l = b[o]; val t = b[o + 1]; val r = b[o + 2]; val bo = b[o + 3]
            if (r - l <= 0.01f || bo - t <= 0.01f) continue   // separator, no geometry
            val c = cur
            val lineHeight = bo - t
            val sameLine = c != null && abs(c.top - t) < lineHeight * 0.6f
            val adjacent = c != null && l >= c.left - 1f && l <= c.right + lineHeight
            if (c != null && sameLine && adjacent) {
                c.left = minOf(c.left, l)
                c.top = minOf(c.top, t)
                c.right = maxOf(c.right, r)
                c.bottom = maxOf(c.bottom, bo)
            } else {
                val n = RectF(l, t, r, bo)
                out.add(n)
                cur = n
            }
        }
    }

    private fun lowerBound(a: IntArray, v: Int): Int {
        var lo = 0
        var hi = a.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < v) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
