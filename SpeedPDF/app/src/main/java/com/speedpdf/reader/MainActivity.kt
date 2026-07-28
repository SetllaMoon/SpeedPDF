package com.speedpdf.reader

import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.speedpdf.reader.databinding.ActivityMainBinding
import com.speedpdf.reader.index.DocIndex
import com.speedpdf.reader.index.IndexCache
import com.speedpdf.reader.index.Indexer
import com.speedpdf.reader.pdf.PageRenderer
import com.speedpdf.reader.search.Hits
import com.speedpdf.reader.search.SearchEngine
import com.speedpdf.reader.ui.Highlighter
import com.speedpdf.reader.ui.PageAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var layoutManager: LinearLayoutManager

    private var renderer: PageRenderer? = null
    private var indexer: Indexer? = null
    private var docIndex: DocIndex? = null
    private var engine: SearchEngine? = null
    private var adapter: PageAdapter? = null

    private var hits: Hits? = null
    private var current = -1

    private val queries = MutableStateFlow("")
    private val warming = HashSet<Int>()
    private var openJob: Job? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { openDocument(it) }
    }

    @OptIn(FlowPreview::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        layoutManager = LinearLayoutManager(this)
        binding.pages.layoutManager = layoutManager
        binding.pages.setItemViewCacheSize(8)
        binding.pages.itemAnimator = null          // no animation on highlight rebinds
        binding.pages.addOnScrollListener(prefetcher)

        binding.open.setOnClickListener { picker.launch(arrayOf("application/pdf")) }
        binding.next.setOnClickListener { step(+1) }
        binding.prev.setOnClickListener { step(-1) }

        binding.query.doAfterTextChanged { queries.value = it?.toString().orEmpty() }
        binding.query.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { hideKeyboard(); true } else false
        }

        // 40 ms swallows the keystroke burst without feeling laggy; collectLatest cancels a
        // superseded search mid-scan instead of letting it finish and be thrown away.
        lifecycleScope.launch {
            queries.debounce(40).collectLatest { runSearch(it) }
        }

        val incoming = intent?.data
        val previous = File(cacheDir, CURRENT)
        when {
            incoming != null -> openDocument(incoming)
            previous.exists() && previous.length() > 0 -> openFile(previous)
        }
    }

    // -- opening -------------------------------------------------------------------------

    private fun openDocument(uri: Uri) {
        openJob?.cancel()
        openJob = lifecycleScope.launch {
            binding.empty.visibility = View.GONE
            val file = withContext(Dispatchers.IO) {
                // A private seekable copy: content:// descriptors are not reliably seekable
                // and PdfRenderer requires random access.
                val out = File(cacheDir, CURRENT)
                val input = contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("cannot open $uri")
                input.use { i -> out.outputStream().use { i.copyTo(it, 256 * 1024) } }
                out
            }
            load(file)
        }
    }

    private fun openFile(file: File) {
        openJob?.cancel()
        openJob = lifecycleScope.launch { load(file) }
    }

    private suspend fun load(file: File) {
        teardown()
        binding.indexProgress.visibility = View.VISIBLE
        binding.indexProgress.progress = 0

        try {
            val r = withContext(Dispatchers.IO) { PageRenderer(file) }
            renderer = r

            val (widths, heights) = r.measureAll { p ->
                runOnUiThread { binding.indexProgress.progress = (p * 200).toInt() }
            }

            val idx = Indexer(file)
            indexer = idx

            val key = withContext(Dispatchers.IO) { IndexCache.keyFor(file) }
            val cached = withContext(Dispatchers.IO) { IndexCache.load(this@MainActivity, key) }
            val raw = if (cached != null) {
                binding.indexProgress.progress = 1000
                cached
            } else {
                val built = idx.build { p ->
                    runOnUiThread { binding.indexProgress.progress = 200 + (p * 800).toInt() }
                }
                withContext(Dispatchers.IO) { IndexCache.save(this@MainActivity, key, built) }
                built
            }

            // PDFBox and PdfRenderer can disagree on page count for damaged files, so the
            // offset table is reconciled to the renderer's count before anything indexes it.
            val starts = IntArray(r.pageCount + 1) { i ->
                if (i < raw.pageStart.size) raw.pageStart[i] else raw.text.size
            }
            starts[r.pageCount] = raw.text.size

            val index = DocIndex(r.pageCount, raw.text, starts, widths, heights)
            withContext(Dispatchers.Default) { index.buildTrigrams() }
            docIndex = index
            engine = SearchEngine(index)

            val a = PageAdapter(lifecycleScope, r, index, Highlighter(index, idx))
            adapter = a
            binding.pages.adapter = a
            binding.pages.post {
                a.contentWidthPx = binding.pages.width
                a.notifyDataSetChanged()
            }

            binding.query.hint = if (index.charCount < r.pageCount * 4) {
                getString(R.string.no_text_layer)
            } else {
                getString(R.string.search_hint)
            }

            hits = null
            current = -1
            updateCounter()
            if (binding.query.text.isNotEmpty()) runSearch(binding.query.text.toString())
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.e(TAG, "open failed", t)
            binding.empty.visibility = View.VISIBLE
        } finally {
            binding.indexProgress.visibility = View.GONE
        }
    }

    private fun teardown() {
        binding.pages.adapter = null
        adapter = null
        renderer?.close(); renderer = null
        indexer?.close(); indexer = null
        docIndex = null
        engine = null
        hits = null
        current = -1
        warming.clear()
    }

    // -- search --------------------------------------------------------------------------

    private suspend fun runSearch(raw: String) {
        val e = engine ?: return
        val previous = hits

        if (raw.isBlank()) {
            hits = null
            current = -1
            adapter?.setResults(IntArray(0), 0, -1)
            updateCounter()
            return
        }

        val result = withContext(Dispatchers.Default) {
            val ctx = coroutineContext
            e.search(raw, previous = previous, ensureActive = { ctx.ensureActive() })
        }

        Log.d(TAG, "\"${result.query}\" -> ${result.size} hits in ${result.micros} us " +
                "(${result.scannedChars} chars scanned of ${docIndex?.charCount})")

        hits = result
        current = if (result.size == 0) -1 else nearestTo(firstVisibleOffset(), result)
        updateCounter()
        if (current >= 0) jumpTo(current, scroll = true) else adapter?.setResults(IntArray(0), 0, -1)
    }

    private fun firstVisibleOffset(): Int {
        val index = docIndex ?: return 0
        val page = layoutManager.findFirstVisibleItemPosition().coerceAtLeast(0)
        return index.pageStart[page.coerceAtMost(index.pageCount - 1)]
    }

    private fun nearestTo(offset: Int, h: Hits): Int {
        var lo = 0
        var hi = h.offsets.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (h.offsets[mid] < offset) lo = mid + 1 else hi = mid
        }
        return if (lo >= h.offsets.size) 0 else lo
    }

    private fun step(delta: Int) {
        val h = hits ?: return
        if (h.size == 0) return
        current = ((current + delta) % h.size + h.size) % h.size
        updateCounter()
        jumpTo(current, scroll = true)
        hideKeyboard()
    }

    private fun jumpTo(hitIndex: Int, scroll: Boolean) {
        val h = hits ?: return
        val index = docIndex ?: return
        val a = adapter ?: return
        if (hitIndex !in h.offsets.indices) return

        val offset = h.offsets[hitIndex]
        a.setResults(h.offsets, h.query.length, offset)
        if (!scroll) return

        val page = index.pageOf(offset)
        lifecycleScope.launch {
            val idx = indexer ?: return@launch
            val frac = runCatching {
                val boxes = Highlighter(index, idx)
                    .forPage(page, intArrayOf(offset), h.query.length, offset)
                boxes.rects.firstOrNull()?.top ?: 0f
            }.getOrDefault(0f)

            val width = a.contentWidthPx.takeIf { it > 0 } ?: binding.pages.width
            val aspect = index.pageWidthPt[page] / index.pageHeightPt[page]
            val pageHeightPx = if (aspect > 0f) width / aspect else width * 1.414f
            val target = (binding.pages.height / 3f) - frac * pageHeightPx
            layoutManager.scrollToPositionWithOffset(page, target.toInt())
        }
    }

    private fun updateCounter() {
        val h = hits
        binding.counter.text = when {
            h == null || h.size == 0 -> if (binding.query.text.isNullOrBlank()) "" else "0/0"
            else -> "${current + 1}/${h.size}${if (h.truncated) "+" else ""}"
        }
    }

    // -- misc ----------------------------------------------------------------------------

    private val prefetcher = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            val a = adapter ?: return
            val r = renderer ?: return
            val first = layoutManager.findFirstVisibleItemPosition()
            val last = layoutManager.findLastVisibleItemPosition()
            if (first == RecyclerView.NO_POSITION) return
            val ahead = if (dy >= 0) intArrayOf(last + 1, last + 2, first - 1)
            else intArrayOf(first - 1, first - 2, last + 1)
            for (p in ahead) {
                if (p < 0 || p >= a.itemCount) continue
                if (a.contentWidthPx <= 0) continue
                if (r.cached(p, a.contentWidthPx) != null) continue
                if (!warming.add(p)) continue
                lifecycleScope.launch {
                    try { r.render(p, a.contentWidthPx) } finally { warming.remove(p) }
                }
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.query.windowToken, 0)
    }

    override fun onDestroy() {
        super.onDestroy()
        teardown()
    }

    companion object {
        private const val TAG = "SpeedPDF"
        private const val CURRENT = "current.pdf"
    }
}
