package com.speedpdf.reader.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.roundToInt

/**
 * One page. Height is derived from the page aspect ratio the moment the list binds, before
 * any rasterising happens, so the scroll position and scrollbar never jump underneath you.
 */
class PageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    private var bitmap: Bitmap? = null
    private var aspect: Float = 1f / 1.414f          // width / height, A4 until measured
    private var highlights: List<RectF> = emptyList() // normalised 0..1 page coordinates
    private var activeFrom: Int = -1
    private var activeCount: Int = 0

    private val src = Rect()
    private val dst = Rect()
    private val scratch = RectF()

    private val pagePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val placeholderPaint = Paint().apply { color = Color.WHITE }
    private val hitPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val radius = 2f * resources.displayMetrics.density

    init {
        hitPaint.color = 0x59FFD54F.toInt()
        activePaint.color = 0xA6FF7A1A.toInt()
    }

    fun setAspect(widthOverHeight: Float) {
        if (widthOverHeight > 0f && widthOverHeight != aspect) {
            aspect = widthOverHeight
            requestLayout()
        }
    }

    fun setBitmap(bmp: Bitmap?) {
        if (bitmap !== bmp) {
            bitmap = bmp
            invalidate()
        }
    }

    fun setHighlights(rects: List<RectF>, activeFrom: Int, activeCount: Int) {
        highlights = rects
        this.activeFrom = activeFrom
        this.activeCount = activeCount
        invalidate()
    }

    fun clear() {
        bitmap = null
        highlights = emptyList()
        activeFrom = -1
        activeCount = 0
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w / aspect).roundToInt().coerceAtLeast(1)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        val bmp = bitmap

        if (bmp == null || bmp.isRecycled) {
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), placeholderPaint)
        } else {
            src.set(0, 0, bmp.width, bmp.height)
            dst.set(0, 0, w, h)
            canvas.drawBitmap(bmp, src, dst, pagePaint)
        }

        if (highlights.isEmpty()) return
        for (i in highlights.indices) {
            val r = highlights[i]
            scratch.set(r.left * w, r.top * h, r.right * w, r.bottom * h)
            scratch.inset(-1.5f, -1f)
            val isActive = activeFrom >= 0 && i >= activeFrom && i < activeFrom + activeCount
            canvas.drawRoundRect(scratch, radius, radius, if (isActive) activePaint else hitPaint)
        }
    }
}
