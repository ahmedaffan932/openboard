package org.dslul.openboard.translator.pro.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Page text -> paragraphs: split on blank lines, lines reflowed into one, page numbers kept. */
class DocParagraphsTest {

    @Test
    fun split_blankLineSeparatesParagraphs_linesAreJoinedWithSpaces() {
        val page = "The museum opens at\nnine and closes\nat five.\n\nTickets are sold\nat the door."
        assertEquals(
            listOf("The museum opens at nine and closes at five.", "Tickets are sold at the door."),
            DocParagraphs.split(page)
        )
    }

    @Test
    fun split_whitespaceOnlyLineIsABlankLine() {
        assertEquals(listOf("a", "b"), DocParagraphs.split("a\n   \t\nb"))
        assertEquals(listOf("a", "b"), DocParagraphs.split("a\n 　\nb"))
    }

    @Test
    fun split_manyBlankLinesAndEdges_giveNoEmptyParagraphs() {
        assertEquals(listOf("a", "b"), DocParagraphs.split("\n\n\na\n\n\n\n\nb\n\n"))
    }

    @Test
    fun split_emptyOrBlankPage_givesNoParagraphs() {
        assertTrue(DocParagraphs.split("").isEmpty())
        assertTrue(DocParagraphs.split("   ").isEmpty())
        assertTrue(DocParagraphs.split("\n\n \n\t\n").isEmpty())
    }

    @Test
    fun split_windowsLineEndings() {
        assertEquals(listOf("one two", "three"), DocParagraphs.split("one\r\ntwo\r\n\r\nthree"))
        assertEquals(listOf("one two", "three"), DocParagraphs.split("one\rtwo\r\rthree"))
    }

    @Test
    fun reflow_rejoinsHyphenatedWord_whenNextLineStartsLowercase() {
        assertEquals(
            "Please read the translation carefully.",
            DocParagraphs.reflow(listOf("Please read the transla-", "tion carefully."))
        )
        assertEquals("Übersetzung", DocParagraphs.reflow(listOf("Überset-", "zung")))
        assertEquals("перевод", DocParagraphs.reflow(listOf("пере-", "вод")))
        assertEquals("hyphenation", DocParagraphs.reflow(listOf("hyphen­", "ation")))
        assertEquals("hyphenation", DocParagraphs.reflow(listOf("hyphen‐", "ation")))
    }

    @Test
    fun reflow_keepsHyphen_beforeCapitalOrNumber_orAfterNonLetter() {
        assertEquals("North- South", DocParagraphs.reflow(listOf("North-", "South")))
        assertEquals("pages 10- 12", DocParagraphs.reflow(listOf("pages 10-", "12")))
        assertEquals("apples - pears", DocParagraphs.reflow(listOf("apples -", "pears")))
        assertEquals("- item", DocParagraphs.reflow(listOf("-", "item")))
    }

    @Test
    fun reflow_cjkAndThai_joinWithoutSpace() {
        assertEquals("今日は良い天気です。", DocParagraphs.reflow(listOf("今日は良い", "天気です。")))
        assertEquals("我们使用这个文件。", DocParagraphs.reflow(listOf("我们使用", "这个文件。")))
        assertEquals("「こんにちは」と言った。", DocParagraphs.reflow(listOf("「こんにちは」", "と言った。")))
        assertEquals("ภาษาไทยไม่มีช่องว่าง", DocParagraphs.reflow(listOf("ภาษาไทย", "ไม่มีช่องว่าง")))
        // Full stop "。" and the long-vowel mark "ー" are COMMON script; still no space.
        assertEquals("終わり。次", DocParagraphs.reflow(listOf("終わり。", "次")))
        assertEquals("コーヒー", DocParagraphs.reflow(listOf("コー", "ヒー")))
    }

    @Test
    fun reflow_cjkNextToLatin_joinsWithoutSpace() {
        assertEquals("使用PDF文件", DocParagraphs.reflow(listOf("使用", "PDF文件")))
        assertEquals("PDFを開く", DocParagraphs.reflow(listOf("PDF", "を開く")))
    }

    @Test
    fun reflow_koreanUsesSpaces() {
        assertEquals("안녕하세요 반갑습니다", DocParagraphs.reflow(listOf("안녕하세요", "반갑습니다")))
    }

    @Test
    fun reflow_hindiAndArabicUseSpaces() {
        assertEquals("नमस्ते दुनिया", DocParagraphs.reflow(listOf("नमस्ते", "दुनिया")))
        assertEquals("مرحبا بالعالم", DocParagraphs.reflow(listOf("مرحبا", "بالعالم")))
    }

    @Test
    fun reflow_collapsesRunsOfSpacesAndTrims() {
        assertEquals("a b c d", DocParagraphs.reflow(listOf("  a   b\t\tc ", "   d  ")))
        assertEquals("a b", DocParagraphs.reflow(listOf("a   b")))
        assertEquals("a b", DocParagraphs.reflow(listOf("  a ", "", "   ", " b")))
    }

    @Test
    fun reflow_supplementaryHanCharacters() {
        // U+20B9F, a Han character outside the BMP (a surrogate pair in UTF-16).
        val han = String(Character.toChars(0x20B9F))
        assertEquals("$han$han", DocParagraphs.reflow(listOf(han, han)))
    }

    @Test
    fun of_keepsPageNumbersAndOrder_emptyPagesGiveNothing() {
        val content = DocContent(
            title = "t",
            pageCount = 4,
            pages = listOf(
                DocPage(1, "First page\nline two.\n\nSecond para.", ocr = false),
                DocPage(2, "", ocr = false),
                DocPage(3, "  \n\n ", ocr = true),
                DocPage(4, "Last page.", ocr = true),
            )
        )
        assertEquals(
            listOf(
                DocSourceParagraph(1, "First page line two."),
                DocSourceParagraph(1, "Second para."),
                DocSourceParagraph(4, "Last page."),
            ),
            DocParagraphs.of(content)
        )
    }

    @Test
    fun of_noParagraphIsBlankOrMultiline() {
        val pages = (1..20).map { n ->
            DocPage(n, List(n % 5) { "Line $it of page $n\nmore text\r\n\n\n" }.joinToString("") + "  \n", ocr = false)
        }
        val paragraphs = DocParagraphs.of(DocContent("t", 20, pages))
        assertTrue(paragraphs.isNotEmpty())
        paragraphs.forEach { p ->
            assertFalse(p.text.isBlank())
            assertFalse(p.text.contains('\n'))
            assertFalse(p.text.contains('\r'))
            assertFalse(p.text.contains("  "))
            assertEquals(p.text.trim(), p.text)
        }
        assertEquals(paragraphs.map { it.page }.sorted(), paragraphs.map { it.page })
    }

    @Test
    fun join_spaceOrNothing() {
        assertEquals("Hello world", DocParagraphs.join("Hello", "world"))
        assertEquals("你好世界", DocParagraphs.join("你好", "世界"))
        assertEquals("world", DocParagraphs.join("", "world"))
        assertEquals("Hello", DocParagraphs.join("Hello", ""))
    }

    @Test
    fun sample_prefersLongerParagraphs_andIsCapped() {
        val paragraphs = listOf("Title", "12", "This is a long enough paragraph of text.", "Another long paragraph here.")
        assertEquals(
            "This is a long enough paragraph of text.\nAnother long paragraph here.",
            DocParagraphs.sample(paragraphs)
        )
        assertEquals("Title\n12", DocParagraphs.sample(listOf("Title", "12")))
        val long = List(100) { "word ".repeat(10) }
        assertEquals(50, DocParagraphs.sample(long, 50).length)
    }

    @Test
    fun sample_neverEndsInsideSurrogatePair() {
        val emoji = String(Character.toChars(0x1F600))
        val text = "a" + emoji.repeat(20)
        val s = DocParagraphs.sample(listOf(text), 4)                // "a" + high surrogate would be 2 chars in
        assertFalse(Character.isHighSurrogate(s.last()))
        assertEquals("a$emoji", s)
    }
}
