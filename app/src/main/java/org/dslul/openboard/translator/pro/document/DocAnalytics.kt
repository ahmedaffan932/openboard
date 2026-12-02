package org.dslul.openboard.translator.pro.document

import android.os.Bundle
import org.dslul.openboard.translator.pro.classes.AppAnalytics
import java.util.concurrent.CancellationException

/**
 * Document Translator events for Firebase Analytics, logged through [AppAnalytics] (same naming
 * rules: fixed snake_case keys and values). Only counts, language codes and fixed reasons are sent,
 * never a document's text, title or file name.
 */
object DocAnalytics {
    const val LIMIT_DAILY = "daily"
    const val LIMIT_PAGES = "pages"

    /** The limit dialog appeared. */
    const val ACTION_SHOWN = "shown"
    const val ACTION_UPGRADE = "upgrade"

    /** "Translate the first 5 pages" on the pages dialog. */
    const val ACTION_FIRST_PAGES = "first_pages"
    const val ACTION_CLOSE = "close"

    const val EXPORT_COPY = "copy"
    const val EXPORT_TEXT = "text"
    const val EXPORT_TEXT_FILE = "text_file"
    const val EXPORT_PDF_SAVE = "pdf_save"
    const val EXPORT_PDF_SHARE = "pdf_share"

    /** A PDF was picked (or shared to the app) and its pages counted. */
    fun pick(pages: Int) = AppAnalytics.log("doc_pick", Bundle().apply { putLong("pages", pages.toLong()) })

    /**
     * Logged once the PDF has been read, so [ocrPages] is known; a failure while reading logs only
     * `doc_translate_failed`. [pages] is the pages read, [from] the picked source (`auto` = detect).
     */
    fun translateStart(pages: Int, ocrPages: Int, from: String, to: String) =
        AppAnalytics.log("doc_translate_start", Bundle().apply {
            putLong("pages", pages.toLong())
            putLong("ocr_pages", ocrPages.toLong())
            putString("from", AppAnalytics.languageCode(from))
            putString("to", AppAnalytics.languageCode(to))
        })

    /** [seconds] covers reading and translating. */
    fun translateDone(seconds: Int, paragraphs: Int) =
        AppAnalytics.log("doc_translate_done", Bundle().apply {
            putLong("seconds", seconds.toLong())
            putLong("paragraphs", paragraphs.toLong())
        })

    /** [reason] comes from [reason]. */
    fun translateFailed(reason: String) =
        AppAnalytics.log("doc_translate_failed", Bundle().apply { putString("reason", reason) })

    /** A limit dialog: [reason] `daily` or `pages`, [action] one of the `ACTION_*` values. */
    fun limit(reason: String, action: String) =
        AppAnalytics.log("doc_limit", Bundle().apply {
            putString("reason", reason)
            putString("action", action)
        })

    /** [format] is one of the `EXPORT_*` values. */
    fun export(format: String) = AppAnalytics.log("doc_export", Bundle().apply { putString("format", format) })

    fun delete() = AppAnalytics.log("doc_delete", null)

    /** The `reason` sent for a failed job. */
    fun reason(error: Throwable): String = when (error) {
        is DocError.TooLarge -> "too_large"
        is DocError.PasswordProtected -> "password"
        is DocError.Unreadable -> "unreadable"
        is DocError.NoText -> "no_text"
        is DocError.Offline -> "offline"
        is DocError.TranslateFailed -> "failed"
        is CancellationException -> "cancelled"
        else -> "error"
    }
}
