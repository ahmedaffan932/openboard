package org.dslul.openboard.translator.pro.document

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.WorkerThread
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import com.tom_roush.pdfbox.util.Matrix
import com.tom_roush.pdfbox.util.Vector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.Writer
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads a picked PDF for the Document Translator, straight from its content Uri. The text layer comes from
 * PdfBox-Android (Apache-2.0, pure Java); pages that only carry a picture of their text (scans, text drawn as
 * outlines) are rendered and read with ML Kit text recognition by [PdfPageOcr]. Page text is in the DocPage.text
 * format described in [PdfPageText].
 *
 * Nothing here logs: document text and file names must not reach release logs.
 */
object PdfTextReader {

    const val MAX_PDF_MB = 50

    private const val MB = 1024L * 1024L

    /**
     * PdfBox copies the stream into a scratch buffer: up to [MAIN_MEMORY_BYTES] on the heap, the rest in a temp
     * file in cacheDir that closing the document deletes. The headroom over [MAX_PDF_MB] is for decoded streams,
     * which use the same buffer; over [SCRATCH_MAX_BYTES] PdfBox fails instead of filling the cache.
     */
    private const val MAIN_MEMORY_BYTES = 8 * MB
    private const val SCRATCH_MAX_BYTES = 4 * MAX_PDF_MB * MB

    private var pdfBoxReady = false

    /** File name without ".pdf" for the document title (a generic fallback when the provider has none). */
    fun displayName(context: Context, uri: Uri): String {
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (col >= 0 && c.moveToFirst() && !c.isNull(col)) c.getString(col) else null
            }
        }.getOrNull()
        return PdfPageText.title(name, uri.lastPathSegment)
    }

    /** Page count without extracting text. Call off the main thread. Throws DocError (TooLarge, PasswordProtected, Unreadable). */
    @WorkerThread
    fun pageCount(context: Context, uri: Uri): Int {
        val app = context.applicationContext
        val count = withDocErrors(isActive = { true }) { load(app, uri) { true }.use { it.numberOfPages } }
        if (count <= 0) throw DocError.Unreadable()
        return count
    }

    /**
     * Reads pages 1..min(maxPages, pageCount) and returns them in a DocContent (title = displayName).
     * Runs on Dispatchers.IO itself; cancellable (stops promptly when the calling coroutine is cancelled).
     * progress.onProgress(pagesDone, pagesToRead) after each page, on a background thread. Text-layer pages finish
     * first and pages read with text recognition after them, so pagesDone counts finished pages, not page numbers.
     * Throws DocError: TooLarge, PasswordProtected, Unreadable, NoText (no page read gave any text).
     */
    suspend fun read(
        context: Context, uri: Uri, maxPages: Int, ocrLanguage: String?, progress: DocProgress,
    ): DocContent = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val title = displayName(app, uri)
        val active = { isActive }
        val layer = readTextLayer(app, uri, maxPages.coerceAtLeast(1), active, progress)
        val texts = Array(layer.pages.size) { layer.pages[it].text }
        val ocr = BooleanArray(layer.pages.size)

        // Text recognition runs after the PdfBox document is closed, so the two never hold memory at once.
        val scanned = layer.pages.indices.filter { layer.pages[it].needsOcr }
        if (scanned.isNotEmpty()) {
            PdfPageOcr(app, uri, ocrLanguage).use { reader ->
                for (index in scanned) {
                    ensureActive()
                    val text = reader.readPage(index)
                    if (PdfPageText.preferOcr(texts[index], text)) {
                        texts[index] = text
                        ocr[index] = true
                    }
                    layer.counter.pageDone()
                }
            }
        }

        val pages = texts.indices.map { DocPage(it + 1, PdfPageText.readableOrEmpty(texts[it]), ocr[it]) }
        val content = DocContent(title, layer.pageCount, pages)
        if (content.isBlank) throw DocError.NoText()
        content
    }

    /** What the text layer gave for one page, and whether it is read again with text recognition. */
    private class LayerPage(val text: String, val needsOcr: Boolean)

    private class TextLayer(val pageCount: Int, val pages: List<LayerPage>, val counter: PageCounter)

    private class PageCounter(private val total: Int, private val progress: DocProgress) {
        private var done = 0

        fun pageDone() {
            done++
            progress.onProgress(done, total)
        }
    }

    /** Pass 1: the text layer of the first [maxPages] pages, in one pass over the document. */
    private fun readTextLayer(
        context: Context, uri: Uri, maxPages: Int, isActive: () -> Boolean, progress: DocProgress,
    ): TextLayer = withDocErrors(isActive) {
        load(context, uri, isActive).use { doc ->
            val pageCount = doc.numberOfPages
            if (pageCount <= 0) throw DocError.Unreadable()
            val toRead = min(maxPages, pageCount)
            val counter = PageCounter(toRead, progress)
            val pages = LayerStripper(toRead, isActive, counter).extract(doc)
            TextLayer(pageCount, pages, counter)
        }
    }

    /**
     * Opens the document. The provider's size is checked first, and the stream is capped at [MAX_PDF_MB] as it is
     * copied in (also when the provider reports no size), so a huge file fails fast.
     */
    private fun load(context: Context, uri: Uri, isActive: () -> Boolean): PDDocument {
        initPdfBox(context)
        val size = sizeOf(context, uri)
        if (size != null && size > MAX_PDF_MB * MB) throw DocError.TooLarge(MAX_PDF_MB)
        val memory = MemoryUsageSetting.setupMixed(MAIN_MEMORY_BYTES, SCRATCH_MAX_BYTES).setTempDir(context.cacheDir)
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("No stream for the document")
        return input.use { PDDocument.load(BoundedInputStream(it, MAX_PDF_MB * MB, isActive), memory) }
    }

    /** PdfBox reads its glyph lists and font metrics from assets. Done on first use, so app start does not pay for it. */
    @Synchronized
    private fun initPdfBox(context: Context) {
        if (pdfBoxReady) return
        PDFBoxResourceLoader.init(context.applicationContext)
        pdfBoxReady = true
    }

    /**
     * Turns what PdfBox and the provider throw into [DocError]. A read that was cancelled ends as a
     * CancellationException, whatever PdfBox made of the interrupted stream.
     */
    private inline fun <T> withDocErrors(isActive: () -> Boolean, block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: DocError) {
        throw e
    } catch (e: Exception) {
        if (!isActive()) throw CancellationException("PDF read cancelled")
        throw when {
            e.hasCause<InvalidPasswordException>() -> DocError.PasswordProtected(e)
            e.hasCause<TooLargeException>() -> DocError.TooLarge(MAX_PDF_MB)
            else -> DocError.Unreadable(e)
        }
    } catch (e: OutOfMemoryError) {
        // A PDF whose objects do not fit in the heap: "can't read this file" rather than a crash.
        throw DocError.Unreadable(e)
    }

    private inline fun <reified T : Throwable> Throwable.hasCause(): Boolean {
        var t: Throwable? = this
        var depth = 0
        while (t != null && depth++ < 10) {
            if (t is T) return true
            t = t.cause
        }
        return false
    }

    private fun sizeOf(context: Context, uri: Uri): Long? {
        val fromQuery = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                val col = c.getColumnIndex(OpenableColumns.SIZE)
                if (col >= 0 && c.moveToFirst() && !c.isNull(col)) c.getLong(col) else null
            }
        }.getOrNull()
        if (fromQuery != null && fromQuery >= 0) return fromQuery
        return runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }.getOrNull()?.takeIf { it != AssetFileDescriptor.UNKNOWN_LENGTH && it >= 0 }
    }

    /**
     * Collects each page's lines with their position, in one pass over the first [toRead] pages, and decides per
     * page whether its text layer is enough ([PdfPageText.needsOcr]). PdfBox's own paragraph detection (vertical
     * drop, indentation, list items) marks paragraph starts; [PdfPageText.format] adds gap, column and size breaks.
     *
     * Text is taken in content-stream order (sortByPosition off): sorting by position reads straight across the
     * columns of a two-column page, which mixes their sentences line by line. A page that throws inside PdfBox
     * (a broken font or content stream) is left to text recognition and the pages after it are still read.
     */
    private class LayerStripper(
        private val toRead: Int,
        private val isActive: () -> Boolean,
        private val counter: PageCounter,
    ) : PDFTextStripper() {
        private val pages = arrayOfNulls<LayerPage>(toRead)
        private val lines = ArrayList<PdfPageText.Line>()
        private val lineText = StringBuilder()
        private var lineLeft = Float.NaN
        private var lineTop = Float.NaN
        private var lineBottom = Float.NaN
        private var nextStartsParagraph = true
        private var pageIndex = -1
        private var drew = false
        private var imageArea = 0f
        private var pageArea = 0f

        init {
            sortByPosition = false
            lineSeparator = "\n"
        }

        fun extract(doc: PDDocument): List<LayerPage> {
            var from = 1
            while (from <= toRead) {
                startPage = from
                endPage = toRead
                pageIndex = -1
                try {
                    writeText(doc, NullWriter)
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val failed = pageIndex
                    if (failed < 0) throw e             // not inside a page: the document itself is broken
                    pages[failed] = LayerPage("", needsOcr = true)
                    from = failed + 2                   // 1-based: the page after the failed one
                }
            }
            // Pages without a content stream are never processed: they are blank.
            for (i in pages.indices) {
                if (pages[i] == null) {
                    pages[i] = LayerPage("", needsOcr = false)
                    counter.pageDone()
                }
            }
            return pages.map { it!! }
        }

        override fun startPage(page: PDPage?) {
            if (!isActive()) throw CancellationException("PDF read cancelled")
            super.startPage(page)
            pageIndex = currentPageNo - 1
            lines.clear()
            resetLine()
            nextStartsParagraph = true
            drew = false
            imageArea = 0f
            pageArea = page?.cropBox?.let { it.width * it.height } ?: 0f
        }

        override fun endPage(page: PDPage?) {
            flushLine()
            super.endPage(page)
            val index = pageIndex
            if (index in 0 until toRead) {
                val raw = lines.joinToString("\n") { it.text }
                val text = if (PdfPageText.isGarbled(raw)) "" else PdfPageText.format(lines)
                val needsOcr = PdfPageText.needsOcr(text, drew, PdfPageText.coverage(imageArea, pageArea))
                pages[index] = LayerPage(text, needsOcr)
                if (!needsOcr) counter.pageDone()
            }
            pageIndex = -1
            lines.clear()
        }

        // The stripper writes a line as words (writeString) and separators; they are collected here, with the
        // position of every glyph, instead of going to the output.

        override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
            if (text.isNullOrEmpty()) return
            lineText.append(text)
            textPositions?.forEach { p ->
                val bottom = p.yDirAdj
                val top = bottom - p.heightDir
                lineLeft = if (lineLeft.isNaN()) p.xDirAdj else min(lineLeft, p.xDirAdj)
                lineTop = if (lineTop.isNaN()) top else min(lineTop, top)
                lineBottom = if (lineBottom.isNaN()) bottom else max(lineBottom, bottom)
            }
        }

        override fun writeWordSeparator() {
            lineText.append(' ')
        }

        override fun writeLineSeparator() {
            flushLine()
        }

        override fun writeParagraphStart() {
            flushLine()
            super.writeParagraphStart()
            nextStartsParagraph = true
        }

        override fun writeParagraphEnd() {
            flushLine()
            super.writeParagraphEnd()
        }

        private fun flushLine() {
            if (lineText.isNotEmpty()) {
                lines += PdfPageText.Line(lineText.toString(), lineLeft, lineTop, lineBottom, nextStartsParagraph)
                nextStartsParagraph = false
            }
            resetLine()
        }

        private fun resetLine() {
            lineText.setLength(0)
            lineLeft = Float.NaN
            lineTop = Float.NaN
            lineBottom = Float.NaN
        }

        override fun showGlyph(
            textRenderingMatrix: Matrix?, font: PDFont?, code: Int, unicode: String?, displacement: Vector?,
        ) {
            drew = true                     // also when the glyph has no Unicode mapping: then OCR reads it
            super.showGlyph(textRenderingMatrix, font, code, unicode, displacement)
        }

        override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
            when (operator.name) {
                "BI" -> addImage()                                      // inline image
                "Do" -> {                                               // image XObject: a scanned page
                    val name = operands.firstOrNull() as? COSName
                    if (name != null && resources?.isImageXObject(name) == true) addImage()
                }
                "f", "F", "f*", "B", "B*", "b", "b*" -> drew = true     // filled shapes: text drawn as outlines
            }
            super.processOperator(operator, operands)
        }

        /** An image fills the unit square of the current transform: its drawn area is that matrix's determinant. */
        private fun addImage() {
            drew = true
            val m = graphicsState.currentTransformationMatrix
            imageArea += abs(m.scaleX * m.scaleY - m.shearX * m.shearY)
        }
    }

    /** The stripper's own output is not used: lines are collected from its callbacks. */
    private object NullWriter : Writer() {
        override fun write(cbuf: CharArray, off: Int, len: Int) = Unit
        override fun write(str: String) = Unit
        override fun write(str: String, off: Int, len: Int) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    /** The document is over the size cap. An IOException, so PdfBox frees its scratch buffer before passing it on. */
    private class TooLargeException : IOException("PDF over the size limit")

    /**
     * Reads at most [limit] bytes and stops with an InterruptedIOException once [isActive] turns false, so a
     * cancelled read does not keep copying the file.
     */
    private class BoundedInputStream(input: InputStream, private val limit: Long, private val isActive: () -> Boolean) :
        FilterInputStream(input) {
        private var count = 0L

        override fun read(): Int {
            ensureActive()
            val b = super.read()
            if (b >= 0) count(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            ensureActive()
            val n = super.read(b, off, len)
            if (n > 0) count(n.toLong())
            return n
        }

        override fun skip(n: Long): Long = super.skip(n).also { if (it > 0) count(it) }

        override fun markSupported() = false

        private fun ensureActive() {
            if (!isActive()) throw InterruptedIOException("PDF read cancelled")
        }

        private fun count(n: Long) {
            count += n
            if (count > limit) throw TooLargeException()
        }
    }
}
