package com.speedpdf.reader.index

import java.text.Normalizer

/**
 * Folds a character into its searchable form. The *exact same* folding is applied to the
 * document text and to the query, which is what lets search be a raw memory scan with no
 * per-character case/accent logic in the hot loop.
 *
 * Rules: lowercase, strip diacritics, expand ligatures, unify quotes/dashes, drop
 * zero-width and soft-hyphen characters, and turn any whitespace into a single space.
 *
 * Returns the replacement string. "" means "drop this character".
 */
object TextFold {

    private val asciiCache = Array(128) { i ->
        val c = i.toChar()
        when {
            c in 'A'..'Z' -> (c + 32).toString()
            c.isWhitespace() -> " "
            else -> c.toString()
        }
    }

    private val cache = HashMap<Char, String>(512)

    fun fold(c: Char): String {
        val code = c.code
        if (code < 128) return asciiCache[code]
        cache[c]?.let { return it }
        val v = computeSlow(c)
        cache[c] = v
        return v
    }

    private fun computeSlow(c: Char): String {
        when (c) {
            '\u00AD' -> return ""                 // soft hyphen
            '\u200B', '\u200C', '\u200D', '\uFEFF' -> return ""  // zero-width
            '\u2018', '\u2019', '\u201B', '\u2032' -> return "'"
            '\u201C', '\u201D', '\u201F', '\u2033' -> return "\""
            '\u2010', '\u2011', '\u2012', '\u2013', '\u2014', '\u2015', '\u2212' -> return "-"
            '\u2026' -> return "..."
            '\uFB00' -> return "ff"
            '\uFB01' -> return "fi"
            '\uFB02' -> return "fl"
            '\uFB03' -> return "ffi"
            '\uFB04' -> return "ffl"
            '\u00DF' -> return "ss"
            '\u00C6', '\u00E6' -> return "ae"
            '\u0152', '\u0153' -> return "oe"
            '\u00D8', '\u00F8' -> return "o"
            '\u0110', '\u0111' -> return "d"
            '\u0141', '\u0142' -> return "l"
        }
        if (c.isWhitespace()) return " "

        val lower = c.lowercaseChar()
        val decomposed = Normalizer.normalize(lower.toString(), Normalizer.Form.NFD)
        val sb = StringBuilder(decomposed.length)
        val nonSpacing = Character.NON_SPACING_MARK.toInt()
        val enclosing = Character.ENCLOSING_MARK.toInt()
        for (d in decomposed) {
            val type = Character.getType(d)
            // Mc (spacing combining marks) are meaningful in Indic scripts, so keep them.
            if (type != nonSpacing && type != enclosing) sb.append(d)
        }
        return if (sb.isEmpty()) lower.toString() else sb.toString()
    }

    /** Folds a whole string, collapsing runs of whitespace. Used for queries. */
    fun foldQuery(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            for (f in fold(c)) {
                if (f == ' ' && (sb.isEmpty() || sb[sb.length - 1] == ' ')) continue
                sb.append(f)
            }
        }
        return sb.toString().trim()
    }
}
