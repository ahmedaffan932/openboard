package org.dslul.openboard.translator.pro.document

import java.text.BreakIterator
import java.util.Locale

/** A paragraph, or a part of one that is too long for one request. [paragraph] is the paragraph's index. */
internal data class DocPiece(val paragraph: Int, val text: String)

/**
 * Packs paragraphs into requests for the online endpoint and maps the answers back. Pure functions, so they
 * are unit-tested.
 *
 * A request carries several paragraphs, one per line, because one request per paragraph is slow and soon
 * rate-limited. Alignment comes first: [splitResult] only accepts an answer with exactly one line per piece,
 * and the caller re-translates the batch piece by piece otherwise.
 */
internal object DocBatches {

    /** Most characters in one request. */
    const val MAX_CHARS = 4_000

    /**
     * Most form-encoded bytes in one request. Encoding grows Cyrillic about 6x and Hindi or CJK about 9x, so
     * this, not [MAX_CHARS], limits those scripts (about 2,000 CJK characters). gtx answered a 45 KB POST
     * body, and a GET URL failed at 26 KB, so 18 KB stays well inside either.
     */
    const val MAX_ENCODED = 18_000

    /**
     * Most pieces in one request. A batch whose answer does not split back is sent again piece by piece,
     * so this caps the cost of one bad answer.
     */
    const val MAX_PIECES = 40

    private const val SEPARATOR = "\n"
    private const val SEPARATOR_ENCODED = 3                       // "%0A"

    /** Characters after the limit that the break iterators may look at to judge a boundary near it. */
    private const val LOOKAHEAD = 256

    /** Each paragraph as one piece, or several when it is longer than one request allows. In order. */
    fun pieces(paragraphs: List<String>, maxChars: Int = MAX_CHARS, maxEncoded: Int = MAX_ENCODED): List<DocPiece> {
        val out = ArrayList<DocPiece>(paragraphs.size)
        paragraphs.forEachIndexed { i, paragraph ->
            val parts = cut(paragraph, maxChars, maxEncoded).map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) out += DocPiece(i, paragraph) else parts.forEach { out += DocPiece(i, it) }
        }
        return out
    }

    /** Consecutive pieces grouped into requests that stay within the limits once joined with newlines. */
    fun batches(
        pieces: List<DocPiece>,
        maxChars: Int = MAX_CHARS,
        maxEncoded: Int = MAX_ENCODED,
        maxPieces: Int = MAX_PIECES,
    ): List<List<DocPiece>> {
        val out = ArrayList<List<DocPiece>>()
        var current = ArrayList<DocPiece>()
        var chars = 0
        var encoded = 0
        for (piece in pieces) {
            val c = piece.text.length
            val e = encodedLength(piece.text)
            val full = current.size >= maxPieces ||
                chars + SEPARATOR.length + c > maxChars ||
                encoded + SEPARATOR_ENCODED + e > maxEncoded
            if (current.isNotEmpty() && full) {
                out += current
                current = ArrayList()
                chars = 0
                encoded = 0
            }
            if (current.isNotEmpty()) {
                chars += SEPARATOR.length
                encoded += SEPARATOR_ENCODED
            }
            current += piece
            chars += c
            encoded += e
        }
        if (current.isNotEmpty()) out += current
        return out
    }

    /** The text sent for [batch]: one piece per line. */
    fun requestText(batch: List<DocPiece>): String = batch.joinToString(SEPARATOR) { it.text }

    /**
     * The translation of a batch of [expected] pieces split back into one string per piece, or null when it
     * does not have exactly one non-blank line per piece (then nothing is guessed). A single piece takes the
     * whole answer, with any line breaks the translator added joined up.
     */
    fun splitResult(translated: String, expected: Int): List<String>? {
        if (expected == 1) return listOf(oneLine(translated))
        val lines = translated.replace("\r\n", "\n").split('\n').map { it.trim() }
        if (lines.size == expected && lines.none { it.isEmpty() }) return lines
        val nonBlank = lines.filter { it.isNotEmpty() }
        return nonBlank.takeIf { it.size == expected }
    }

    /** [translated] on one line: line breaks the translator added are joined like [DocParagraphs.reflow]. */
    fun oneLine(translated: String): String =
        translated.replace("\r\n", "\n").split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            .fold("") { acc, line -> DocParagraphs.join(acc, line) }

    /**
     * One translation per paragraph from one translation per piece ([translations] in the order of [pieces]).
     * The parts of a cut paragraph are joined again with [DocParagraphs.join].
     */
    fun assemble(paragraphCount: Int, pieces: List<DocPiece>, translations: List<String>): List<String> {
        require(translations.size == pieces.size) { "one translation per piece" }
        val out = arrayOfNulls<String>(paragraphCount)
        pieces.forEachIndexed { k, piece ->
            val previous = out[piece.paragraph]
            out[piece.paragraph] = if (previous == null) translations[k] else DocParagraphs.join(previous, translations[k])
        }
        return out.mapIndexed { i, t -> requireNotNull(t) { "paragraph $i has no piece" } }
    }

    /**
     * Cuts [text] into slices that each fit [maxChars] and [maxEncoded]: at the last sentence boundary in
     * the second half of the room, else the last word boundary, else between characters, never inside a
     * surrogate pair. Lossless: the slices joined give [text] back.
     */
    fun cut(text: String, maxChars: Int, maxEncoded: Int): List<String> {
        require(maxChars >= 2 && maxEncoded >= 12) { "room for at least one character" }
        if (text.length <= maxChars && encodedLength(text) <= maxEncoded) return listOf(text)
        val sentences = BreakIterator.getSentenceInstance(Locale.ROOT)
        val words = BreakIterator.getWordInstance(Locale.ROOT)
        val chars = BreakIterator.getCharacterInstance(Locale.ROOT)
        val out = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            val limit = fitEnd(text, start, maxChars, maxEncoded)
            if (limit == text.length) {
                out += text.substring(start)
                break
            }
            val half = start + (limit - start) / 2
            val end = lastBoundary(sentences, text, start, limit)?.takeIf { it > half }
                ?: lastBoundary(words, text, start, limit)
                ?: lastBoundary(chars, text, start, limit)
                ?: limit
            out += text.substring(start, end)
            start = end
        }
        return out
    }

    /** Length of [text] once form-encoded as UTF-8 (what URLEncoder gives), without encoding it. */
    fun encodedLength(text: String): Int {
        var n = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            n += encodedLength(cp)
            i += Character.charCount(cp)
        }
        return n
    }

    private fun encodedLength(cp: Int): Int = when {
        cp == ' '.code -> 1                                          // "+"
        cp < 0x80 -> if (isUnreserved(cp)) 1 else 3                 // "a" or "%2C"
        cp < 0x800 -> 6                                             // two UTF-8 bytes
        cp < 0x10000 -> 9                                           // three
        else -> 12                                                  // four
    }

    private fun isUnreserved(cp: Int): Boolean =
        cp in 'a'.code..'z'.code || cp in 'A'.code..'Z'.code || cp in '0'.code..'9'.code ||
            cp == '.'.code || cp == '-'.code || cp == '*'.code || cp == '_'.code

    /** The end of the longest slice from [start] that fits both limits, at a code point boundary. */
    private fun fitEnd(text: String, start: Int, maxChars: Int, maxEncoded: Int): Int {
        var end = start
        var encoded = 0
        while (end < text.length) {
            val cp = text.codePointAt(end)
            val next = end + Character.charCount(cp)
            encoded += encodedLength(cp)
            if (next - start > maxChars || encoded > maxEncoded) break
            end = next
        }
        return end
    }

    /** The last boundary in (start, limit], judged with up to [LOOKAHEAD] characters after the limit. */
    private fun lastBoundary(bi: BreakIterator, text: String, start: Int, limit: Int): Int? {
        val window = text.substring(start, minOf(text.length, limit + LOOKAHEAD))
        bi.setText(window)
        val rel = limit - start
        val b = if (bi.isBoundary(rel)) rel else bi.preceding(rel)
        if (b == BreakIterator.DONE || b <= 0) return null
        // A boundary inside a surrogate pair would split a character.
        if (b < window.length && Character.isHighSurrogate(window[b - 1]) && Character.isLowSurrogate(window[b])) {
            return null
        }
        return start + b
    }
}
