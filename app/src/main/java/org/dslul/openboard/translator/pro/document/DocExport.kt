package org.dslul.openboard.translator.pro.document

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristic
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.annotation.WorkerThread
import java.io.File
import java.io.OutputStream

/**
 * A translated document as text (copy, share) and as a PDF (save, share).
 *
 * The PDF is drawn with the platform's PdfDocument: A4 pages, the title and the language pair on
 * page 1, then the translated paragraphs wrapped with StaticLayout and split across pages line by
 * line, numbered at the bottom. Right-to-left translations are laid out right to left. The system
 * sans-serif font is used because it falls back to every script the translator can produce; the
 * app's own fonts only cover Latin.
 */
object DocExport {
    const val MIME_PDF = "application/pdf"
    const val MIME_TEXT = "text/plain"

    /** Above this many characters, "Share as text" sends a .txt file: a huge EXTRA_TEXT can crash the share. */
    const val MAX_SHARE_TEXT_CHARS = 100_000

    // A4 in PDF points (1/72 inch).
    private const val PAGE_WIDTH = 595
    private const val PAGE_HEIGHT = 842
    private const val MARGIN = 56f
    private const val CONTENT_BOTTOM = PAGE_HEIGHT - 64f
    private const val FOOTER_BASELINE = PAGE_HEIGHT - 32f

    private const val CACHE_DIR = "documents"

    // --- Text (unit-tested) ---------------------------------------------------------------------

    /** Title first, then the translated paragraphs, separated by blank lines. */
    fun text(doc: TranslatedDoc): String = buildString {
        val title = doc.title.trim()
        if (title.isNotEmpty()) append(title)
        for (p in doc.paragraphs) {
            val s = p.translated.trim()
            if (s.isEmpty()) continue
            if (isNotEmpty()) append("\n\n")
            append(s)
        }
    }

    /**
     * A safe file name for an export: "[title] ([language]).[ext]", without characters file systems
     * refuse and without the original ".pdf". Falls back to [fallback] when the title is empty.
     */
    fun fileName(title: String, language: String, fallback: String, ext: String): String {
        var base = clean(title)
        if (base.endsWith(".pdf", ignoreCase = true)) base = base.dropLast(4).trim()
        base = base.take(80).trim().trimEnd('.').ifEmpty { clean(fallback).ifEmpty { "Document" } }
        val suffix = clean(language).take(40)
        return if (suffix.isEmpty()) "$base.$ext" else "$base ($suffix).$ext"
    }

    /**
     * How many lines, from [from], fit in [available] points. [lineTops] holds each line's top and,
     * last, the bottom of the final line (StaticLayout.getLineTop(0..lineCount)). Returns the end
     * line (exclusive); [from] itself when not even one line fits.
     */
    fun linesThatFit(lineTops: IntArray, from: Int, available: Int): Int {
        val lineCount = lineTops.size - 1
        var end = from
        while (end < lineCount && lineTops[end + 1] - lineTops[from] <= available) end++
        return end
    }

    /** Languages written right to left, among those the translator offers. */
    fun isRtl(language: String): Boolean = language.lowercase() in RTL_LANGUAGES

    private val RTL_LANGUAGES = setOf("ar", "fa", "he", "iw", "ur", "yi", "ps", "sd", "ug", "dv", "ckb")

    private fun clean(s: String): String =
        s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").replace(Regex("\\s+"), " ").trim()

    // --- Files -------------------------------------------------------------------------------------

    @WorkerThread
    fun writeText(doc: TranslatedDoc, out: OutputStream) {
        out.write(text(doc).toByteArray(Charsets.UTF_8))
        out.flush()
    }

    /**
     * An empty file in cache/documents/ to share through the FileProvider (provider_paths.xml
     * cache-path "documents"). Earlier exports are deleted first, so the cache never grows.
     */
    @WorkerThread
    fun shareFile(context: Context, name: String): File {
        val dir = File(context.cacheDir, CACHE_DIR)
        dir.listFiles()?.forEach { it.delete() }
        dir.mkdirs()
        return File(dir, name)
    }

    /** Draws [doc] as a PDF into [out]. [subtitle] is the language line ("English → Hindi"). */
    @WorkerThread
    fun writePdf(doc: TranslatedDoc, subtitle: String, out: OutputStream) {
        val pdf = PdfDocument()
        try {
            val writer = PdfWriter(pdf)
            val textDirection = if (isRtl(doc.to)) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR
            val title = doc.title.trim()
            if (title.isNotEmpty()) writer.paragraph(title, writer.titlePaint, TextDirectionHeuristics.FIRSTSTRONG_LTR, 1.15f, 6f)
            writer.paragraph(subtitle, writer.metaPaint, TextDirectionHeuristics.FIRSTSTRONG_LTR, 1.2f, 20f)
            for (p in doc.paragraphs) {
                val s = p.translated.trim()
                if (s.isNotEmpty()) writer.paragraph(s, writer.bodyPaint, textDirection, 1.3f, 9f)
            }
            writer.finish()
            pdf.writeTo(out)
            out.flush()
        } finally {
            pdf.close()
        }
    }

    private class PdfWriter(private val pdf: PdfDocument) {
        private val width = (PAGE_WIDTH - 2 * MARGIN).toInt()
        private var page: PdfDocument.Page? = null
        private var number = 0
        private var y = MARGIN
        private var pageEmpty = true

        val titlePaint = paint(18f, Color.rgb(0x10, 0x1C, 0x2F), bold = true)
        val metaPaint = paint(10.5f, Color.rgb(0x55, 0x65, 0x7F))
        val bodyPaint = paint(11.5f, Color.rgb(0x10, 0x1C, 0x2F))
        private val footerPaint = paint(9f, Color.rgb(0x94, 0xA2, 0xB8)).apply { textAlign = Paint.Align.CENTER }

        fun paragraph(text: String, paint: TextPaint, direction: TextDirectionHeuristic, spacing: Float, after: Float) {
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(direction)
                .setLineSpacing(0f, spacing)
                .setIncludePad(false)
                .build()
            val tops = IntArray(layout.lineCount + 1) { layout.getLineTop(it) }
            var line = 0
            while (line < layout.lineCount) {
                if (page == null) startPage()
                var end = linesThatFit(tops, line, (CONTENT_BOTTOM - y).toInt())
                if (end == line) {
                    if (!pageEmpty) {
                        startPage()
                        continue
                    }
                    end = line + 1 // a line taller than a whole page: draw it anyway
                }
                val canvas = page!!.canvas
                canvas.save()
                canvas.translate(MARGIN, y - tops[line])
                canvas.clipRect(0, tops[line], width, tops[end])
                layout.draw(canvas)
                canvas.restore()
                y += tops[end] - tops[line]
                pageEmpty = false
                line = end
            }
            y += after
        }

        fun finish() {
            if (page == null) startPage()
            finishPage()
        }

        private fun startPage() {
            finishPage()
            number++
            page = pdf.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, number).create())
            y = MARGIN
            pageEmpty = true
        }

        private fun finishPage() {
            val p = page ?: return
            p.canvas.drawText(number.toString(), PAGE_WIDTH / 2f, FOOTER_BASELINE, footerPaint)
            pdf.finishPage(p)
            page = null
        }

        private fun paint(size: Float, color: Int, bold: Boolean = false) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = color
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }
}
