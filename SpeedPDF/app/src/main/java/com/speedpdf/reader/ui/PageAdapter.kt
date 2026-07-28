package com.speedpdf.reader.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.speedpdf.reader.R
import com.speedpdf.reader.index.DocIndex
import com.speedpdf.reader.pdf.PageRenderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Continuous top-to-bottom scroll. No page snapping, no pagination — one long column, the
 * way a feed behaves.
 *
 * Each page renders in two passes: a quarter-scale raster lands almost immediately so a
 * fling never shows blank paper, then the full-resolution one replaces it.
 */
class PageAdapter(
    private val scope: CoroutineScope,
    private val renderer: PageRenderer,
    private val index: DocIndex,
    private val highlighter: Highlighter
) : RecyclerView.Adapter<PageAdapter.VH>() {

    var contentWidthPx: Int = 0

    private var hits: IntArray = IntArray(0)
    private var queryLength: Int = 0
    private var activeOffset: Int = -1

    init {
        setHasStableIds(true)
    }

    class VH(val page: PageView) : RecyclerView.ViewHolder(page) {
        var renderJob: Job? = null
        var highlightJob: Job? = null
    }

    override fun getItemCount() = index.pageCount
    override fun getItemId(position: Int) = position.toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_page, parent, false) as PageView
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val aspect = index.pageWidthPt[position] / index.pageHeightPt[position]
        holder.page.setAspect(if (aspect.isFinite() && aspect > 0f) aspect else 1f / 1.414f)

        val width = contentWidthPx.takeIf { it > 0 } ?: holder.page.width
        holder.renderJob?.cancel()

        val ready = renderer.cached(position, width.coerceAtMost(PageRenderer.MAX_WIDTH_PX))
        holder.page.setBitmap(ready)

        if (ready == null && width > 0) {
            holder.renderJob = scope.launch {
                val preview = renderer.render(position, width / PageRenderer.PREVIEW_DIVISOR)
                if (isActive && holder.bindingAdapterPosition == position && preview != null) {
                    holder.page.setBitmap(preview)
                }
                val full = renderer.render(position, width)
                if (isActive && holder.bindingAdapterPosition == position && full != null) {
                    holder.page.setBitmap(full)
                }
            }
        }

        bindHighlights(holder, position)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_HIGHLIGHT)) {
            bindHighlights(holder, position)
        } else {
            onBindViewHolder(holder, position)
        }
    }

    private fun bindHighlights(holder: VH, position: Int) {
        holder.highlightJob?.cancel()
        holder.page.setHighlights(emptyList(), -1, 0)
        if (hits.isEmpty() || queryLength == 0) return
        holder.highlightJob = scope.launch {
            val h = highlighter.forPage(position, hits, queryLength, activeOffset)
            if (isActive && holder.bindingAdapterPosition == position) {
                holder.page.setHighlights(h.rects, h.activeFrom, h.activeCount)
            }
        }
    }

    override fun onViewRecycled(holder: VH) {
        holder.renderJob?.cancel()
        holder.highlightJob?.cancel()
        holder.page.clear()
    }

    /** Called on every result change; only the visible window is rebound. */
    fun setResults(offsets: IntArray, qLength: Int, active: Int) {
        hits = offsets
        queryLength = qLength
        activeOffset = active
        // Marks every item, but RecyclerView only rebinds holders that actually exist,
        // so this costs one highlight pass per on-screen page.
        notifyItemRangeChanged(0, itemCount, PAYLOAD_HIGHLIGHT)
    }

    companion object {
        val PAYLOAD_HIGHLIGHT = Any()
    }
}
