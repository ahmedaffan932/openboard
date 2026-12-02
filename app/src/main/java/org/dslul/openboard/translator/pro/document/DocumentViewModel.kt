package org.dslul.openboard.translator.pro.document

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dslul.openboard.translator.pro.classes.Misc

/**
 * The document screen's work: count the picked PDF's pages, read and translate it, save the
 * result, and keep My documents. It lives in a ViewModel so a configuration change (dark mode,
 * app language) neither restarts nor loses a translation that can take minutes; leaving the
 * screen cancels it.
 */
class DocumentViewModel(app: Application) : AndroidViewModel(app) {

    /** The PDF on screen. [name] is empty and [pageCount] null until they are read. */
    data class PickedPdf(val uri: Uri, val name: String = "", val pageCount: Int? = null)

    sealed class Phase {
        object Idle : Phase()
        object Counting : Phase()

        /** [done] of [total] pages read. */
        data class Reading(val done: Int, val total: Int) : Phase()
        data class Translating(val percent: Int) : Phase()

        /** [whileTranslating] = the PDF opened fine and reading or translating failed. */
        data class Failed(val error: DocError, val whileTranslating: Boolean) : Phase()
    }

    data class State(val file: PickedPdf? = null, val phase: Phase = Phase.Idle) {
        /** Reading or translating. */
        val running: Boolean get() = phase is Phase.Reading || phase is Phase.Translating
        val busy: Boolean get() = running || phase is Phase.Counting
    }

    /** One-off things the screen does once, even after being recreated in between. */
    sealed class Event {
        /** The picked PDF's pages are counted: the screen checks the limits straight away. */
        data class Counted(val pageCount: Int) : Event()

        /** The translation is saved: open it. */
        data class Done(val id: String) : Event()
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _documents = MutableStateFlow<List<DocMeta>?>(null)

    /** My documents, newest first; null until first loaded. */
    val documents: StateFlow<List<DocMeta>?> = _documents.asStateFlow()

    private val _events = Channel<Event>(Channel.BUFFERED)
    val events: Flow<Event> = _events.receiveAsFlow()

    /** The page limit of the last translation started, for Try again. */
    var lastMaxPages: Int = 0
        private set

    private var job: Job? = null
    private val context get() = getApplication<Application>()

    fun pick(uri: Uri) {
        job?.cancel()
        _state.value = State(PickedPdf(uri), Phase.Counting)
        count()
    }

    /** Back to "Choose a PDF". */
    fun clearFile() {
        job?.cancel()
        _state.value = State()
    }

    /** Counts the pages again (Try again after the PDF could not be opened). */
    fun recount() {
        if (_state.value.file != null && !_state.value.busy) count()
    }

    private fun count() {
        val picked = _state.value.file ?: return
        _state.value = State(picked.copy(pageCount = null), Phase.Counting)
        job = viewModelScope.launch {
            var file = picked
            try {
                val name = withContext(Dispatchers.IO) {
                    try {
                        PdfTextReader.displayName(context, picked.uri)
                    } catch (e: Exception) {
                        ""
                    }
                }
                file = picked.copy(name = name)
                _state.value = State(file, Phase.Counting)
                val pages = withContext(Dispatchers.IO) { PdfTextReader.pageCount(context, picked.uri) }
                if (pages <= 0) throw DocError.Unreadable()
                _state.value = State(file.copy(pageCount = pages), Phase.Idle)
                DocAnalytics.pick(pages)
                _events.send(Event.Counted(pages))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e as? DocError ?: DocError.Unreadable(e)
                // Logged as a failed translation too: password-protected or broken files are why
                // a translation never starts.
                DocAnalytics.translateFailed(DocAnalytics.reason(error))
                _state.value = State(file, Phase.Failed(error, whileTranslating = false))
            }
        }
    }

    /**
     * Reads the first [maxPages] pages and translates them [from] → [to] ([from] may be
     * Misc.defaultLanguage, detect). The caller has already applied DocLimits.
     */
    fun translate(maxPages: Int, from: String, to: String) {
        val current = _state.value
        val file = current.file ?: return
        val pageCount = file.pageCount ?: return
        if (current.busy) return
        lastMaxPages = maxPages
        val pagesToRead = minOf(maxPages, pageCount)
        _state.value = State(file, Phase.Reading(0, pagesToRead))
        job = viewModelScope.launch {
            val started = SystemClock.elapsedRealtime()
            try {
                // Text recognition needs the script; with "detect" the reader picks its default.
                val ocrLanguage = from.takeIf { it != Misc.defaultLanguage }
                val content = PdfTextReader.read(context, file.uri, maxPages, ocrLanguage) { done, total ->
                    if (isActive) _state.value = State(file, Phase.Reading(done, total))
                }
                if (content.isBlank) throw DocError.NoText()
                DocAnalytics.translateStart(content.pages.size, content.ocrPages, from, to)
                _state.value = State(file, Phase.Translating(0))
                val translation = DocTranslator.translate(context, content, from, to) { done, total ->
                    if (isActive) _state.value = State(file, Phase.Translating(percent(done, total)))
                }
                if (translation.paragraphs.isEmpty()) throw DocError.TranslateFailed()
                val doc = TranslatedDoc(
                    id = DocumentStore.newId(),
                    title = content.title.trim().ifEmpty { file.name },
                    from = translation.from,
                    to = to,
                    pageCount = content.pageCount,
                    pagesTranslated = content.pages.size,
                    ocrPages = content.ocrPages,
                    createdAt = System.currentTimeMillis(),
                    paragraphs = translation.paragraphs,
                )
                withContext(Dispatchers.IO) { DocumentStore.save(context, doc) }
                DocLimits.recordTranslated(context)
                DocAnalytics.translateDone(((SystemClock.elapsedRealtime() - started) / 1000).toInt(), doc.paragraphs.size)
                // Ready for the next PDF; the new translation tops My documents.
                _state.value = State()
                refreshDocuments()
                _events.send(Event.Done(doc.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e as? DocError
                    ?: if (_state.value.phase is Phase.Reading) DocError.Unreadable(e) else DocError.TranslateFailed(e)
                DocAnalytics.translateFailed(DocAnalytics.reason(error))
                _state.value = State(file, Phase.Failed(error, whileTranslating = true))
            }
        }
    }

    /** Stops reading or translating; the PDF stays picked. */
    fun cancel() {
        if (!_state.value.running) return
        job?.cancel()
        DocAnalytics.translateFailed(DocAnalytics.reason(CancellationException()))
        _state.value = _state.value.copy(phase = Phase.Idle)
    }

    fun refreshDocuments() {
        viewModelScope.launch {
            _documents.value = withContext(Dispatchers.IO) { DocumentStore.list(context) }
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { DocumentStore.delete(context, id) }
            DocAnalytics.delete()
            refreshDocuments()
        }
    }

    private fun percent(done: Int, total: Int): Int = if (total <= 0) 0 else (done * 100 / total).coerceIn(0, 100)
}
