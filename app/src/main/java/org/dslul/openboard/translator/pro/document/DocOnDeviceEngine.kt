package org.dslul.openboard.translator.pro.document

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ML Kit on-device translation and language ID for documents. Used only when both language models are
 * already on the phone: a document never starts a model download (about 30 MB each), the language picker
 * does that.
 */
internal object DocOnDeviceEngine {

    /** Longest text given to one ML Kit call; longer paragraphs are cut at sentence boundaries. */
    const val MAX_PIECE_CHARS = 1_000

    /** ML Kit Task callbacks run on the thread that completes the task, not on the main thread. */
    private val direct = Executor { it.run() }

    /**
     * The language of [sample] as an app code, or null when language ID cannot tell ("und"), finds a
     * language the app does not offer, or fails.
     */
    suspend fun identify(sample: String): String? {
        if (sample.isBlank()) return null
        val client = LanguageIdentification.getClient()
        return try {
            DocGtx.toAppCode(client.identifyLanguage(sample).awaitTask(), TranslateLanguage.getAllLanguages())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {                                    // MlKitException and friends
            null
        } finally {
            client.close()
        }
    }

    /** True when both models are on the phone (English is built in). Never downloads anything. */
    suspend fun modelsReady(source: String, target: String): Boolean {
        val all = TranslateLanguage.getAllLanguages()
        if (source !in all || target !in all) return false
        val manager = RemoteModelManager.getInstance()
        return try {
            listOf(source, target).distinct().all { language ->
                language == TranslateLanguage.ENGLISH ||
                    manager.isModelDownloaded(TranslateRemoteModel.Builder(language).build()).awaitTask() == true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Translates [paragraphs] one by one with a single ML Kit client, closed at the end. [onParagraph] gets
     * each translation as it is done, so a caller can carry on elsewhere after a failure. Throws ML Kit's
     * exception when a translation fails.
     */
    suspend fun translate(
        paragraphs: List<String>,
        source: String,
        target: String,
        onParagraph: suspend (String) -> Unit,
    ) {
        val options = TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build()
        val client = Translation.getClient(options)
        try {
            for (paragraph in paragraphs) {
                currentCoroutineContext().ensureActive()
                var joined = ""
                for (part in DocBatches.cut(paragraph, MAX_PIECE_CHARS, Int.MAX_VALUE)) {
                    val text = part.trim()
                    if (text.isEmpty()) continue
                    val translated = client.translate(text).awaitTask()?.trim().orEmpty()
                    joined = DocParagraphs.join(joined, translated.ifEmpty { text })
                }
                onParagraph(joined.ifEmpty { paragraph })
            }
        } finally {
            client.close()
        }
    }

    /** Waits for a Play services Task without kotlinx-coroutines-play-services (not a dependency). */
    private suspend fun <T> Task<T>.awaitTask(): T? = suspendCancellableCoroutine { cont ->
        addOnCompleteListener(direct) { task ->
            val error = task.exception
            when {
                error != null -> cont.resumeWithException(error)
                task.isCanceled -> cont.cancel()
                else -> cont.resume(task.result)
            }
        }
    }
}
