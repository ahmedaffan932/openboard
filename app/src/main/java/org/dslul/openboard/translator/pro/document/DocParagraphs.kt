package org.dslul.openboard.translator.pro.document

/** One paragraph to translate: the page it is on, and its lines reflowed into one line. */
internal data class DocSourceParagraph(val page: Int, val text: String)

/**
 * Turns the reader's page text into paragraphs worth translating. Pure functions, so they are unit-tested.
 *
 * The reader keeps the PDF's line breaks. A sentence that wraps over three lines would reach the translator
 * as three fragments (the camera had the same problem, see OcrParagraphs), so each paragraph's lines are
 * joined back into one line first.
 */
internal object DocParagraphs {

    /** How much text language ID gets for "detect". */
    const val SAMPLE_CHARS = 1_000

    /** Shorter paragraphs (headings, page numbers, names) say little about the language. */
    private const val MIN_SAMPLE_PARAGRAPH = 16

    /** Every page's paragraphs in reading order. Empty pages give none. */
    fun of(content: DocContent): List<DocSourceParagraph> =
        content.pages.flatMap { page -> split(page.text).map { DocSourceParagraph(page.number, it) } }

    /**
     * One page's paragraphs. A blank (or whitespace-only) line ends a paragraph; the lines of each paragraph
     * are [reflow]ed into one line. Paragraphs with no text are dropped.
     */
    fun split(pageText: String): List<String> {
        val out = ArrayList<String>()
        val lines = ArrayList<String>()
        fun flush() {
            if (lines.isEmpty()) return
            val paragraph = reflow(lines)
            if (paragraph.isNotEmpty()) out += paragraph
            lines.clear()
        }
        for (line in pageText.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            if (line.isBlank()) flush() else lines += line
        }
        flush()
        return out
    }

    /**
     * Joins the lines of one paragraph into one line: with a space, or with nothing next to Chinese, Japanese,
     * Thai and other scripts that do not put spaces between words. A word split over two lines with a hyphen
     * ("transla-" / "tion") is joined back without the hyphen. Runs of spaces become one space.
     */
    fun reflow(lines: List<String>): String {
        val sb = StringBuilder()
        for (raw in lines) {
            val line = collapseSpaces(raw).trim()
            if (line.isEmpty()) continue
            if (sb.isEmpty()) {
                sb.append(line)
                continue
            }
            val next = line.codePointAt(0)
            when {
                endsWithSplitWord(sb, next) -> {
                    sb.setLength(sb.length - 1)
                    sb.append(line)
                }
                noSpaceBetween(sb.codePointBefore(sb.length), next) -> sb.append(line)
                else -> sb.append(' ').append(line)
            }
        }
        return sb.toString()
    }

    /**
     * Joins two pieces of text the way [reflow] joins lines, without the hyphen rule. Used to put back
     * together the translations of a paragraph that was too long for one request.
     */
    fun join(a: String, b: String): String = when {
        a.isEmpty() -> b
        b.isEmpty() -> a
        noSpaceBetween(a.codePointBefore(a.length), b.codePointAt(0)) -> a + b
        else -> "$a $b"
    }

    /**
     * Text for language ID: the first paragraphs of the document, preferring longer ones, cut at [maxChars]
     * (never inside a surrogate pair).
     */
    fun sample(paragraphs: List<String>, maxChars: Int = SAMPLE_CHARS): String {
        val pool = paragraphs.filter { it.length >= MIN_SAMPLE_PARAGRAPH }.ifEmpty { paragraphs }
        val sb = StringBuilder()
        for (p in pool) {
            if (sb.length >= maxChars) break
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(p)
        }
        if (sb.length <= maxChars) return sb.toString()
        val end = if (Character.isHighSurrogate(sb[maxChars - 1])) maxChars - 1 else maxChars
        return sb.substring(0, end)
    }

    /** True when no space goes between [before] and [after] (code points), e.g. inside Chinese text. */
    fun noSpaceBetween(before: Int, after: Int): Boolean = isNoSpaceScript(before) || isNoSpaceScript(after)

    /** Scripts written without spaces between words, and the CJK punctuation used with them. */
    fun isNoSpaceScript(codePoint: Int): Boolean {
        when (Character.UnicodeScript.of(codePoint)) {
            Character.UnicodeScript.HAN,
            Character.UnicodeScript.HIRAGANA,
            Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.BOPOMOFO,
            Character.UnicodeScript.YI,
            Character.UnicodeScript.THAI,
            Character.UnicodeScript.LAO,
            Character.UnicodeScript.KHMER,
            Character.UnicodeScript.MYANMAR,
            Character.UnicodeScript.TIBETAN -> return true
            else -> Unit
        }
        // "。", "、", "「", "ー" and full-width forms belong to the COMMON script, so check their blocks.
        return when (Character.UnicodeBlock.of(codePoint)) {
            Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION,
            Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS,
            Character.UnicodeBlock.KATAKANA,
            Character.UnicodeBlock.HIRAGANA,
            Character.UnicodeBlock.CJK_COMPATIBILITY_FORMS,
            Character.UnicodeBlock.VERTICAL_FORMS -> true
            else -> false
        }
    }

    /** Every run of whitespace (tabs, no-break and ideographic spaces too) becomes one space. */
    fun collapseSpaces(text: String): String {
        val sb = StringBuilder(text.length)
        var inSpace = false
        for (c in text) {
            if (c.isWhitespace()) {
                if (!inSpace) sb.append(' ')
                inSpace = true
            } else {
                sb.append(c)
                inSpace = false
            }
        }
        return sb.toString()
    }

    /**
     * True when [sb] ends with a word split at the line end: a letter then a hyphen (or a soft hyphen), and
     * the next line ([next]) starts with a lower-case letter. "North-" / "South" is a real hyphen and stays.
     */
    private fun endsWithSplitWord(sb: StringBuilder, next: Int): Boolean {
        val last = sb[sb.length - 1]
        if (last != '-' && last != '‐' && last != '­') return false
        if (sb.length < 2 || !Character.isLetter(sb.codePointBefore(sb.length - 1))) return false
        return Character.isLowerCase(next)
    }
}
