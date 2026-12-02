package org.dslul.openboard.translator.pro.document

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The pure part of [PdfTextReader]: page text in the DocPage.text format, the "does this page need text
 * recognition" decision, the OCR bitmap size and the recogniser for a language. No Android, PdfBox or ML Kit
 * types, so all of it runs in JVM unit tests.
 *
 * DocPage.text format (the translator splits on it): paragraphs separated by one blank line ("\n\n"), the lines of
 * a paragraph by "\n", nothing blank at the start or end.
 */
object PdfPageText {

    /** Title when the provider gives no file name. */
    const val FALLBACK_TITLE = "Document"

    /**
     * A page that drew something but gave fewer readable characters (letters and digits) than this is read again
     * with text recognition: a scan, often with only a page number or a stamp in its text layer.
     */
    const val MIN_PAGE_CHARS = 20

    /**
     * Images covering at least this share of the page, with fewer readable characters than [SCAN_MAX_CHARS], also
     * mean a scan: a scanned page whose text layer only holds a header, a footer or a stamp.
     */
    const val SCAN_COVERAGE = 0.5f
    const val SCAN_MAX_CHARS = 200

    /**
     * OCR bitmaps: the longest side is at most [OCR_LONG_SIDE_PX] (about 170 dpi on A4, ~11 MB as ARGB), and a small
     * page is enlarged at most [OCR_MAX_SCALE] times (288 dpi), which is plenty for the recogniser.
     */
    const val OCR_LONG_SIDE_PX = 2000
    const val OCR_MAX_SCALE = 4f

    /**
     * Paragraph break when the space between two lines exceeds the page's usual line gap by more than this many
     * line heights. Relative to the usual gap, so a double-spaced page is not cut at every line.
     */
    private const val PARAGRAPH_GAP = 0.5f

    /** Text size change (heading / body / footnote) that starts a new paragraph. */
    private const val SIZE_CHANGE = 1.25f

    /**
     * One line of a page. Coordinates grow downwards, in any unit (PDF points for the text layer, pixels for OCR),
     * NaN when unknown. [startsParagraph]: the source already says a paragraph starts here (PdfBox's paragraph
     * detection, or the first line of an ML Kit text block).
     */
    class Line(
        val text: String,
        val left: Float = Float.NaN,
        val top: Float = Float.NaN,
        val bottom: Float = Float.NaN,
        val startsParagraph: Boolean = false,
    ) {
        internal val height: Float get() = bottom - top
        internal val hasBox: Boolean get() = !top.isNaN() && !bottom.isNaN() && bottom > top
    }

    data class BitmapSize(val width: Int, val height: Int)

    /** The ML Kit recogniser to use; Latin also covers "Detect" and every language without its own script model. */
    enum class OcrScript { LATIN, CHINESE, JAPANESE, KOREAN }

    /**
     * Lines (in reading order) to the DocPage.text format. A paragraph starts where the source says so, after a
     * blank line, where the gap to the previous line is clearly larger than the page's usual line gap, where the
     * text goes back up the page (next column, or a header drawn after the body) and, with [splitOnSizeChange],
     * where the text size changes (headings, footnotes). OCR passes false: its line boxes vary with the letters in
     * them, and ML Kit's blocks already separate headings.
     */
    fun format(lines: List<Line>, splitOnSizeChange: Boolean = true): String {
        val boxed = lines.filter { it.hasBox && cleanLine(it.text).isNotEmpty() }
        val lineHeight = median(boxed.map { it.height })
        // Only steps down the page: a jump to the next column is not a line gap.
        val usualGap = max(0f, median(boxed.zipWithNext().filter { (a, b) -> b.top > a.top }.map { (a, b) -> b.top - a.bottom }))

        val paragraphs = ArrayList<MutableList<String>>()
        var previous: Line? = null
        var breakPending = true
        for (line in lines) {
            val text = cleanLine(line.text)
            if (text.isEmpty()) {           // a blank line drawn on the page is a visible paragraph break
                breakPending = true
                continue
            }
            val prev = previous
            val newParagraph = breakPending || line.startsParagraph || prev == null ||
                isBreak(prev, line, lineHeight, usualGap, splitOnSizeChange)
            if (newParagraph) paragraphs += mutableListOf(text) else paragraphs.last() += text
            previous = line
            breakPending = false
        }
        return paragraphs.joinToString("\n\n") { it.joinToString("\n") }
    }

    private fun isBreak(prev: Line, line: Line, lineHeight: Float, usualGap: Float, splitOnSizeChange: Boolean): Boolean {
        if (!prev.hasBox || !line.hasBox || lineHeight.isNaN()) return false
        if (line.top < prev.top - lineHeight / 2) return true
        if (line.top - prev.bottom > usualGap + PARAGRAPH_GAP * lineHeight) return true
        if (splitOnSizeChange) {
            val ratio = max(prev.height, line.height) / min(prev.height, line.height)
            if (ratio > SIZE_CHANGE) return true
        }
        return false
    }

    /**
     * One line of text: runs of spaces, tabs and other blanks become one space, control characters and U+FFFD
     * (broken font maps) are dropped, and the ends are trimmed.
     */
    fun cleanLine(text: String): String {
        val out = StringBuilder(text.length)
        var space = false
        for (c in text) {
            when {
                c.isWhitespace() -> space = out.isNotEmpty()
                c.category == CharCategory.CONTROL || c == REPLACEMENT -> Unit
                else -> {
                    if (space) out.append(' ')
                    space = false
                    out.append(c)
                }
            }
        }
        return out.toString()
    }

    /** Letters and digits: what is worth translating. Punctuation, bullets and symbols do not count. */
    fun readableChars(text: String): Int = text.count { it.isLetterOrDigit() }

    /** [text], or "" when it has nothing to translate (only bullets, rules, page furniture symbols). */
    fun readableOrEmpty(text: String): String = if (readableChars(text) == 0) "" else text

    /**
     * True when most visible characters are junk: U+FFFD, private-use or control characters. That is what a font
     * without a usable Unicode map gives; such a page is read with text recognition instead.
     */
    fun isGarbled(text: String): Boolean {
        var visible = 0
        var junk = 0
        for (c in text) {
            if (c.isWhitespace()) continue
            visible++
            if (c == REPLACEMENT || c.category == CharCategory.PRIVATE_USE || c.category == CharCategory.CONTROL ||
                c.category == CharCategory.UNASSIGNED
            ) junk++
        }
        return visible > 0 && junk * 2 > visible
    }

    /**
     * Whether a page is read with text recognition, from what its text layer gave ([text], already formatted;
     * "" for a garbled layer), whether it drew anything ([drewContent]: glyphs, images or filled shapes, so text
     * drawn as outlines counts) and the share of the page its images cover. A page that drew nothing is blank.
     */
    fun needsOcr(text: String, drewContent: Boolean, imageCoverage: Float): Boolean {
        if (!drewContent) return false
        val readable = readableChars(text)
        return readable < MIN_PAGE_CHARS || (imageCoverage >= SCAN_COVERAGE && readable < SCAN_MAX_CHARS)
    }

    /**
     * True when the OCR text replaces the text layer: it read more than twice as much. A real text layer is exact,
     * so it wins unless recognition clearly found text the layer does not have (a scan with a stamp or a page
     * number in its layer).
     */
    fun preferOcr(layerText: String, ocrText: String): Boolean {
        val ocr = readableChars(ocrText)
        return ocr > 0 && ocr > 2 * readableChars(layerText)
    }

    /** Bitmap size to render a page of [widthPt] x [heightPt] points for OCR; null for a page without a size. */
    fun ocrBitmapSize(widthPt: Int, heightPt: Int): BitmapSize? {
        if (widthPt <= 0 || heightPt <= 0) return null
        val scale = min(OCR_LONG_SIDE_PX.toFloat() / max(widthPt, heightPt), OCR_MAX_SCALE)
        return BitmapSize(max(1, (widthPt * scale).roundToInt()), max(1, (heightPt * scale).roundToInt()))
    }

    /** The recogniser for a source language code ("zh", "zh-TW", "ja", "ko"...), like the camera screen picks it. */
    fun ocrScript(language: String?): OcrScript =
        when (language?.substringBefore('-')?.substringBefore('_')?.lowercase()) {
            "zh" -> OcrScript.CHINESE
            "ja" -> OcrScript.JAPANESE
            "ko" -> OcrScript.KOREAN
            else -> OcrScript.LATIN
        }

    /**
     * Document title: the provider's display name, else the last path segment when it is a .pdf file name, without
     * the ".pdf" extension; [FALLBACK_TITLE] when neither gives one.
     */
    fun title(displayName: String?, lastPathSegment: String?): String {
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: lastPathSegment?.substringAfterLast('/')?.trim()?.takeIf { it.endsWith(PDF, ignoreCase = true) }
        val stem = name?.let { if (it.endsWith(PDF, ignoreCase = true)) it.dropLast(PDF.length) else it }?.trim()
        return if (stem.isNullOrEmpty()) FALLBACK_TITLE else stem
    }

    /** Share of the page area ([pageArea]) covered by images whose drawn areas add up to [imageArea], at most 1. */
    fun coverage(imageArea: Float, pageArea: Float): Float =
        if (pageArea > 0f && !imageArea.isNaN()) min(1f, abs(imageArea) / pageArea) else 0f

    /** Lower median; NaN for an empty list. */
    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return Float.NaN
        val sorted = values.sorted()
        return sorted[(sorted.size - 1) / 2]
    }

    private const val REPLACEMENT = '�'
    private const val PDF = ".pdf"
}
