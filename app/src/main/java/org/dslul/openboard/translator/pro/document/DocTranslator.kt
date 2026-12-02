package org.dslul.openboard.translator.pro.document

import android.content.Context
import android.util.Log
import com.google.mlkit.nl.translate.TranslateLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.dslul.openboard.translator.pro.classes.Misc
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Translates a read PDF ([DocContent]) paragraph by paragraph.
 *
 * - Paragraphs: each page is split on blank lines and each paragraph's lines are reflowed into one line
 *   ([DocParagraphs]), so sentences that wrap in the PDF reach the translator whole.
 * - Engine: ML Kit on the phone when both models are already downloaded (nothing is downloaded here),
 *   otherwise the free gtx endpoint ([DocOnlineEngine]); never a paid API.
 * - Alignment: every [DocParagraph] holds one source paragraph and exactly its own translation.
 *
 * Nothing here logs document text: release logs must not contain user content.
 */
object DocTranslator {

    private const val TAG = "DocTranslator"

    /**
     * Translates content into [to]. [from] is an app language code or Misc.defaultLanguage ("detect").
     * Runs on its own dispatchers; cancellable (stops promptly when the calling coroutine is cancelled).
     * progress.onProgress(piecesDone, piecesTotal) as pieces finish.
     * Returns the paragraphs (each with its page number) and the source language actually used.
     * Throws DocError.Offline (no connection and on-device not possible) or DocError.TranslateFailed (after retries).
     *
     * Pieces are requests online and paragraphs on the phone. [progress] is called on the caller's
     * dispatcher (the main thread when called from a lifecycle scope), so it may update views.
     */
    suspend fun translate(
        context: Context,
        content: DocContent,
        from: String,
        to: String,
        progress: DocProgress,
    ): DocTranslation {
        val caller: CoroutineContext = currentCoroutineContext()[ContinuationInterceptor] ?: EmptyCoroutineContext
        val report: suspend (Int, Int) -> Unit = { done, total ->
            withContext(caller) { progress.onProgress(done, total) }
        }
        return withContext(Dispatchers.Default) { run(context.applicationContext, content, from, to, report) }
    }

    private suspend fun run(
        context: Context,
        content: DocContent,
        from: String,
        to: String,
        report: suspend (Int, Int) -> Unit,
    ): DocTranslation {
        val paragraphs = DocParagraphs.of(content)
        if (paragraphs.isEmpty()) {
            report(0, 0)
            return DocTranslation(from, emptyList())
        }
        val texts = paragraphs.map { it.text }

        // Detect once for the whole document: per-request detection could pick different languages for
        // different pages. Null = undetermined, gtx then detects ("auto") and says what it found.
        val source = if (from == Misc.defaultLanguage) DocOnDeviceEngine.identify(DocParagraphs.sample(texts)) else from

        if (source == to) {                                         // already in the target language
            report(texts.size, texts.size)
            return DocTranslation(to, paragraphs.map { DocParagraph(it.page, it.text, it.text) })
        }

        val translations: List<String>
        var used = source
        if (source != null && DocOnDeviceEngine.modelsReady(source, to)) {
            translations = onDevice(context, texts, source, to, report)
        } else {
            if (!Misc.checkInternetConnection(context)) throw DocError.Offline()
            val result = online(context, texts, source, to, report)
            translations = result.translations
            if (source == null) used = DocGtx.toAppCode(result.detected, TranslateLanguage.getAllLanguages())
        }
        return DocTranslation(
            used ?: Misc.defaultLanguage,
            paragraphs.mapIndexed { i, p -> DocParagraph(p.page, p.text, translations[i]) },
        )
    }

    /**
     * Paragraph by paragraph with ML Kit. If ML Kit fails part way, the rest goes online when there is a
     * connection (as MiscTranslate falls back), keeping the paragraphs already done.
     */
    private suspend fun onDevice(
        context: Context,
        texts: List<String>,
        source: String,
        to: String,
        report: suspend (Int, Int) -> Unit,
    ): List<String> {
        val done = ArrayList<String>(texts.size)
        report(0, texts.size)
        try {
            DocOnDeviceEngine.translate(texts, source, to) { translated ->
                done += translated
                report(done.size, texts.size)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "On-device translation failed: ${e.javaClass.simpleName}")
            if (!Misc.checkInternetConnection(context)) throw DocError.TranslateFailed(e)
            val offset = done.size
            val rest = online(context, texts.subList(offset, texts.size), source, to) { d, t ->
                report(offset + d, offset + t)
            }
            done += rest.translations
        }
        return done
    }

    /** The online engine, its failures mapped to [DocError]: Offline when the connection is gone. */
    private suspend fun online(
        context: Context,
        texts: List<String>,
        source: String?,
        to: String,
        report: suspend (Int, Int) -> Unit,
    ): DocOnlineEngine.Result {
        val sl = source?.let(DocGtx::toWebCode) ?: "auto"
        return try {
            DocOnlineEngine().translate(texts, sl, DocGtx.toWebCode(to), report)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val status = (e as? DocHttpException)?.status?.let { " ($it)" }.orEmpty()
            Log.w(TAG, "Online translation failed: ${e.javaClass.simpleName}$status")
            throw if (Misc.checkInternetConnection(context)) DocError.TranslateFailed(e) else DocError.Offline()
        }
    }
}
