package com.speedpdf.reader.index

import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.Writer
import kotlin.coroutines.coroutineContext

class RawIndex(val pageStart: IntArray, val text: CharArray)

/**
 * Extracts document text once, up front, on a background thread.
 *
 * Glyph rectangles are deliberately *not* kept in memory. They cost ~16 bytes per character,
 * which is tens of megabytes on a long document, and they are only needed for the handful of
 * pages currently on screen. Re-stripping a single page takes a few milliseconds and the
 * folding is deterministic, so the offsets line up with the index exactly.
 */
class Indexer(private val pdf: File) : Closeable {

    private val mutex = Mutex()
    private var doc: PDDocument? = null

    private val boxCache = object : LinkedHashMap<Int, FloatArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, FloatArray>?) = size > 12
    }

    private suspend fun document(): PDDocument = doc ?: withContext(Dispatchers.IO) {
        PDDocument.load(pdf, MemoryUsageSetting.setupMixed(64L * 1024 * 1024)).also { doc = it }
    }

    suspend fun build(onProgress: (Float) -> Unit): RawIndex = withContext(Dispatchers.Default) {
        val d = mutex.withLock { document() }
        val pages = d.numberOfPages
        val stripper = FoldingStripper(collectBoxes = false)
        val sink = NullWriter()

        val all = StringBuilder(pages * 2048)
        val starts = IntArray(pages + 1)

        for (p in 0 until pages) {
            coroutineContext.ensureActive()
            starts[p] = all.length
            mutex.withLock {
                stripper.reset()
                stripper.startPage = p + 1
                stripper.endPage = p + 1
                runCatching { stripper.writeText(d, sink) }
            }
            all.append(stripper.builder)
            all.append('\u0000')   // page fence: no match can straddle a page
            if (p % 8 == 0) onProgress((p + 1f) / pages)
        }
        starts[pages] = all.length

        onProgress(1f)
        val chars = CharArray(all.length)
        all.getChars(0, all.length, chars, 0)
        RawIndex(starts, chars)
    }

    /** 4 floats per character (left, top, right, bottom) in page points, top-left origin. */
    suspend fun boxes(page: Int): FloatArray = withContext(Dispatchers.Default) {
        synchronized(boxCache) { boxCache[page] }?.let { return@withContext it }
        val d = mutex.withLock { document() }
        val stripper = FoldingStripper(collectBoxes = true)
        val result = mutex.withLock {
            stripper.startPage = page + 1
            stripper.endPage = page + 1
            runCatching { stripper.writeText(d, NullWriter()) }
            stripper.boxes()
        }
        synchronized(boxCache) { boxCache[page] = result }
        result
    }

    override fun close() {
        runCatching { doc?.close() }
        doc = null
    }

    // ---------------------------------------------------------------------------------

    private class FoldingStripper(private val collectBoxes: Boolean) : PDFTextStripper() {

        val builder = StringBuilder(8192)
        private var box = FloatArray(if (collectBoxes) 16384 else 0)
        private var boxCount = 0

        init {
            // Reading order matters for phrase matches across columns.
            sortByPosition = true
        }

        fun reset() {
            builder.setLength(0)
            boxCount = 0
        }

        fun boxes(): FloatArray = box.copyOf(boxCount)

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            for (tp in textPositions) {
                val u = tp.unicode ?: continue
                val h = tp.heightDir
                val x = tp.xDirAdj
                val y = tp.yDirAdj - h
                val w = tp.widthDirAdj
                for (i in u.indices) appendFolded(u[i], x, y, w, h)
            }
        }

        override fun writeWordSeparator() = appendSpace()
        override fun writeLineSeparator() = appendSpace()
        override fun writeParagraphSeparator() = appendSpace()

        private fun appendFolded(ch: Char, x: Float, y: Float, w: Float, h: Float) {
            val folded = TextFold.fold(ch)
            for (i in folded.indices) {
                val c = folded[i]
                if (c == ' ') {
                    appendSpace()
                    continue
                }
                builder.append(c)
                if (collectBoxes) push(x, y, x + w, y + h)
            }
        }

        private fun appendSpace() {
            if (builder.isEmpty() || builder[builder.length - 1] == ' ') return
            builder.append(' ')
            if (collectBoxes) push(0f, 0f, 0f, 0f)
        }

        private fun push(l: Float, t: Float, r: Float, b: Float) {
            if (boxCount + 4 > box.size) box = box.copyOf(box.size * 2)
            box[boxCount++] = l
            box[boxCount++] = t
            box[boxCount++] = r
            box[boxCount++] = b
        }
    }

    private class NullWriter : Writer() {
        override fun write(cbuf: CharArray, off: Int, len: Int) {}
        override fun flush() {}
        override fun close() {}
    }
}
