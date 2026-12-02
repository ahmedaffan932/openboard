package org.dslul.openboard.translator.pro.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class DocExportTest {

    private fun doc(title: String, vararg translated: String) = TranslatedDoc(
        id = "x",
        title = title,
        from = "en",
        to = "hi",
        pageCount = 3,
        pagesTranslated = 3,
        ocrPages = 0,
        createdAt = 0L,
        paragraphs = translated.mapIndexed { i, t -> DocParagraph(i + 1, "source $i", t) },
    )

    @Test
    fun text_titleFirstThenParagraphsSeparatedByBlankLines() {
        assertEquals(
            "Lease\n\nFirst paragraph.\n\nSecond paragraph.",
            DocExport.text(doc("Lease", "First paragraph.", "Second paragraph."))
        )
    }

    @Test
    fun text_trimsAndSkipsBlankParagraphs() {
        assertEquals(
            "Lease\n\nOne\n\nTwo",
            DocExport.text(doc("  Lease ", "  One\n", "   ", "", "Two"))
        )
    }

    @Test
    fun text_withoutTitleStartsWithTheFirstParagraph() {
        assertEquals("One\n\nTwo", DocExport.text(doc("", "One", "Two")))
    }

    @Test
    fun text_keepsLineBreaksInsideAParagraph() {
        assertEquals("T\n\nline one\nline two", DocExport.text(doc("T", "line one\nline two")))
    }

    @Test
    fun fileName_addsTheLanguageAndDropsTheOriginalExtension() {
        assertEquals("Lease (Hindi).pdf", DocExport.fileName("Lease.pdf", "Hindi", "Document", "pdf"))
        assertEquals("Lease (Hindi).txt", DocExport.fileName("Lease", "Hindi", "Document", "txt"))
    }

    @Test
    fun fileName_removesCharactersFileSystemsRefuse() {
        assertEquals("a b c d e (Hindi).pdf", DocExport.fileName("a/b\\c:d*e?", "Hindi", "Document", "pdf"))
        assertEquals("Q1 report (Hindi).pdf", DocExport.fileName("Q1\n\"report\"", "Hindi", "Document", "pdf"))
    }

    @Test
    fun fileName_fallsBackWhenTheTitleIsEmpty() {
        assertEquals("Document (Hindi).pdf", DocExport.fileName("  ", "Hindi", "Document", "pdf"))
        assertEquals("Document (Hindi).pdf", DocExport.fileName("???", "Hindi", "Document", "pdf"))
    }

    @Test
    fun fileName_withoutLanguage() {
        assertEquals("Lease.pdf", DocExport.fileName("Lease", "", "Document", "pdf"))
    }

    @Test
    fun fileName_capsVeryLongTitles() {
        val name = DocExport.fileName("x".repeat(300), "Hindi", "Document", "pdf")
        assertEquals("x".repeat(80) + " (Hindi).pdf", name)
    }

    @Test
    fun linesThatFit_takesWholeLinesOnly() {
        // Four lines of 20 points: tops 0, 20, 40, 60, bottom 80.
        val tops = intArrayOf(0, 20, 40, 60, 80)
        assertEquals(2, DocExport.linesThatFit(tops, 0, 45))
        assertEquals(4, DocExport.linesThatFit(tops, 0, 80))
        assertEquals(4, DocExport.linesThatFit(tops, 0, 500))
    }

    @Test
    fun linesThatFit_fromALaterLine() {
        val tops = intArrayOf(0, 20, 40, 60, 80)
        assertEquals(3, DocExport.linesThatFit(tops, 2, 20))
        assertEquals(4, DocExport.linesThatFit(tops, 2, 40))
    }

    @Test
    fun linesThatFit_returnsTheStartWhenNoLineFits() {
        val tops = intArrayOf(0, 20, 40)
        assertEquals(0, DocExport.linesThatFit(tops, 0, 19))
        assertEquals(1, DocExport.linesThatFit(tops, 1, 0))
    }

    @Test
    fun isRtl() {
        assertTrue(DocExport.isRtl("ar"))
        assertTrue(DocExport.isRtl("fa"))
        assertTrue(DocExport.isRtl("he"))
        assertTrue(DocExport.isRtl("ur"))
        assertFalse(DocExport.isRtl("hi"))
        assertFalse(DocExport.isRtl("en"))
        assertFalse(DocExport.isRtl("100"))
    }

    @Test
    fun analyticsReason_namesEachError() {
        assertEquals("too_large", DocAnalytics.reason(DocError.TooLarge(50)))
        assertEquals("password", DocAnalytics.reason(DocError.PasswordProtected()))
        assertEquals("unreadable", DocAnalytics.reason(DocError.Unreadable()))
        assertEquals("no_text", DocAnalytics.reason(DocError.NoText()))
        assertEquals("offline", DocAnalytics.reason(DocError.Offline()))
        assertEquals("failed", DocAnalytics.reason(DocError.TranslateFailed()))
        assertEquals("cancelled", DocAnalytics.reason(CancellationException()))
        assertEquals("error", DocAnalytics.reason(IllegalStateException()))
    }
}
