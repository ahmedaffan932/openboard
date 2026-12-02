package org.dslul.openboard.translator.pro.document

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.dslul.openboard.inputmethod.latin.R
import org.dslul.openboard.inputmethod.latin.databinding.ActivityDocumentResultBinding
import org.dslul.openboard.inputmethod.latin.databinding.ItemDocumentHeaderBinding
import org.dslul.openboard.inputmethod.latin.databinding.ItemDocumentParagraphBinding
import org.dslul.openboard.translator.pro.classes.Misc.setAppLanguage
import org.dslul.openboard.translator.pro.classes.ShareUtils
import java.io.File
import java.io.FileOutputStream

/**
 * A saved translation: header, the paragraphs (translation, and the original on request), and
 * the exports. Opened with the document's id only; the document is loaded from DocumentStore, as
 * a 50-page document is far too big for an Intent.
 */
class DocumentResultActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_ID = "documentId"
        private const val KEY_SHOW_ORIGINAL = "showOriginal"

        fun intent(context: Context, id: String): Intent =
            Intent(context, DocumentResultActivity::class.java).putExtra(EXTRA_ID, id)
    }

    private lateinit var binding: ActivityDocumentResultBinding
    private val viewModel: ResultViewModel by viewModels()
    private lateinit var adapter: ResultAdapter

    private val createPdf = registerForActivityResult(ActivityResultContracts.CreateDocument(DocExport.MIME_PDF)) { uri ->
        if (uri != null) viewModel.savePdf(uri, subtitle())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setAppLanguage()
        binding = ActivityDocumentResultBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        adapter = ResultAdapter { on ->
            adapter.showOriginal = on
            adapter.notifyItemRangeChanged(1, adapter.itemCount - 1)
        }
        adapter.showOriginal = savedInstanceState?.getBoolean(KEY_SHOW_ORIGINAL) ?: false
        binding.rvParagraphs.layoutManager = LinearLayoutManager(this)
        binding.rvParagraphs.adapter = adapter

        binding.btnCopyAll.setOnClickListener { withDoc { copyAll(it) } }
        binding.btnShareText.setOnClickListener { withDoc { shareText(it) } }
        binding.btnSavePdf.setOnClickListener { withDoc { savePdf(it) } }
        binding.btnSharePdf.setOnClickListener { withDoc { viewModel.sharePdf(fileName(it, "pdf"), subtitle()) } }

        viewModel.load(intent.getStringExtra(EXTRA_ID).orEmpty())

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.doc.collect { bind(it) } }
                launch { viewModel.busy.collect { renderBusy(it) } }
                launch { viewModel.events.collect { onEvent(it) } }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_SHOW_ORIGINAL, adapter.showOriginal)
    }

    private fun bind(doc: TranslatedDoc?) {
        // The flow re-emits the same document each time the screen comes back (e.g. after sharing).
        if (doc == null || doc === adapter.doc) return
        val res = resources
        adapter.header = ResultAdapter.Header(
            title = DocUi.title(this, doc.title),
            languages = DocUi.languagePair(this, doc.from, doc.to),
            pages = res.getQuantityString(R.plurals.doc_result_pages, doc.pageCount, doc.pagesTranslated, doc.pageCount),
            noteFirstPages = if (doc.pagesTranslated < doc.pageCount) {
                res.getQuantityString(R.plurals.doc_note_first_pages, doc.pagesTranslated, doc.pagesTranslated)
            } else null,
            noteOcr = if (doc.ocrPages > 0) res.getQuantityString(R.plurals.doc_note_ocr, doc.ocrPages, doc.ocrPages) else null,
        )
        adapter.doc = doc
        adapter.notifyDataSetChanged()
    }

    private fun renderBusy(state: Busy) {
        binding.pbLoading.visibility = if (state != Busy.NONE) View.VISIBLE else View.GONE
        binding.llActions.alpha = if (state == Busy.NONE) 1f else 0.5f
    }

    private fun onEvent(event: ResultViewModel.Event) {
        when (event) {
            ResultViewModel.Event.Missing -> {
                Toast.makeText(this, R.string.doc_not_found, Toast.LENGTH_SHORT).show()
                finish()
            }
            is ResultViewModel.Event.Message -> Toast.makeText(this, event.text, Toast.LENGTH_SHORT).show()
            is ResultViewModel.Event.ShareFile -> shareFile(event.uri, event.mime)
        }
    }

    /** Runs [action] once the document is loaded and no export is running. */
    private fun withDoc(action: (TranslatedDoc) -> Unit) {
        val doc = viewModel.doc.value ?: return
        if (viewModel.busy.value != Busy.NONE) return
        action(doc)
    }

    // --- Exports ----------------------------------------------------------------------------------

    private fun copyAll(doc: TranslatedDoc) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(DocUi.title(this, doc.title), DocExport.text(doc)))
        } catch (e: RuntimeException) {
            // A very long document can be more than the clipboard takes in one go.
            Toast.makeText(this, R.string.doc_export_failed, Toast.LENGTH_SHORT).show()
            return
        }
        // Android 13+ confirms a copy itself.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, R.string.doc_copied, Toast.LENGTH_SHORT).show()
        }
        DocAnalytics.export(DocAnalytics.EXPORT_COPY)
    }

    private fun shareText(doc: TranslatedDoc) {
        val text = DocExport.text(doc)
        if (text.length > DocExport.MAX_SHARE_TEXT_CHARS) {
            viewModel.shareTextFile(fileName(doc, "txt"))
            return
        }
        if (ShareUtils.shareText(this, text)) DocAnalytics.export(DocAnalytics.EXPORT_TEXT)
    }

    private fun savePdf(doc: TranslatedDoc) {
        try {
            createPdf.launch(fileName(doc, "pdf"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.doc_export_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareFile(uri: Uri, mime: String) {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, getString(R.string.share_via)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.sorry_some_erroe_occurred_please_try_againg, Toast.LENGTH_SHORT).show()
        }
    }

    /** "Rental agreement (Hindi).pdf". */
    private fun fileName(doc: TranslatedDoc, ext: String): String =
        DocExport.fileName(doc.title, DocUi.languageName(this, doc.to), getString(R.string.doc_untitled), ext)

    /** The PDF's language line, "English → Hindi". */
    private fun subtitle(): String {
        val doc = viewModel.doc.value ?: return ""
        return DocUi.languagePair(this, doc.from, doc.to)
    }

    // --- State that outlives a configuration change -------------------------------------------

    enum class Busy { NONE, LOADING, EXPORTING }

    class ResultViewModel(app: Application) : AndroidViewModel(app) {

        sealed class Event {
            object Missing : Event()
            data class Message(@StringRes val text: Int) : Event()
            data class ShareFile(val uri: Uri, val mime: String) : Event()
        }

        private val _doc = MutableStateFlow<TranslatedDoc?>(null)
        val doc: StateFlow<TranslatedDoc?> = _doc.asStateFlow()

        private val _busy = MutableStateFlow(Busy.LOADING)
        val busy: StateFlow<Busy> = _busy.asStateFlow()

        private val _events = Channel<Event>(Channel.BUFFERED)
        val events: Flow<Event> = _events.receiveAsFlow()

        private var loadStarted = false
        private val context get() = getApplication<Application>()

        fun load(id: String) {
            if (loadStarted) return
            loadStarted = true
            viewModelScope.launch {
                val doc = withContext(Dispatchers.IO) { DocumentStore.load(context, id) }
                _busy.value = Busy.NONE
                if (doc == null) _events.send(Event.Missing) else _doc.value = doc
            }
        }

        /** Writes the PDF to the file the user created (Save PDF). */
        fun savePdf(uri: Uri, subtitle: String) = export(DocAnalytics.EXPORT_PDF_SAVE) { doc ->
            withContext(Dispatchers.IO) {
                // "w": the document was just created empty, and not every provider takes "wt".
                val out = context.contentResolver.openOutputStream(uri, "w") ?: throw IllegalStateException("No output stream")
                out.use { DocExport.writePdf(doc, subtitle, it) }
            }
            _events.send(Event.Message(R.string.doc_pdf_saved))
        }

        fun sharePdf(fileName: String, subtitle: String) = export(DocAnalytics.EXPORT_PDF_SHARE) { doc ->
            val uri = withContext(Dispatchers.IO) {
                val file = DocExport.shareFile(context, fileName)
                FileOutputStream(file).use { DocExport.writePdf(doc, subtitle, it) }
                providerUri(file)
            }
            _events.send(Event.ShareFile(uri, DocExport.MIME_PDF))
        }

        /** "Share text" for a document too long to put in the share intent itself. */
        fun shareTextFile(fileName: String) = export(DocAnalytics.EXPORT_TEXT_FILE) { doc ->
            val uri = withContext(Dispatchers.IO) {
                val file = DocExport.shareFile(context, fileName)
                FileOutputStream(file).use { DocExport.writeText(doc, it) }
                providerUri(file)
            }
            _events.send(Event.ShareFile(uri, DocExport.MIME_TEXT))
        }

        private fun export(format: String, block: suspend (TranslatedDoc) -> Unit) {
            if (_busy.value == Busy.EXPORTING) return
            viewModelScope.launch {
                // A Save PDF result can come back to a recreated screen before the document reloads.
                val doc = _doc.filterNotNull().first()
                _busy.value = Busy.EXPORTING
                try {
                    block(doc)
                    DocAnalytics.export(format)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _events.send(Event.Message(R.string.doc_export_failed))
                } finally {
                    _busy.value = Busy.NONE
                }
            }
        }

        private fun providerUri(file: File): Uri =
            FileProvider.getUriForFile(context, context.packageName + ".provider", file)
    }

    // --- List ----------------------------------------------------------------------------------------

    private class ResultAdapter(private val onShowOriginal: (Boolean) -> Unit) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        data class Header(
            val title: String,
            val languages: String,
            val pages: String,
            val noteFirstPages: String?,
            val noteOcr: String?,
        )

        var doc: TranslatedDoc? = null
        var header: Header? = null
        var showOriginal = false

        class HeaderHolder(val binding: ItemDocumentHeaderBinding) : RecyclerView.ViewHolder(binding.root)
        class ParagraphHolder(val binding: ItemDocumentParagraphBinding) : RecyclerView.ViewHolder(binding.root)

        override fun getItemCount(): Int = doc?.let { it.paragraphs.size + 1 } ?: 0

        override fun getItemViewType(position: Int): Int = if (position == 0) TYPE_HEADER else TYPE_PARAGRAPH

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_HEADER) {
                HeaderHolder(ItemDocumentHeaderBinding.inflate(inflater, parent, false))
            } else {
                ParagraphHolder(ItemDocumentParagraphBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is HeaderHolder -> bindHeader(holder.binding)
                is ParagraphHolder -> bindParagraph(holder.binding, position - 1)
            }
        }

        private fun bindHeader(b: ItemDocumentHeaderBinding) {
            val h = header ?: return
            b.tvDocTitle.text = h.title
            b.tvLanguages.text = h.languages
            b.tvPages.text = h.pages
            b.tvNoteFirstPages.text = h.noteFirstPages
            b.tvNoteFirstPages.visibility = if (h.noteFirstPages != null) View.VISIBLE else View.GONE
            b.tvNoteOcr.text = h.noteOcr
            b.tvNoteOcr.visibility = if (h.noteOcr != null) View.VISIBLE else View.GONE
            b.swShowOriginal.setOnCheckedChangeListener(null)
            b.swShowOriginal.isChecked = showOriginal
            b.swShowOriginal.setOnCheckedChangeListener { _, on -> onShowOriginal(on) }
            b.llShowOriginal.setOnClickListener { b.swShowOriginal.toggle() }
        }

        private fun bindParagraph(b: ItemDocumentParagraphBinding, index: Int) {
            val doc = doc ?: return
            val p = doc.paragraphs[index]
            val firstOfPage = index == 0 || doc.paragraphs[index - 1].page != p.page
            b.tvPage.visibility = if (firstOfPage && p.page > 0) View.VISIBLE else View.GONE
            b.tvPage.text = b.root.context.getString(R.string.doc_page_label, p.page)
            val source = showOriginal && p.source.isNotBlank()
            b.tvSource.visibility = if (source) View.VISIBLE else View.GONE
            b.vDivider.visibility = if (source) View.VISIBLE else View.GONE
            b.tvSource.text = if (source) p.source.trim() else null
            b.tvTranslated.text = p.translated.trim()
            DocUi.applyDirection(b.tvSource, doc.from)
            DocUi.applyDirection(b.tvTranslated, doc.to)
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            super.onViewAttachedToWindow(holder)
            // A recycled selectable TextView refuses to select ("Selection cancelled") until it is
            // re-enabled.
            if (holder is ParagraphHolder) {
                listOf(holder.binding.tvSource, holder.binding.tvTranslated).forEach {
                    it.isEnabled = false
                    it.isEnabled = true
                }
            }
        }

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_PARAGRAPH = 1
        }
    }
}
