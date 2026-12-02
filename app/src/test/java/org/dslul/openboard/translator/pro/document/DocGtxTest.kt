package org.dslul.openboard.translator.pro.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

/** Reading gtx answers and mapping language codes. The bodies are real answers to harmless sample text. */
class DocGtxTest {

    private val supported = listOf("en", "fr", "de", "zh", "he", "hi", "ru", "ja", "id", "no", "tl", "pt")

    @Test
    fun parse_concatenatesSegments_andReadsDetectedLanguage() {
        val body = """[[["Bonjour le monde.\n","Hello world.\n",null,null,10,null,null,null,[[null,true]]],""" +
            """["Bonjour.","Good morning.",null,null,10]],null,"en",null,null,null,null,[]]"""
        assertEquals(DocGtxReply("Bonjour le monde.\nBonjour.", "en"), DocGtx.parse(body))
    }

    @Test
    fun parse_postAnswerWithConfidenceBlock() {
        val body = """[[["Bonjour le monde.\n","Hello world.\n",null,null,10,null,null,null,[[null,true]]],""" +
            """["Bonjour.","Good morning.",null,null,10]],null,"en",null,null,null,0.96721685,[],""" +
            """[["en"],null,[0.96721685],["en"]]]"""
        assertEquals(DocGtxReply("Bonjour le monde.\nBonjour.", "en"), DocGtx.parse(body))
    }

    @Test
    fun parse_skipsNullAndOddSegments() {
        val body = """[[[null,"x"],["a","x"],[],"junk",["b"]],null,"fr"]"""
        assertEquals(DocGtxReply("ab", "fr"), DocGtx.parse(body))
    }

    @Test
    fun parse_nullSegmentsMeansNothingTranslated() {
        assertEquals(DocGtxReply("", "en"), DocGtx.parse("""[null,null,"en"]"""))
    }

    @Test
    fun parse_noDetectedLanguage() {
        assertEquals(DocGtxReply("a", null), DocGtx.parse("""[[["a","b"]]]"""))
        assertEquals(DocGtxReply("a", null), DocGtx.parse("""[[["a","b"]],null,null]"""))
        assertEquals(DocGtxReply("a", null), DocGtx.parse("""[[["a","b"]],null,""]"""))
    }

    @Test
    fun parse_notGtxJson_givesNull() {
        assertNull(DocGtx.parse("<!DOCTYPE html><html><title>Error 400 (Bad Request)!!1</title></html>"))
        assertNull(DocGtx.parse(""))
        assertNull(DocGtx.parse("[]"))
        assertNull(DocGtx.parse("{}"))
        assertNull(DocGtx.parse("[\"text\"]"))
        assertNull(DocGtx.parse("[[[\"a\""))
    }

    @Test
    fun form_roundTripsAnyText() {
        val text = "Hello world.\nПривет & добро = 100% + 中文 😀"
        val form = DocGtx.form(text)
        assertTrue(form.startsWith("q="))
        assertEquals(text, URLDecoder.decode(form.removePrefix("q="), "UTF-8"))
    }

    @Test
    fun url_carriesLanguagesNotText() {
        assertEquals(
            "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=zh-CN&dt=t",
            DocGtx.url("auto", "zh-CN")
        )
    }

    @Test
    fun toWebCode_mapsAppCodes() {
        assertEquals("auto", DocGtx.toWebCode("100"))                 // Misc.defaultLanguage
        assertEquals("auto", DocGtx.toWebCode("auto"))
        assertEquals("zh-CN", DocGtx.toWebCode("zh"))
        assertEquals("iw", DocGtx.toWebCode("he"))
        assertEquals("fr", DocGtx.toWebCode("fr"))
    }

    @Test
    fun toAppCode_mapsDetectedCodes() {
        assertEquals("zh", DocGtx.toAppCode("zh-CN", supported))
        assertEquals("zh", DocGtx.toAppCode("zh-TW", supported))
        assertEquals("he", DocGtx.toAppCode("iw", supported))
        assertEquals("id", DocGtx.toAppCode("in", supported))
        assertEquals("no", DocGtx.toAppCode("nb", supported))
        assertEquals("tl", DocGtx.toAppCode("fil", supported))
        assertEquals("pt", DocGtx.toAppCode("pt_BR", supported))
        assertEquals("fr", DocGtx.toAppCode(" FR ", supported))
    }

    @Test
    fun toAppCode_rejectsUnknownUndeterminedAndRomanised() {
        assertNull(DocGtx.toAppCode(null, supported))
        assertNull(DocGtx.toAppCode("", supported))
        assertNull(DocGtx.toAppCode("und", supported))
        assertNull(DocGtx.toAppCode("auto", supported))
        assertNull(DocGtx.toAppCode("ja-Latn", supported))
        assertNull(DocGtx.toAppCode("xx", supported))
    }
}
