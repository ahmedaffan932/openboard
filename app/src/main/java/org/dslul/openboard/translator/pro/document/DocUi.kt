package org.dslul.openboard.translator.pro.document

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.TextView
import org.dslul.openboard.inputmethod.latin.R
import org.dslul.openboard.translator.pro.PremiumScreenActivity
import org.dslul.openboard.translator.pro.classes.AppAnalytics
import org.dslul.openboard.translator.pro.classes.Misc
import org.dslul.openboard.translator.pro.learn.LearnUi
import java.util.Locale

/** Text, dialogs and small view helpers shared by the two document screens. */
object DocUi {

    /** A language's name in the app language ("Hindi", or "हिन्दी" when the app is in Hindi); "Detect" for detect. */
    fun languageName(context: Context, code: String): String {
        if (code.isBlank() || code == Misc.defaultLanguage) return context.getString(R.string.detect)
        val appLocale = Locale(Misc.getAppLanguage(context))
        val name = Locale(code).getDisplayLanguage(appLocale).ifBlank { code }
        return name.replaceFirstChar { if (it.isLowerCase()) it.titlecase(appLocale) else it.toString() }
    }

    /** "English → Hindi". */
    fun languagePair(context: Context, from: String, to: String): String =
        context.getString(R.string.ui_tr_language_pair, languageName(context, from), languageName(context, to))

    fun pages(context: Context, count: Int): String =
        context.resources.getQuantityString(R.plurals.doc_pages, count, count)

    fun title(context: Context, title: String): String = title.trim().ifEmpty { context.getString(R.string.doc_untitled) }

    fun errorTitle(context: Context, error: DocError): String = context.getString(
        when (error) {
            is DocError.TooLarge -> R.string.doc_error_too_large_title
            is DocError.PasswordProtected -> R.string.doc_error_password_title
            is DocError.Unreadable -> R.string.doc_error_unreadable_title
            is DocError.NoText -> R.string.doc_error_no_text_title
            is DocError.Offline -> R.string.doc_error_offline_title
            is DocError.TranslateFailed -> R.string.doc_error_failed_title
        }
    )

    fun errorMessage(context: Context, error: DocError): String = when (error) {
        is DocError.TooLarge -> context.getString(R.string.doc_error_too_large, error.limitMb)
        is DocError.PasswordProtected -> context.getString(R.string.doc_error_password)
        is DocError.Unreadable -> context.getString(R.string.doc_error_unreadable)
        is DocError.NoText -> context.getString(R.string.doc_error_no_text)
        is DocError.Offline -> context.getString(R.string.doc_error_offline)
        is DocError.TranslateFailed -> context.getString(R.string.doc_error_failed)
    }

    /**
     * Lays [view] out in [language]'s direction: right to left for Arabic, Persian, Hebrew, Urdu,
     * whatever the paragraph starts with (a number or a Latin name would otherwise flip it).
     */
    fun applyDirection(view: TextView, language: String) {
        view.textDirection = if (DocExport.isRtl(language)) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_FIRST_STRONG_LTR
        view.textAlignment = View.TEXT_ALIGNMENT_TEXT_START
    }

    fun openPaywall(activity: Activity) {
        activity.startActivity(
            Intent(activity, PremiumScreenActivity::class.java)
                .putExtra(AppAnalytics.EXTRA_PREMIUM_SOURCE, AppAnalytics.PREMIUM_SOURCE_DOCUMENT)
        )
    }

    /** Free user who already translated today's document: the app's Pro lock card, Upgrade or Close. */
    fun showDailyLimit(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = Dialog(activity)
        dialog.setContentView(R.layout.camera_translate_pro_dialog)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setCanceledOnTouchOutside(true)
        dialog.findViewById<TextView>(R.id.tvHeading)?.setText(R.string.doc_daily_limit_title)
        dialog.findViewById<TextView>(R.id.tvDescription)?.text = activity.getString(
            R.string.doc_daily_limit_message,
            activity.resources.getQuantityString(R.plurals.doc_documents_a_day, DocLimits.FREE_DOCS_PER_DAY, DocLimits.FREE_DOCS_PER_DAY),
            pages(activity, DocLimits.PRO_MAX_PAGES)
        )
        var upgraded = false
        dialog.findViewById<TextView>(R.id.btnUpgrade)?.setOnClickListener {
            upgraded = true
            dialog.dismiss()
            DocAnalytics.limit(DocAnalytics.LIMIT_DAILY, DocAnalytics.ACTION_UPGRADE)
            openPaywall(activity)
        }
        dialog.findViewById<TextView>(R.id.btnWatchAd)?.apply {
            setText(R.string.close)
            setOnClickListener { dialog.dismiss() }
        }
        // The shared lock card's "Watching an ad unlocks it" caption: documents have no ad unlock.
        dialog.findViewById<View>(R.id.tvAdCaption)?.visibility = View.GONE
        dialog.findViewById<View>(R.id.btnClose)?.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (!upgraded) DocAnalytics.limit(DocAnalytics.LIMIT_DAILY, DocAnalytics.ACTION_CLOSE)
        }
        dialog.show()
        DocAnalytics.limit(DocAnalytics.LIMIT_DAILY, DocAnalytics.ACTION_SHOWN)
    }

    /** Free user with a PDF over the free page limit: the first [freePages] pages, or Pro. */
    fun showPagesLimit(activity: Activity, pageCount: Int, freePages: Int, onFirstPages: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val res = activity.resources
        val dialog = LearnUi.messageDialog(
            activity,
            icon = R.drawable.ic_ui_file_text,
            iconTint = R.color.home_accent,
            iconBackground = R.drawable.bg_ui_circle_accent,
            title = res.getQuantityString(R.plurals.doc_pages_limit_title, pageCount, pageCount),
            message = activity.getString(R.string.doc_pages_limit_message, pages(activity, freePages)),
            primary = res.getQuantityString(R.plurals.doc_translate_first_pages, freePages, freePages),
            secondary = activity.getString(R.string.cancel),
            onPrimary = {
                DocAnalytics.limit(DocAnalytics.LIMIT_PAGES, DocAnalytics.ACTION_FIRST_PAGES)
                onFirstPages()
            },
            onSecondary = { DocAnalytics.limit(DocAnalytics.LIMIT_PAGES, DocAnalytics.ACTION_CLOSE) },
            extraButton = res.getQuantityString(R.plurals.doc_upgrade_up_to, DocLimits.PRO_MAX_PAGES, DocLimits.PRO_MAX_PAGES) to {
                DocAnalytics.limit(DocAnalytics.LIMIT_PAGES, DocAnalytics.ACTION_UPGRADE)
                openPaywall(activity)
            },
        )
        dialog.setOnCancelListener { DocAnalytics.limit(DocAnalytics.LIMIT_PAGES, DocAnalytics.ACTION_CLOSE) }
        DocAnalytics.limit(DocAnalytics.LIMIT_PAGES, DocAnalytics.ACTION_SHOWN)
    }

    /** The app's confirm card: [primary] is the safe choice, [danger] the destructive text button. */
    fun confirm(activity: Activity, icon: Int, title: String, message: String, primary: String, danger: String, onDanger: () -> Unit) {
        LearnUi.messageDialog(
            activity,
            icon = icon,
            iconTint = R.color.home_danger,
            iconBackground = R.drawable.bg_ui_circle_danger,
            title = title,
            message = message,
            primary = primary,
            secondary = danger,
            secondaryDanger = true,
            onPrimary = {},
            onSecondary = onDanger,
        )
    }
}
