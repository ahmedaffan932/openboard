package org.dslul.openboard.translator.pro.document

import android.content.Context
import androidx.annotation.WorkerThread
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** A saved translation without its paragraphs: what the My documents list shows. */
data class DocMeta(
    val id: String,
    val title: String,
    val from: String,
    val to: String,
    val pageCount: Int,
    val pagesTranslated: Int,
    val ocrPages: Int,
    val createdAt: Long,
)

/**
 * My documents: each finished translation is one JSON file in files/documents/<id>.json, newest
 * [MAX_DOCS] kept.
 *
 * The JSON is written and read by hand with Gson's streaming classes rather than by reflection, so
 * R8 renaming fields can't make saved documents unreadable after an update, and so the metadata can
 * be written first: [list] reads only the top of each file and stops at the paragraphs, which keeps
 * the list cheap even with 30 fifty-page documents. Files are written to a temp file and moved into
 * place, so a crash mid-write never leaves a half document.
 *
 * Every function does file I/O: call it off the main thread.
 */
object DocumentStore {
    const val MAX_DOCS = 30

    private const val DIR = "documents"
    private const val EXT = ".json"
    private const val TMP = ".tmp"
    private const val FORMAT = 1
    private val ID = Regex("[A-Za-z0-9-]{1,64}")
    private val lock = Any()

    fun dir(context: Context): File = File(context.filesDir, DIR)

    fun newId(): String = UUID.randomUUID().toString()

    @WorkerThread
    fun save(context: Context, doc: TranslatedDoc) = save(dir(context), doc)

    @WorkerThread
    fun load(context: Context, id: String): TranslatedDoc? = load(dir(context), id)

    @WorkerThread
    fun list(context: Context): List<DocMeta> = list(dir(context))

    @WorkerThread
    fun delete(context: Context, id: String): Boolean = delete(dir(context), id)

    // --- On a plain directory (unit-tested) -----------------------------------------------------

    /** Saves [doc] (replacing one with the same id), then drops the oldest beyond [MAX_DOCS]. */
    @Throws(IOException::class)
    fun save(dir: File, doc: TranslatedDoc) {
        require(ID.matches(doc.id)) { "Bad document id" }
        synchronized(lock) {
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create $dir")
            val tmp = File(dir, doc.id + TMP)
            val out = FileOutputStream(tmp)
            try {
                val writer = JsonWriter(BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8)))
                write(writer, doc)
                writer.flush()
                out.fd.sync()
                writer.close()
            } catch (e: Exception) {
                out.close()
                tmp.delete()
                throw e
            }
            Files.move(
                tmp.toPath(), file(dir, doc.id).toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
            prune(dir)
        }
    }

    /** The whole document, or null when it is gone or unreadable. */
    fun load(dir: File, id: String): TranslatedDoc? {
        if (!ID.matches(id)) return null
        val f = file(dir, id)
        if (!f.isFile) return null
        return try {
            reader(f).use { readDoc(it) }
        } catch (e: Exception) {
            null
        }
    }

    /** Every saved document, newest first. Unreadable files are skipped. */
    fun list(dir: File): List<DocMeta> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(EXT) } ?: return emptyList()
        return files.mapNotNull { f ->
            try {
                reader(f).use { readMeta(it) }
            } catch (e: Exception) {
                null
            }
        }.sortedByDescending { it.createdAt }
    }

    fun delete(dir: File, id: String): Boolean {
        if (!ID.matches(id)) return false
        synchronized(lock) {
            return file(dir, id).delete()
        }
    }

    /** The documents to drop so that at most [max] remain: the oldest ones. */
    fun toPrune(docs: List<DocMeta>, max: Int): List<DocMeta> =
        docs.sortedByDescending { it.createdAt }.drop(max.coerceAtLeast(0))

    private fun prune(dir: File) {
        for (doc in toPrune(list(dir), MAX_DOCS)) file(dir, doc.id).delete()
        // Left by a write that never finished (the process died before the move).
        dir.listFiles { f -> f.name.endsWith(TMP) }?.forEach { it.delete() }
    }

    private fun file(dir: File, id: String) = File(dir, id + EXT)

    private fun reader(f: File) = JsonReader(BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)))

    // --- JSON ------------------------------------------------------------------------------------

    /** Metadata first, paragraphs last: [readMeta] relies on this order. */
    private fun write(w: JsonWriter, doc: TranslatedDoc) {
        w.beginObject()
        w.name("format").value(FORMAT.toLong())
        w.name("id").value(doc.id)
        w.name("title").value(doc.title)
        w.name("from").value(doc.from)
        w.name("to").value(doc.to)
        w.name("pageCount").value(doc.pageCount.toLong())
        w.name("pagesTranslated").value(doc.pagesTranslated.toLong())
        w.name("ocrPages").value(doc.ocrPages.toLong())
        w.name("createdAt").value(doc.createdAt)
        w.name("paragraphs").beginArray()
        for (p in doc.paragraphs) {
            w.beginObject()
            w.name("page").value(p.page.toLong())
            w.name("source").value(p.source)
            w.name("translated").value(p.translated)
            w.endObject()
        }
        w.endArray()
        w.endObject()
    }

    private class Fields {
        var id = ""
        var title = ""
        var from = ""
        var to = ""
        var pageCount = 0
        var pagesTranslated = 0
        var ocrPages = 0
        var createdAt = 0L
        var paragraphs: List<DocParagraph>? = null

        fun meta(): DocMeta? = if (id.isEmpty()) null else
            DocMeta(id, title, from, to, pageCount, pagesTranslated, ocrPages, createdAt)
    }

    private fun readMeta(r: JsonReader): DocMeta? = readFields(r, metaOnly = true).meta()

    private fun readDoc(r: JsonReader): TranslatedDoc? {
        val f = readFields(r, metaOnly = false)
        val paragraphs = f.paragraphs ?: return null
        if (f.id.isEmpty()) return null
        return TranslatedDoc(f.id, f.title, f.from, f.to, f.pageCount, f.pagesTranslated, f.ocrPages, f.createdAt, paragraphs)
    }

    private fun readFields(r: JsonReader, metaOnly: Boolean): Fields {
        val f = Fields()
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "id" -> f.id = string(r)
                "title" -> f.title = string(r)
                "from" -> f.from = string(r)
                "to" -> f.to = string(r)
                "pageCount" -> f.pageCount = r.nextInt()
                "pagesTranslated" -> f.pagesTranslated = r.nextInt()
                "ocrPages" -> f.ocrPages = r.nextInt()
                "createdAt" -> f.createdAt = r.nextLong()
                "paragraphs" -> {
                    if (metaOnly) return f
                    f.paragraphs = readParagraphs(r)
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
        return f
    }

    private fun readParagraphs(r: JsonReader): List<DocParagraph> {
        val list = ArrayList<DocParagraph>()
        r.beginArray()
        while (r.hasNext()) {
            var page = 0
            var source = ""
            var translated = ""
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "page" -> page = r.nextInt()
                    "source" -> source = string(r)
                    "translated" -> translated = string(r)
                    else -> r.skipValue()
                }
            }
            r.endObject()
            list += DocParagraph(page, source, translated)
        }
        r.endArray()
        return list
    }

    private fun string(r: JsonReader): String =
        if (r.peek() == JsonToken.NULL) {
            r.nextNull()
            ""
        } else r.nextString()
}
