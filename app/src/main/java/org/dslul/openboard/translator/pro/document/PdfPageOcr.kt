package org.dslul.openboard.translator.pro.document

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reads PDF pages that have no usable text layer: renders each one with the platform PdfRenderer (no extra library)
 * and runs ML Kit text recognition on the bitmap. The renderer and the recogniser are opened on the first page that
 * needs them and reused; one page and one bitmap at a time. Use from one coroutine, then [close].
 *
 * A file PdfRenderer cannot open (damaged, or encrypted in a way it does not support) and a page that fails to
 * render or be recognised give empty text, never an error: the other pages still count.
 */
internal class PdfPageOcr(private val context: Context, private val uri: Uri, ocrLanguage: String?) : Closeable {

    private val script = PdfPageText.ocrScript(ocrLanguage)
    private var renderer: PdfRenderer? = null
    private var openFailed = false
    private var recognizer: TextRecognizer? = null

    /** Text of page [index] (0-based) in the DocPage.text format; "" when it cannot be rendered or read. */
    suspend fun readPage(index: Int): String {
        val renderer = openRenderer() ?: return ""
        if (index !in 0 until renderer.pageCount) return ""
        currentCoroutineContext().ensureActive()
        val bitmap = render(renderer, index) ?: return ""
        val result = try {
            recognizer().process(InputImage.fromBitmap(bitmap, 0)).await()
        } catch (e: CancellationException) {
            throw e         // ML Kit may still be reading the bitmap: the GC frees it once the task is done
        } catch (e: Exception) {
            bitmap.recycle()
            return ""
        }
        bitmap.recycle()
        return PdfPageText.format(lines(result), splitOnSizeChange = false)
    }

    override fun close() {
        recognizer?.close()
        recognizer = null
        runCatching { renderer?.close() }   // also closes the descriptor it owns
        renderer = null
    }

    private suspend fun openRenderer(): PdfRenderer? {
        renderer?.let { return it }
        if (openFailed) return null
        var pfd: ParcelFileDescriptor? = null
        return try {
            pfd = seekableDescriptor()
            PdfRenderer(pfd).also { renderer = it }
        } catch (e: CancellationException) {
            runCatching { pfd?.close() }
            throw e
        } catch (e: Exception) {
            // IOException (damaged), SecurityException (password), IllegalArgumentException (not seekable)...
            runCatching { pfd?.close() }    // before Android 15 a failed PdfRenderer does not close it
            openFailed = true
            null
        }
    }

    /**
     * A descriptor PdfRenderer can seek. Local providers hand out seekable files; streaming ones (some mail and cloud
     * apps) hand out pipes, so those are copied into the cache first. The copy is deleted as soon as it is open:
     * the open descriptor keeps it readable, and nothing is left behind if the app is killed.
     */
    private suspend fun seekableDescriptor(): ParcelFileDescriptor {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("No descriptor")
        if (isSeekable(pfd)) return pfd
        try {
            val dir = File(context.cacheDir, COPY_DIR).apply { mkdirs() }
            val stale = System.currentTimeMillis() - STALE_COPY_MS
            dir.listFiles()?.forEach { if (it.lastModified() < stale) it.delete() }  // left by a killed process
            val copy = File.createTempFile("ocr", ".pdf", dir)
            try {
                FileInputStream(pfd.fileDescriptor).use { input ->
                    FileOutputStream(copy).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            total += n
                            if (total > PdfTextReader.MAX_PDF_MB * 1024L * 1024L) throw IOException("PDF over the size limit")
                            output.write(buffer, 0, n)
                        }
                    }
                }
                return ParcelFileDescriptor.open(copy, ParcelFileDescriptor.MODE_READ_ONLY)
            } finally {
                copy.delete()
            }
        } finally {
            pfd.close()
        }
    }

    /** PdfRenderer needs to seek: lseek fails with ESPIPE on pipes. */
    private fun isSeekable(pfd: ParcelFileDescriptor): Boolean = try {
        Os.lseek(pfd.fileDescriptor, 0, OsConstants.SEEK_CUR)
        true
    } catch (e: ErrnoException) {
        false
    }

    /** The page on white, sized by [PdfPageText.ocrBitmapSize]; null when it cannot be drawn. */
    private fun render(renderer: PdfRenderer, index: Int): Bitmap? {
        var bitmap: Bitmap? = null
        return try {
            renderer.openPage(index).use { page ->
                val size = PdfPageText.ocrBitmapSize(page.width, page.height) ?: return null
                val b = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                bitmap = b
                b.eraseColor(Color.WHITE)       // PdfRenderer draws onto the bitmap; transparent would read as black
                page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                b
            }
        } catch (e: Exception) {
            bitmap?.recycle()
            null
        } catch (e: OutOfMemoryError) {
            bitmap?.recycle()
            null
        }
    }

    /** One recogniser per read, picked by language like the camera screen does. */
    private fun recognizer(): TextRecognizer = recognizer ?: TextRecognition.getClient(
        when (script) {
            PdfPageText.OcrScript.CHINESE -> ChineseTextRecognizerOptions.Builder().build()
            PdfPageText.OcrScript.JAPANESE -> JapaneseTextRecognizerOptions.Builder().build()
            PdfPageText.OcrScript.KOREAN -> KoreanTextRecognizerOptions.Builder().build()
            PdfPageText.OcrScript.LATIN -> TextRecognizerOptions.DEFAULT_OPTIONS
        }
    ).also { recognizer = it }

    /** ML Kit's blocks (in its reading order) as lines; each block starts a paragraph. */
    private fun lines(text: Text): List<PdfPageText.Line> = text.textBlocks.flatMap { block ->
        block.lines.mapIndexed { i, line ->
            val box = line.boundingBox
            PdfPageText.Line(
                line.text,
                left = box?.left?.toFloat() ?: Float.NaN,
                top = box?.top?.toFloat() ?: Float.NaN,
                bottom = box?.bottom?.toFloat() ?: Float.NaN,
                startsParagraph = i == 0,
            )
        }
    }

    private companion object {
        const val COPY_DIR = "pdf-ocr"
        const val STALE_COPY_MS = 60 * 60 * 1000L
    }
}

/**
 * Awaits an ML Kit task; cancelling the coroutine stops waiting. Written here because
 * kotlinx-coroutines-play-services is not a dependency of this app.
 */
private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener(DirectExecutor) { task ->
        val error = task.exception
        when {
            error != null -> cont.resumeWithException(error)
            task.isCanceled -> cont.cancel()
            else -> cont.resume(task.result)
        }
    }
}

/** Runs the completion listener on ML Kit's thread instead of posting it to the main thread. */
private object DirectExecutor : Executor {
    override fun execute(command: Runnable) = command.run()
}
