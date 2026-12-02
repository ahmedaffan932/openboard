package org.dslul.openboard.translator.pro.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DocumentStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun dir(): File = File(tmp.root, "documents")

    private fun doc(id: String, createdAt: Long, title: String = "Report $id") = TranslatedDoc(
        id = id,
        title = title,
        from = "en",
        to = "ar",
        pageCount = 12,
        pagesTranslated = 5,
        ocrPages = 2,
        createdAt = createdAt,
        paragraphs = listOf(
            DocParagraph(1, "Hello \"world\"\nsecond line", "مرحبا بالعالم"),
            DocParagraph(2, "Price: 5 €, ü ñ 中文", "السعر: 5 يورو"),
            DocParagraph(2, "", ""),
        ),
    )

    @Test
    fun saveThenLoad_roundTripsEveryField() {
        val d = doc("a1", 1000L)
        DocumentStore.save(dir(), d)
        assertEquals(d, DocumentStore.load(dir(), "a1"))
    }

    @Test
    fun save_replacesADocumentWithTheSameId() {
        DocumentStore.save(dir(), doc("a1", 1000L, title = "Old"))
        DocumentStore.save(dir(), doc("a1", 2000L, title = "New"))
        assertEquals("New", DocumentStore.load(dir(), "a1")!!.title)
        assertEquals(1, DocumentStore.list(dir()).size)
    }

    @Test
    fun save_leavesNoTempFiles() {
        DocumentStore.save(dir(), doc("a1", 1000L))
        assertEquals(listOf("a1.json"), dir().list()!!.toList())
    }

    @Test
    fun list_isNewestFirstAndCarriesTheMetadata() {
        DocumentStore.save(dir(), doc("old", 1000L))
        DocumentStore.save(dir(), doc("new", 3000L))
        DocumentStore.save(dir(), doc("mid", 2000L))
        val list = DocumentStore.list(dir())
        assertEquals(listOf("new", "mid", "old"), list.map { it.id })
        assertEquals(DocMeta("new", "Report new", "en", "ar", 12, 5, 2, 3000L), list[0])
    }

    @Test
    fun list_ofAMissingFolderIsEmpty() {
        assertTrue(DocumentStore.list(dir()).isEmpty())
    }

    @Test
    fun list_skipsUnreadableFiles() {
        DocumentStore.save(dir(), doc("good", 1000L))
        File(dir(), "broken.json").writeText("{ not json")
        assertEquals(listOf("good"), DocumentStore.list(dir()).map { it.id })
    }

    @Test
    fun save_keepsOnlyTheNewestThirty() {
        for (i in 1..32) DocumentStore.save(dir(), doc("d$i", i * 10L))
        val ids = DocumentStore.list(dir()).map { it.id }
        assertEquals(DocumentStore.MAX_DOCS, ids.size)
        assertFalse("d1" in ids)
        assertFalse("d2" in ids)
        assertTrue("d3" in ids)
        assertTrue("d32" in ids)
        assertNull(DocumentStore.load(dir(), "d1"))
    }

    @Test
    fun toPrune_dropsTheOldest() {
        val metas = listOf(3000L, 1000L, 2000L).mapIndexed { i, t -> DocMeta("m$i", "", "en", "hi", 1, 1, 0, t) }
        assertEquals(listOf("m1"), DocumentStore.toPrune(metas, 2).map { it.id })
        assertTrue(DocumentStore.toPrune(metas, 3).isEmpty())
    }

    @Test
    fun delete_removesTheDocument() {
        DocumentStore.save(dir(), doc("a1", 1000L))
        assertTrue(DocumentStore.delete(dir(), "a1"))
        assertNull(DocumentStore.load(dir(), "a1"))
        assertFalse(DocumentStore.delete(dir(), "a1"))
    }

    @Test
    fun idsThatCouldLeaveTheFolderAreRefused() {
        File(tmp.root, "secret.json").writeText("{}")
        assertNull(DocumentStore.load(dir(), "../secret"))
        assertFalse(DocumentStore.delete(dir(), "../secret"))
        assertTrue(File(tmp.root, "secret.json").exists())
    }

    @Test
    fun load_ofAMissingDocumentIsNull() {
        assertNull(DocumentStore.load(dir(), "nope"))
    }

    @Test
    fun newId_isAValidId() {
        val id = DocumentStore.newId()
        DocumentStore.save(dir(), doc(id, 1L))
        assertEquals(id, DocumentStore.load(dir(), id)!!.id)
    }
}
