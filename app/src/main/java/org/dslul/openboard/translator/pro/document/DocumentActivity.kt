package org.dslul.openboard.translator.pro.document

import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.Animation
import android.view.animation.LinearInterpolator
import android.view.animation.RotateAnimation
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import org.dslul.openboard.inputmethod.latin.R
import org.dslul.openboard.inputmethod.latin.databinding.ActivityDocumentBinding
import org.dslul.openboard.inputmethod.latin.databinding.ItemDocumentBinding
import org.dslul.openboard.translator.pro.LanguageSelectorActivity
import org.dslul.openboard.translator.pro.classes.Misc
import org.dslul.openboard.translator.pro.classes.Misc.setAppLanguage
import org.dslul.openboard.translator.pro.classes.ads.Ads
import org.dslul.openboard.translator.pro.document.DocumentViewModel.Phase

/**
 * Document Translator, version 1 (PDF only): pick a PDF (or share one to the app), translate it
 * into the Home language pair, and find earlier translations under My documents.
 *
 * The limits (DocLimits) are checked as soon as a picked PDF's pages are counted, so a free user
 * hears about the page or daily limit before pressing Translate, and again on Translate.
 */
class DocumentActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDocumentBinding
    private val viewModel: DocumentViewModel by viewModels()
    private lateinit var adapter: DocumentListAdapter

    private val pickPdf = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        // The read grant lasts while this screen is open, which is as long as the PDF is needed:
        // no persistable permission.
        if (uri != null) viewModel.pick(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setAppLanguage()
        binding = ActivityDocumentBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Ads.loadAndShowSharedBottomNativeAd(this, binding.nativeAdFrameLayout)

        binding.btnBack.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (viewModel.state.value.running) confirmStop() else finish()
            }
        })

        setUpLanguageBar()

        binding.llEmpty.setOnClickListener { choosePdf() }
        binding.btnChoose.setOnClickListener { choosePdf() }
        binding.btnChangeFile.setOnClickListener { choosePdf() }
        binding.btnChooseAnother.setOnClickListener { choosePdf() }
        binding.btnUpgrade.setOnClickListener { DocUi.openPaywall(this) }
        binding.btnTranslate.setOnClickListener { checkLimits(onPick = false) }
        binding.btnCancel.setOnClickListener { viewModel.cancel() }
        binding.btnTryAgain.setOnClickListener { tryAgain() }

        adapter = DocumentListAdapter(
            onOpen = { openResult(it.id) },
            onDelete = { confirmDelete(it) },
        )
        binding.rvDocuments.layoutManager = LinearLayoutManager(this)
        binding.rvDocuments.adapter = adapter

        if (savedInstanceState == null) sharedPdf(intent)?.let { viewModel.pick(it) }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch { viewModel.documents.collect { renderDocuments(it) } }
                launch { viewModel.events.collect { onEvent(it) } }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the language picker or the paywall: the pair or Pro may have changed.
        setSelectedLanguages()
        render(viewModel.state.value)
        viewModel.refreshDocuments()
        if (Misc.getPurchasedStatus(this)) {
            binding.nativeAdFrameLayout.removeAllViews()
            binding.nativeAdFrameLayout.visibility = View.GONE
        }
    }

    /**
     * A PDF shared to the app (Share → AI Translator). Content URIs only: this screen is exported,
     * and a file:// URI could point another app's request at this app's own private files.
     */
    private fun sharedPdf(intent: Intent?): Uri? {
        if (intent?.action != Intent.ACTION_SEND) return null
        if (intent.type?.startsWith(DocExport.MIME_PDF) != true) return null
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return null
        return uri.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }
    }

    // --- Picking and translating -----------------------------------------------------------------

    private fun choosePdf() {
        if (viewModel.state.value.busy) return
        // No point choosing a file that cannot be translated today.
        if (DocLimits.decide(this, 1) is DocLimits.Decision.DailyLimit) {
            DocUi.showDailyLimit(this)
            return
        }
        try {
            pickPdf.launch(arrayOf(DocExport.MIME_PDF))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.doc_picker_missing, Toast.LENGTH_SHORT).show()
        }
    }

    /** [onPick] = straight after counting: a PDF within the limits waits for Translate. */
    private fun checkLimits(onPick: Boolean) {
        val pages = viewModel.state.value.file?.pageCount ?: return
        when (val decision = DocLimits.decide(this, pages)) {
            DocLimits.Decision.DailyLimit -> DocUi.showDailyLimit(this)
            is DocLimits.Decision.FreePages ->
                DocUi.showPagesLimit(this, pages, decision.freePages) { startTranslation(decision.freePages) }
            is DocLimits.Decision.Go -> if (!onPick) startTranslation(decision.pages)
        }
    }

    private fun startTranslation(maxPages: Int) {
        val from = Misc.getLanguageFrom(this)
        val to = Misc.getLanguageTo(this)
        if (from == to) {
            Toast.makeText(this, R.string.doc_same_languages, Toast.LENGTH_SHORT).show()
            return
        }
        Ads.runWithEverySixthClickInterstitial(this) {
            if (!isFinishing && !isDestroyed) viewModel.translate(maxPages, from, to)
        }
    }

    private fun tryAgain() {
        val failed = viewModel.state.value.phase as? Phase.Failed ?: return
        if (failed.whileTranslating && viewModel.lastMaxPages > 0) {
            // With the current languages: the user may have changed them after "offline".
            startTranslation(viewModel.lastMaxPages)
        } else {
            viewModel.recount()
        }
    }

    private fun onEvent(event: DocumentViewModel.Event) {
        when (event) {
            is DocumentViewModel.Event.Counted -> checkLimits(onPick = true)
            is DocumentViewModel.Event.Done -> openResult(event.id)
        }
    }

    private fun openResult(id: String) {
        startActivity(DocumentResultActivity.intent(this, id))
    }

    private fun confirmStop() {
        DocUi.confirm(
            this,
            icon = R.drawable.ic_ui_alert,
            title = getString(R.string.doc_stop_title),
            message = getString(R.string.doc_stop_message),
            primary = getString(R.string.doc_keep_translating),
            danger = getString(R.string.doc_stop),
        ) {
            viewModel.cancel()
            finish()
        }
    }

    private fun confirmDelete(doc: DocMeta) {
        DocUi.confirm(
            this,
            icon = R.drawable.ic_ui_trash,
            title = getString(R.string.doc_delete_title),
            message = getString(R.string.doc_delete_message, DocUi.title(this, doc.title)),
            primary = getString(R.string.cancel),
            danger = getString(R.string.doc_delete),
        ) { viewModel.delete(doc.id) }
    }

    // --- Rendering ---------------------------------------------------------------------------------

    private fun render(state: DocumentViewModel.State) {
        val file = state.file
        val phase = state.phase
        val failed = phase as? Phase.Failed

        binding.llEmpty.visibility = if (file == null) View.VISIBLE else View.GONE
        binding.llFile.visibility = if (file != null && failed == null) View.VISIBLE else View.GONE
        binding.llError.visibility = if (failed != null) View.VISIBLE else View.GONE
        binding.tvPlanInfo.text = planInfo()

        // The pair can't change under a running translation.
        binding.flLanguageBar.alpha = if (state.busy) 0.5f else 1f
        binding.llLanguageFrom.isEnabled = !state.busy
        binding.llLanguageTo.isEnabled = !state.busy
        binding.btnSwitchLngs.isEnabled = !state.busy

        if (state.running) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        if (failed != null) {
            binding.tvErrorTitle.text = DocUi.errorTitle(this, failed.error)
            binding.tvErrorMessage.text = DocUi.errorMessage(this, failed.error)
            return
        }
        if (file == null) return

        binding.tvFileName.text = file.name.ifBlank { getString(R.string.doc_untitled) }
        binding.tvFilePages.text = file.pageCount?.let { DocUi.pages(this, it) } ?: getString(R.string.doc_counting_pages)
        binding.btnChangeFile.visibility = if (state.running) View.GONE else View.VISIBLE

        binding.llProgress.visibility = if (state.running) View.VISIBLE else View.GONE
        binding.btnTranslate.visibility = if (state.running) View.GONE else View.VISIBLE
        val ready = phase is Phase.Idle && file.pageCount != null
        binding.btnTranslate.isEnabled = ready
        binding.btnTranslate.alpha = if (ready) 1f else 0.5f

        when (phase) {
            is Phase.Reading -> {
                val total = phase.total.coerceAtLeast(1)
                binding.tvProgressTitle.text = getString(R.string.doc_reading_page, minOf(phase.done + 1, total), total)
                binding.pbProgress.progress = phase.done * 100 / total
            }
            is Phase.Translating -> {
                binding.tvProgressTitle.text = getString(R.string.doc_translating_percent, phase.percent)
                binding.pbProgress.progress = phase.percent
            }
            else -> Unit
        }

        val info = if (state.running) null else file.pageCount?.let { limitInfo(it) }
        binding.llLimitInfo.visibility = if (info != null) View.VISIBLE else View.GONE
        binding.tvLimitInfo.text = info
        binding.btnUpgrade.visibility = if (DocLimits.isPro(this)) View.GONE else View.VISIBLE
    }

    /** What the plan allows, under "Choose a PDF". */
    private fun planInfo(): String = if (DocLimits.isPro(this)) {
        getString(R.string.doc_pro_plan, DocUi.pages(this, DocLimits.PRO_MAX_PAGES))
    } else {
        getString(
            R.string.doc_free_plan,
            resources.getQuantityString(R.plurals.doc_documents_a_day, DocLimits.FREE_DOCS_PER_DAY, DocLimits.FREE_DOCS_PER_DAY),
            DocUi.pages(this, DocLimits.FREE_MAX_PAGES)
        )
    }

    /** The limit line on the file card; null when the whole file will be translated (Pro). */
    private fun limitInfo(pageCount: Int): String? = when (val decision = DocLimits.decide(this, pageCount)) {
        DocLimits.Decision.DailyLimit -> getString(R.string.doc_info_daily_used)
        is DocLimits.Decision.FreePages -> resources.getQuantityString(
            R.plurals.doc_info_free_first_pages, pageCount, decision.freePages, pageCount
        )
        is DocLimits.Decision.Go -> when {
            decision.capped -> resources.getQuantityString(R.plurals.doc_info_pro_first_pages, pageCount, decision.pages, pageCount)
            DocLimits.isPro(this) -> null
            else -> planInfo()
        }
    }

    private fun renderDocuments(docs: List<DocMeta>?) {
        if (docs == null) return
        adapter.submitList(docs)
        binding.tvDocumentsEmpty.visibility = if (docs.isEmpty()) View.VISIBLE else View.GONE
    }

    // --- Language bar (the same flow as Home) ----------------------------------------------------

    private fun setUpLanguageBar() {
        binding.llLanguageFrom.setOnClickListener {
            val intent = Intent(this, LanguageSelectorActivity::class.java).putExtra(Misc.lngTo, false)
            Ads.runWithEverySixthClickInterstitial(this) {
                if (!isFinishing && !isDestroyed) startActivity(intent)
            }
        }
        binding.llLanguageTo.setOnClickListener {
            Ads.runWithEverySixthClickInterstitial(this) {
                if (!isFinishing && !isDestroyed) startActivity(Intent(this, LanguageSelectorActivity::class.java))
            }
        }
        binding.btnSwitchLngs.setOnClickListener {
            if (Misc.getLanguageFrom(this) == Misc.defaultLanguage) {
                Toast.makeText(this, R.string.please_select_language_you_want_to_translate, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val rotate = RotateAnimation(0f, 180f, Animation.RELATIVE_TO_SELF, 0.5f, Animation.RELATIVE_TO_SELF, 0.5f)
            rotate.duration = 150
            rotate.interpolator = LinearInterpolator()
            binding.btnSwitchLngs.startAnimation(rotate)
            Misc.zoomOutView(binding.llLanguageTo, this, 150)
            Misc.zoomOutView(binding.llLanguageFrom, this, 150)
            Handler(Looper.getMainLooper()).postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                val from = Misc.getLanguageFrom(this)
                Misc.setLanguageFrom(this, Misc.getLanguageTo(this))
                Misc.setLanguageTo(this, from)
                setSelectedLanguages()
                Misc.zoomInView(binding.llLanguageTo, this, 150)
                Misc.zoomInView(binding.llLanguageFrom, this, 150)
            }, 150)
        }
    }

    private fun setSelectedLanguages() {
        val from = Misc.getLanguageFrom(this)
        val to = Misc.getLanguageTo(this)
        binding.tvLanguageFrom.text = DocUi.languageName(this, from)
        binding.flagFrom.setImageResource(Misc.getFlag(this, from))
        binding.tvLanguageTo.text = DocUi.languageName(this, to)
        binding.flagTo.setImageResource(Misc.getFlag(this, to))
    }

    // --- My documents list -------------------------------------------------------------------------

    private class DocumentListAdapter(
        private val onOpen: (DocMeta) -> Unit,
        private val onDelete: (DocMeta) -> Unit,
    ) : ListAdapter<DocMeta, DocumentListAdapter.Holder>(Diff) {

        class Holder(val binding: ItemDocumentBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemDocumentBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val doc = getItem(position)
            val context = holder.binding.root.context
            holder.binding.tvTitle.text = DocUi.title(context, doc.title)
            val pages = if (doc.pagesTranslated < doc.pageCount) {
                context.resources.getQuantityString(R.plurals.doc_pages_of, doc.pageCount, doc.pagesTranslated, doc.pageCount)
            } else {
                DocUi.pages(context, doc.pageCount)
            }
            val date = DateUtils.formatDateTime(
                context, doc.createdAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
            )
            holder.binding.tvDetails.text = listOf(DocUi.languagePair(context, doc.from, doc.to), pages, date).joinToString(" · ")
            holder.binding.root.setOnClickListener { onOpen(doc) }
            holder.binding.btnDelete.setOnClickListener { onDelete(doc) }
        }

        private object Diff : DiffUtil.ItemCallback<DocMeta>() {
            override fun areItemsTheSame(oldItem: DocMeta, newItem: DocMeta) = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: DocMeta, newItem: DocMeta) = oldItem == newItem
        }
    }
}
