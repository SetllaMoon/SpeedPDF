package com.speedpdf.reader.index

import android.content.Context
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Extraction is the only slow part of opening a document, so its result is cached on disk.
 * Second and later opens are search-ready almost immediately.
 *
 * Only the text and page offsets are stored. The trigram index is rebuilt on load because
 * that is a fast linear pass and it keeps the cache file small.
 */
object IndexCache {

    private const val VERSION = 3
    private const val MAX_CACHE_BYTES = 96L * 1024 * 1024

    private fun dir(ctx: Context) = File(ctx.cacheDir, "textindex").apply { mkdirs() }

    fun keyFor(pdf: File): String {
        val md = MessageDigest.getInstance("SHA-1")
        pdf.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (total < 512 * 1024) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
                total += n
            }
        }
        md.update(pdf.length().toString().toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun load(ctx: Context, key: String): RawIndex? = runCatching {
        val f = File(dir(ctx), "$key.idx")
        if (!f.exists()) return null
        f.setLastModified(System.currentTimeMillis())
        DataInputStream(GZIPInputStream(f.inputStream().buffered())).use { input ->
            if (input.readInt() != VERSION) return null
            val pages = input.readInt()
            val starts = IntArray(pages + 1)
            for (i in starts.indices) starts[i] = input.readInt()
            val len = input.readInt()
            val bytes = ByteArray(len * 2)
            input.readFully(bytes)
            val chars = CharArray(len)
            java.nio.ByteBuffer.wrap(bytes).asCharBuffer().get(chars)
            RawIndex(starts, chars)
        }
    }.getOrNull()

    fun save(ctx: Context, key: String, raw: RawIndex) {
        runCatching {
            val f = File(dir(ctx), "$key.idx")
            DataOutputStream(GZIPOutputStream(f.outputStream().buffered())).use { out ->
                out.writeInt(VERSION)
                out.writeInt(raw.pageStart.size - 1)
                for (v in raw.pageStart) out.writeInt(v)
                out.writeInt(raw.text.size)
                val bytes = ByteArray(raw.text.size * 2)
                java.nio.ByteBuffer.wrap(bytes).asCharBuffer().put(raw.text)
                out.write(bytes)
            }
            trim(ctx)
        }
    }

    private fun trim(ctx: Context) {
        val files = dir(ctx).listFiles() ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        files.sortedBy { it.lastModified() }.forEach {
            if (total <= MAX_CACHE_BYTES) return
            total -= it.length()
            it.delete()
        }
    }
}
