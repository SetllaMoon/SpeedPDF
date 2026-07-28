package com.speedpdf.reader.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import kotlin.math.roundToInt

/**
 * PdfRenderer is not thread safe and allows exactly one open page at a time, so every call
 * goes through a mutex. Rendering itself is native and fast; the cache exists so that a
 * fling back up the document is instant rather than re-rasterising.
 */
class PageRenderer(file: File) : Closeable {

    private val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(pfd)
    private val mutex = Mutex()

    val pageCount: Int = renderer.pageCount

    private val cache = object : LruCache<Long, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 4).coerceAtMost(192L * 1024 * 1024).toInt()
    ) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }

    /** Page dimensions in points. Needed before rendering so item heights never shift. */
    suspend fun measureAll(onProgress: (Float) -> Unit): Pair<FloatArray, FloatArray> =
        withContext(Dispatchers.Default) {
            val w = FloatArray(pageCount)
            val h = FloatArray(pageCount)
            for (i in 0 until pageCount) {
                mutex.withLock {
                    val p = renderer.openPage(i)
                    try {
                        w[i] = p.width.toFloat()
                        h[i] = p.height.toFloat()
                    } finally {
                        p.close()
                    }
                }
                if (i % 16 == 0) onProgress((i + 1f) / pageCount)
            }
            onProgress(1f)
            w to h
        }

    fun cached(page: Int, widthPx: Int): Bitmap? = cache.get(keyOf(page, widthPx))

    suspend fun render(page: Int, widthPx: Int): Bitmap? = withContext(Dispatchers.Default) {
        val width = widthPx.coerceIn(64, MAX_WIDTH_PX)
        cache.get(keyOf(page, width))?.let { return@withContext it }

        val bmp = mutex.withLock {
            try {
                rasterise(page, width)
            } catch (oom: OutOfMemoryError) {
                cache.evictAll()
                runCatching { rasterise(page, width / 2) }.getOrNull()
            } catch (t: Throwable) {
                null
            }
        } ?: return@withContext null

        cache.put(keyOf(page, width), bmp)
        bmp
    }

    private fun rasterise(page: Int, width: Int): Bitmap {
        val p = renderer.openPage(page)
        try {
            val height = (width.toFloat() * p.height / p.width).roundToInt().coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            // PdfRenderer composites onto whatever is already there and does not paint a
            // background, so an unfilled bitmap renders as transparent-on-dark.
            bmp.eraseColor(Color.WHITE)
            p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bmp
        } finally {
            p.close()
        }
    }

    private fun keyOf(page: Int, width: Int): Long = (page.toLong() shl 20) or width.toLong()

    override fun close() {
        cache.evictAll()
        runCatching { renderer.close() }
        runCatching { pfd.close() }
    }

    companion object {
        const val MAX_WIDTH_PX = 2048
        const val PREVIEW_DIVISOR = 4
    }
}
