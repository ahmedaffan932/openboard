package org.dslul.openboard.translator.pro.document

import org.dslul.openboard.translator.pro.document.PdfPageText.BitmapSize
import org.dslul.openboard.translator.pro.document.PdfPageText.Line
import org.dslul.openboard.translator.pro.document.PdfPageText.OcrScript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPageTextTest {

    // ---- Text layer: positioned lines to paragraphs ----

    /**
     * A body line as PdfBox reports it: 10 pt text has a glyph height of about 6.6 pt (cap height), lines are
     * 11.5 pt apart, so the usual gap between one line's bottom and the next line's top is 4.9 pt.
     */
    private fun body(text: String, top: Float, left: Float = 72f, starts: Boolean = false) =
        Line(text, left, top, top + 6.6f, starts)

    /** Lines of one paragraph starting at [top], 11.5 pt apart; returns the lines and the next free top. */
    private fun paragraph(top: Float, vararg texts: String): Pair<List<Line>, Float> {
        var y = top
        val lines = texts.map { body(it, y).also { y += 11.5f } }
        return lines to y
    }

    @Test
    fun aNormalMultiParagraphPageGivesSeveralParagraphs() {
        // 8 pt of space after each paragraph, as Word puts by default; PdfBox did not mark any of them.
        val (p1, next1) = paragraph(100f, "The first paragraph starts here", "and goes on over", "three lines.")
        val (p2, next2) = paragraph(next1 + 8f, "The second one is", "two lines long.")
        val (p3, _) = paragraph(next2 + 8f, "The last paragraph.")
        val text = PdfPageText.format(p1 + p2 + p3)
        assertEquals(
            "The first paragraph starts here\nand goes on over\nthree lines.\n\n" +
                "The second one is\ntwo lines long.\n\nThe last paragraph.",
            text,
        )
        assertEquals(3, text.split("\n\n").size)
    }

    @Test
    fun linesOfOneParagraphStayTogether() {
        val (lines, _) = paragraph(100f, "one", "two", "three", "four")
        assertEquals("one\ntwo\nthree\nfour", PdfPageText.format(lines))
    }

    @Test
    fun pdfBoxParagraphStartsAreKept() {
        // Same spacing everywhere (an indented first line is how PdfBox found the second paragraph).
        val lines = listOf(
            body("First paragraph", 100f), body("continues.", 111.5f),
            body("Second paragraph", 123f, left = 90f, starts = true), body("continues.", 134.5f),
        )
        assertEquals("First paragraph\ncontinues.\n\nSecond paragraph\ncontinues.", PdfPageText.format(lines))
    }

    @Test
    fun aDoubleSpacedPageIsNotCutAtEveryLine() {
        var y = 100f
        val lines = (1..6).map { body("line $it", y).also { y += 23f } }
        assertEquals((1..6).joinToString("\n") { "line $it" }, PdfPageText.format(lines))
    }

    @Test
    fun aHeadingInALargerFontIsItsOwnParagraph() {
        val heading = Line("Introduction", 72f, 80f, 90f)              // 14 pt: ~10 pt glyph height
        val (lines, _) = paragraph(95f, "Body text right under", "the heading.")
        assertEquals("Introduction\n\nBody text right under\nthe heading.", PdfPageText.format(listOf(heading) + lines))
    }

    @Test
    fun theNextColumnStartsANewParagraph() {
        val (left, _) = paragraph(100f, "Left column", "ends here")
        val right = listOf(body("Right column", 100f, left = 320f), body("goes on", 111.5f, left = 320f))
        assertEquals("Left column\nends here\n\nRight column\ngoes on", PdfPageText.format(left + right))
    }

    @Test
    fun aBlankLineOnThePageIsAParagraphBreak() {
        val lines = listOf(Line("One"), Line("  \t "), Line("Two"), Line("Three"))
        assertEquals("One\n\nTwo\nThree", PdfPageText.format(lines))
    }

    @Test
    fun linesWithoutPositionsOnlyBreakWhereTheSourceSays() {
        val lines = listOf(Line("a", startsParagraph = true), Line("b"), Line("c", startsParagraph = true))
        assertEquals("a\nb\n\nc", PdfPageText.format(lines))
    }

    @Test
    fun theFormatNeverHasBlankEdgesOrRunsOfBlankLines() {
        val lines = listOf(Line(" "), Line("  first  "), Line(""), Line(""), Line("\n"), Line(" second\t"), Line("  "))
        val text = PdfPageText.format(lines)
        assertEquals("first\n\nsecond", text)
        assertFalse(text.contains("\n\n\n"))
    }

    @Test
    fun anEmptyPageGivesAnEmptyString() {
        assertEquals("", PdfPageText.format(emptyList()))
        assertEquals("", PdfPageText.format(listOf(Line(" "), Line("\u0000"))))
    }

    @Test
    fun nonLatinTextIsKept() {
        val lines = listOf(Line("中文文本", startsParagraph = true), Line("第二行"), Line("النص العربي", startsParagraph = true))
        assertEquals("中文文本\n第二行\n\nالنص العربي", PdfPageText.format(lines))
    }

    // ---- OCR: ML Kit blocks to paragraphs ----

    /** An OCR line in pixels: ~28 px boxes, 6 px apart. */
    private fun ocr(text: String, top: Float, firstOfBlock: Boolean = false) =
        Line(text, 100f, top, top + 28f, firstOfBlock)

    @Test
    fun eachOcrBlockIsAParagraph() {
        val lines = listOf(
            ocr("Block one", 100f, true), ocr("second line", 134f),
            ocr("Block two", 200f, true), ocr("goes on", 234f),
        )
        assertEquals("Block one\nsecond line\n\nBlock two\ngoes on", PdfPageText.format(lines, splitOnSizeChange = false))
    }

    @Test
    fun anOcrBlockWithAParagraphGapInsideIsSplit() {
        val lines = listOf(
            ocr("First", 100f, true), ocr("paragraph", 134f), ocr("here", 168f),
            ocr("Second", 230f), ocr("paragraph", 264f),        // a blank line's worth of space above
        )
        assertEquals("First\nparagraph\nhere\n\nSecond\nparagraph", PdfPageText.format(lines, splitOnSizeChange = false))
    }

    @Test
    fun ocrLinesOfDifferentHeightsInOneBlockStayTogether() {
        val lines = listOf(Line("Tall line", 100f, 100f, 140f, true), Line("short", 100f, 144f, 166f))
        assertEquals("Tall line\nshort", PdfPageText.format(lines, splitOnSizeChange = false))
    }

    // ---- Line cleanup and readable text ----

    @Test
    fun cleanLineCollapsesBlanksAndDropsJunk() {
        assertEquals("a b c", PdfPageText.cleanLine("  a \t b  c  "))
        assertEquals("word", PdfPageText.cleanLine("w\u0000or�d"))
        assertEquals("", PdfPageText.cleanLine(" \u0003 "))
        assertEquals("😀 end", PdfPageText.cleanLine("😀  end"))
    }

    @Test
    fun readableCharsCountLettersAndDigitsOnly() {
        assertEquals(6, PdfPageText.readableChars("• abc - 123 …"))
        assertEquals(4, PdfPageText.readableChars("中文文本"))
        assertEquals("", PdfPageText.readableOrEmpty("• — ___ ..."))
        assertEquals("Page 2", PdfPageText.readableOrEmpty("Page 2"))
    }

    @Test
    fun garbledTextIsDetected() {
        assertTrue(PdfPageText.isGarbled("  a"))
        assertTrue(PdfPageText.isGarbled("\u0003\u0004\u0005\u0006"))
        assertTrue(PdfPageText.isGarbled("��� x"))
        assertFalse(PdfPageText.isGarbled("Normal text with a  bullet"))
        assertFalse(PdfPageText.isGarbled("中文文本"))
        assertFalse(PdfPageText.isGarbled(""))
    }

    // ---- Which pages are read with text recognition ----

    private val longText = "This page has a real text layer with plenty of words on it."

    @Test
    fun aPageThatDrewNothingIsBlankNotScanned() {
        assertFalse(PdfPageText.needsOcr("", drewContent = false, imageCoverage = 0f))
    }

    @Test
    fun aPageThatDrewSomethingButGaveNoTextIsScanned() {
        assertTrue(PdfPageText.needsOcr("", drewContent = true, imageCoverage = 1f))
        assertTrue(PdfPageText.needsOcr("", drewContent = true, imageCoverage = 0f))  // text drawn as outlines
        assertTrue(PdfPageText.needsOcr("12", drewContent = true, imageCoverage = 1f)) // only the page number
    }

    @Test
    fun aRealTextLayerIsEnough() {
        assertFalse(PdfPageText.needsOcr(longText, drewContent = true, imageCoverage = 0f))
        assertFalse(PdfPageText.needsOcr(longText, drewContent = true, imageCoverage = 0.3f))   // a photo
        assertFalse(PdfPageText.needsOcr(longText.repeat(5), drewContent = true, imageCoverage = 1f)) // searchable scan
    }

    @Test
    fun aFullPageImageWithOnlyAStampIsScanned() {
        assertTrue(PdfPageText.needsOcr("CONFIDENTIAL — internal use only", drewContent = true, imageCoverage = 0.9f))
    }

    @Test
    fun ocrReplacesTheLayerOnlyWhenItReadsClearlyMore() {
        assertTrue(PdfPageText.preferOcr("", "Any text"))
        assertTrue(PdfPageText.preferOcr("12", longText))
        assertFalse(PdfPageText.preferOcr("Annual Report", "Annual Rep0rt"))
        assertFalse(PdfPageText.preferOcr(longText, longText))
        assertFalse(PdfPageText.preferOcr("", ""))
        assertFalse(PdfPageText.preferOcr("12", " • "))
    }

    // ---- Rendering size and recogniser ----

    @Test
    fun ocrBitmapsAreBoundedOnTheLongSide() {
        assertEquals(BitmapSize(1413, 2000), PdfPageText.ocrBitmapSize(595, 842))      // A4 portrait
        assertEquals(BitmapSize(2000, 1413), PdfPageText.ocrBitmapSize(842, 595))      // A4 landscape
        assertEquals(BitmapSize(1415, 2000), PdfPageText.ocrBitmapSize(2384, 3370))    // A0 poster: scaled down
    }

    @Test
    fun smallPagesAreEnlargedAtMostFourTimes() {
        assertEquals(BitmapSize(1008, 576), PdfPageText.ocrBitmapSize(252, 144))       // business card
    }

    @Test
    fun aPageWithoutASizeIsNotRendered() {
        assertNull(PdfPageText.ocrBitmapSize(0, 842))
        assertNull(PdfPageText.ocrBitmapSize(595, -1))
    }

    @Test
    fun theRecogniserFollowsTheSourceLanguage() {
        assertEquals(OcrScript.CHINESE, PdfPageText.ocrScript("zh"))
        assertEquals(OcrScript.CHINESE, PdfPageText.ocrScript("zh-TW"))
        assertEquals(OcrScript.JAPANESE, PdfPageText.ocrScript("ja"))
        assertEquals(OcrScript.KOREAN, PdfPageText.ocrScript("KO"))
        assertEquals(OcrScript.LATIN, PdfPageText.ocrScript("en"))
        assertEquals(OcrScript.LATIN, PdfPageText.ocrScript("100"))     // Misc.defaultLanguage ("Detect")
        assertEquals(OcrScript.LATIN, PdfPageText.ocrScript(null))
    }

    @Test
    fun imageCoverageIsAShareOfThePage() {
        assertEquals(0.5f, PdfPageText.coverage(50f, 100f), 0.0001f)
        assertEquals(1f, PdfPageText.coverage(250f, 100f), 0.0001f)     // overlapping images
        assertEquals(0f, PdfPageText.coverage(50f, 0f), 0.0001f)
    }

    // ---- Title ----

    @Test
    fun titleIsTheFileNameWithoutPdf() {
        assertEquals("Contract 2024", PdfPageText.title("Contract 2024.pdf", null))
        assertEquals("Scan", PdfPageText.title("Scan.PDF", null))
        assertEquals("notes.v2", PdfPageText.title("notes.v2", null))
        assertEquals("report", PdfPageText.title(null, "primary:Download/report.pdf"))
        assertEquals(PdfPageText.FALLBACK_TITLE, PdfPageText.title(null, "1234"))
        assertEquals(PdfPageText.FALLBACK_TITLE, PdfPageText.title("  ", null))
        assertEquals(PdfPageText.FALLBACK_TITLE, PdfPageText.title(".pdf", null))
    }
}
