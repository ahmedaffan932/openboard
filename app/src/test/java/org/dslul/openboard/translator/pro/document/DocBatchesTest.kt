package org.dslul.openboard.translator.pro.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder
import kotlin.random.Random

/** Batching for the online endpoint: limits hold, nothing is lost, and answers map back to the right piece. */
class DocBatchesTest {

    private val alphabet = "abcdefghij ABC.,;:!?-_*'\"()0123456789éüßжщдह्िन्दी中文字日本語カタカナ한국어ไทย😀𠮟 "

    private fun randomText(random: Random, length: Int): String {
        val sb = StringBuilder()
        while (sb.length < length) {
            val cp = alphabet.codePointAt(random.nextInt(alphabet.length).let { i ->
                if (Character.isLowSurrogate(alphabet[i])) i - 1 else i
            })
            sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    // --- encodedLength ---

    @Test
    fun encodedLength_matchesUrlEncoder() {
        val random = Random(7)
        repeat(300) {
            val s = randomText(random, random.nextInt(0, 200))
            assertEquals(s, URLEncoder.encode(s, "UTF-8").length, DocBatches.encodedLength(s))
        }
        for (s in listOf("", " ", "a b", "%", "+", "\n", "Привет", "नमस्ते", "日本語", "😀", "a.b-c*d_e~")) {
            assertEquals(s, URLEncoder.encode(s, "UTF-8").length, DocBatches.encodedLength(s))
        }
    }

    // --- cut ---

    private fun checkCut(text: String, maxChars: Int, maxEncoded: Int): List<String> {
        val parts = DocBatches.cut(text, maxChars, maxEncoded)
        assertEquals("lossless", text, parts.joinToString(""))
        parts.forEach { p ->
            assertTrue("non-empty", p.isNotEmpty())
            assertTrue("${p.length} chars > $maxChars", p.length <= maxChars)
            assertTrue("encoded ${DocBatches.encodedLength(p)} > $maxEncoded", DocBatches.encodedLength(p) <= maxEncoded)
            assertFalse("ends inside a surrogate pair", Character.isHighSurrogate(p.last()))
            assertFalse("starts inside a surrogate pair", Character.isLowSurrogate(p.first()))
        }
        return parts
    }

    @Test
    fun cut_shortTextIsOnePiece() {
        assertEquals(listOf("Hello world."), checkCut("Hello world.", 4_000, 18_000))
    }

    @Test
    fun cut_prefersSentenceBoundary() {
        val text = "First sentence here. Second sentence is here. Third one."
        val parts = checkCut(text, 50, 10_000)
        assertEquals("First sentence here. Second sentence is here. ", parts[0])
    }

    @Test
    fun cut_fallsBackToWordBoundary_withoutSentences() {
        val text = List(50) { "word$it" }.joinToString(" ")
        val parts = checkCut(text, 40, 10_000)
        assertTrue(parts.size > 1)
        // No word is split in the middle: every cut is next to a space.
        var offset = 0
        parts.dropLast(1).forEach { p ->
            offset += p.length
            assertTrue("'$p'", text[offset - 1] == ' ' || text[offset] == ' ')
        }
    }

    @Test
    fun cut_noBoundaryAtAll_cutsBetweenCharacters() {
        val text = "x".repeat(1_000)
        val parts = checkCut(text, 300, 10_000)
        assertEquals(4, parts.size)
    }

    @Test
    fun cut_cjkParagraphLimitedByEncodedSize() {
        val text = "これは長い文章です。".repeat(500)                     // 5,000 chars, 9 encoded bytes each
        val parts = checkCut(text, 4_000, 18_000)
        assertTrue(parts.size >= 3)
        parts.forEach { assertTrue(it.length <= 2_000) }
    }

    @Test
    fun cut_hindiAndRussian() {
        checkCut("यह एक लंबा वाक्य है। ".repeat(400), 4_000, 18_000)
        checkCut("Это длинное предложение. ".repeat(400), 4_000, 18_000)
    }

    @Test
    fun cut_neverSplitsSurrogatePairs() {
        val emoji = String(Character.toChars(0x1F600))
        checkCut(emoji.repeat(500), 11, 1_000)                        // odd limit lands inside a pair
        checkCut(("a" + emoji).repeat(300), 10, 10_000)
    }

    @Test
    fun cut_randomInputsKeepTheContract() {
        val random = Random(42)
        repeat(200) {
            val text = randomText(random, random.nextInt(1, 3_000))
            checkCut(text, random.nextInt(2, 500), random.nextInt(12, 3_000))
        }
    }

    // --- pieces and batches ---

    private fun checkBatches(paragraphs: List<String>, maxChars: Int, maxEncoded: Int, maxPieces: Int = 40) {
        val pieces = DocBatches.pieces(paragraphs, maxChars, maxEncoded)
        val batches = DocBatches.batches(pieces, maxChars, maxEncoded, maxPieces)
        assertEquals("batches keep every piece in order", pieces, batches.flatten())
        assertEquals("every paragraph has pieces", paragraphs.indices.toList(), pieces.map { it.paragraph }.distinct())
        assertEquals("piece paragraphs are in order", pieces.map { it.paragraph }.sorted(), pieces.map { it.paragraph })
        pieces.forEach { p ->
            assertTrue(p.text.isNotBlank())
            assertEquals(p.text.trim(), p.text)
        }
        batches.forEach { b ->
            assertTrue(b.isNotEmpty())
            assertTrue(b.size <= maxPieces)
            val text = DocBatches.requestText(b)
            assertTrue("${text.length} chars", text.length <= maxChars)
            assertTrue("${URLEncoder.encode(text, "UTF-8").length} encoded", URLEncoder.encode(text, "UTF-8").length <= maxEncoded)
            assertEquals("one line per piece", b.size, text.split('\n').size)
        }
        // The pieces of each paragraph give the paragraph back (spacing aside).
        paragraphs.forEachIndexed { i, p ->
            val joined = pieces.filter { it.paragraph == i }.joinToString("") { it.text }
            assertEquals(p.filterNot { it.isWhitespace() }, joined.filterNot { it.isWhitespace() })
        }
    }

    @Test
    fun batches_smallParagraphsShareARequest() {
        val paragraphs = List(10) { "Paragraph number $it." }
        val batches = DocBatches.batches(DocBatches.pieces(paragraphs))
        assertEquals(1, batches.size)
        checkBatches(paragraphs, 4_000, 18_000)
    }

    @Test
    fun batches_respectCharLimit() {
        val paragraphs = List(30) { "Sentence number $it is here. ".repeat(10).trim() }   // ~290 chars each
        val batches = DocBatches.batches(DocBatches.pieces(paragraphs, 1_000, 18_000), 1_000, 18_000)
        assertTrue(batches.size >= 9)
        checkBatches(paragraphs, 1_000, 18_000)
    }

    @Test
    fun batches_respectPieceCountLimit() {
        val paragraphs = List(100) { "p$it" }
        val batches = DocBatches.batches(DocBatches.pieces(paragraphs), 4_000, 18_000, 40)
        assertEquals(listOf(40, 40, 20), batches.map { it.size })
        checkBatches(paragraphs, 4_000, 18_000, 40)
    }

    @Test
    fun batches_oversizedSingleParagraph_isCutAcrossRequests() {
        val big = "This sentence is part of one huge paragraph. ".repeat(300).trim()   // ~13,500 chars
        val paragraphs = listOf("Before.", big, "After.")
        val pieces = DocBatches.pieces(paragraphs)
        assertTrue(pieces.count { it.paragraph == 1 } >= 4)
        checkBatches(paragraphs, 4_000, 18_000)
    }

    @Test
    fun batches_nonLatinScriptsStayWithinEncodedLimit() {
        val ru = List(40) { "Это предложение номер $it, и оно довольно длинное." }
        val hi = List(40) { "यह वाक्य संख्या $it है और यह काफी लंबा है।" }
        val zh = List(40) { "这是第${it}个句子，它相当长，用于测试。" }
        checkBatches(ru, 4_000, 18_000)
        checkBatches(hi, 4_000, 18_000)
        checkBatches(zh, 4_000, 18_000)
        checkBatches(listOf("这是一个很长的段落。".repeat(1_000)), 4_000, 18_000)
    }

    @Test
    fun batches_randomDocumentsKeepTheContract() {
        val random = Random(3)
        repeat(100) {
            val paragraphs = List(random.nextInt(1, 60)) {
                randomText(random, random.nextInt(1, 1_500)).let(DocParagraphs::collapseSpaces).trim().ifEmpty { "x" }
            }
            checkBatches(paragraphs, random.nextInt(50, 4_000), random.nextInt(200, 18_000), random.nextInt(1, 50))
        }
    }

    @Test
    fun batches_emptyInput() {
        assertTrue(DocBatches.batches(DocBatches.pieces(emptyList())).isEmpty())
    }

    // --- splitting answers back ---

    @Test
    fun splitResult_oneLinePerPiece() {
        assertEquals(listOf("a", "b", "c"), DocBatches.splitResult("a\nb\nc", 3))
        assertEquals(listOf("a", "b", "c"), DocBatches.splitResult(" a \r\nb\nc ", 3))
    }

    @Test
    fun splitResult_ignoresBlankLinesTheTranslatorAdded() {
        assertEquals(listOf("a", "b"), DocBatches.splitResult("a\n\nb\n", 2))
    }

    @Test
    fun splitResult_wrongCount_givesNull() {
        assertNull(DocBatches.splitResult("a b", 2))                       // lines merged
        assertNull(DocBatches.splitResult("a\nb\nc", 2))                   // a line split in two
        assertNull(DocBatches.splitResult("", 2))
    }

    @Test
    fun splitResult_singlePieceTakesEverything() {
        assertEquals(listOf("a b"), DocBatches.splitResult("a\nb", 1))
        assertEquals(listOf("你好世界"), DocBatches.splitResult("你好\n世界", 1))
        assertEquals(listOf(""), DocBatches.splitResult("", 1))
    }

    // --- assembling paragraphs ---

    @Test
    fun assemble_joinsPiecesOfCutParagraphs() {
        val pieces = listOf(DocPiece(0, "A"), DocPiece(1, "B1"), DocPiece(1, "B2"), DocPiece(2, "C"))
        assertEquals(
            listOf("a", "b1 b2", "c"),
            DocBatches.assemble(3, pieces, listOf("a", "b1", "b2", "c"))
        )
        assertEquals(
            listOf("一二"),
            DocBatches.assemble(1, listOf(DocPiece(0, "x"), DocPiece(0, "y")), listOf("一", "二"))
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun assemble_rejectsMissingTranslation() {
        DocBatches.assemble(1, listOf(DocPiece(0, "x"), DocPiece(0, "y")), listOf("only one"))
    }

    @Test
    fun roundTrip_identityTranslation_givesParagraphsBack() {
        val random = Random(11)
        repeat(50) {
            val paragraphs = List(random.nextInt(1, 40)) {
                DocParagraphs.reflow(listOf(randomText(random, random.nextInt(1, 6_000)))).ifEmpty { "x" }
            }
            val pieces = DocBatches.pieces(paragraphs)
            val batches = DocBatches.batches(pieces)
            val translations = batches.flatMap { b ->
                DocBatches.splitResult(DocBatches.requestText(b), b.size)!!
            }
            val back = DocBatches.assemble(paragraphs.size, pieces, translations)
            assertEquals(paragraphs.size, back.size)
            paragraphs.forEachIndexed { i, p ->
                assertEquals(p.filterNot { it.isWhitespace() }, back[i].filterNot { it.isWhitespace() })
            }
        }
    }
}
