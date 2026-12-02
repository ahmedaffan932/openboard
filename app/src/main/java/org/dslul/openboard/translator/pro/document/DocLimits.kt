package org.dslul.openboard.translator.pro.document

import android.content.Context
import org.dslul.openboard.translator.pro.classes.Misc
import java.time.LocalDate

/**
 * How much of the Document Translator a user gets (owner's decision, v1):
 * free users translate 1 document a day of up to [FREE_MAX_PAGES] pages; Pro users translate any
 * number of documents of up to [PRO_MAX_PAGES] pages. When Remote Config turns the Pro screen off,
 * everyone is treated as Pro, as the dashboard's locked tabs are.
 *
 * The rules ([decide], [countForDay]) are plain functions so they are unit-tested; the rest reads
 * and writes the daily count.
 */
object DocLimits {
    const val FREE_DOCS_PER_DAY = 1
    const val FREE_MAX_PAGES = 5
    const val PRO_MAX_PAGES = 50

    private const val PREFS = "documents"
    private const val KEY_DAY = "day"
    private const val KEY_COUNT = "count"

    /** What may happen when the user wants to translate a PDF. */
    sealed class Decision {
        /** Translate the first [pages] pages. [capped] = the file has more than that. */
        data class Go(val pages: Int, val capped: Boolean) : Decision()

        /** Free user who already translated today's document. */
        object DailyLimit : Decision()

        /** Free user, file longer than the free limit: offer the first [freePages] pages, or Pro. */
        data class FreePages(val freePages: Int, val pageCount: Int) : Decision()
    }

    fun maxPages(pro: Boolean): Int = if (pro) PRO_MAX_PAGES else FREE_MAX_PAGES

    /**
     * The rule itself. The daily limit comes first: a free user who cannot translate anything
     * today is not asked about pages.
     */
    fun decide(pro: Boolean, pageCount: Int, docsToday: Int): Decision {
        if (!pro && docsToday >= FREE_DOCS_PER_DAY) return Decision.DailyLimit
        val max = maxPages(pro)
        if (!pro && pageCount > max) return Decision.FreePages(max, pageCount)
        return Decision.Go(pages = minOf(pageCount, max), capped = pageCount > max)
    }

    /** Documents translated on [today], from the stored day and count (another day counts as 0). */
    fun countForDay(storedDay: String?, storedCount: Int, today: String): Int =
        if (storedDay == today) storedCount.coerceAtLeast(0) else 0

    // --- On the device ----------------------------------------------------------------------------

    fun isPro(context: Context): Boolean = Misc.getPurchasedStatus(context) || !Misc.isProScreenEnabled

    fun docsToday(context: Context): Int {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return countForDay(p.getString(KEY_DAY, null), p.getInt(KEY_COUNT, 0), today())
    }

    fun decide(context: Context, pageCount: Int): Decision = decide(isPro(context), pageCount, docsToday(context))

    /** A translation succeeded and was saved: only then does it count toward today's limit. */
    fun recordTranslated(context: Context) {
        val count = docsToday(context) + 1
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_DAY, today())
            .putInt(KEY_COUNT, count)
            .apply()
    }

    /** The local calendar day, so the free document comes back at the user's midnight. */
    private fun today(): String = LocalDate.now().toString()
}
