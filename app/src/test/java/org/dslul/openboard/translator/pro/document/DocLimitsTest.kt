package org.dslul.openboard.translator.pro.document

import org.dslul.openboard.translator.pro.document.DocLimits.Decision
import org.junit.Assert.assertEquals
import org.junit.Test

class DocLimitsTest {

    @Test
    fun free_firstDocumentWithinPages_goesWithAllPages() {
        assertEquals(Decision.Go(pages = 3, capped = false), DocLimits.decide(pro = false, pageCount = 3, docsToday = 0))
        assertEquals(Decision.Go(pages = 5, capped = false), DocLimits.decide(pro = false, pageCount = 5, docsToday = 0))
    }

    @Test
    fun free_moreThanFivePages_offersTheFirstFive() {
        assertEquals(Decision.FreePages(freePages = 5, pageCount = 6), DocLimits.decide(pro = false, pageCount = 6, docsToday = 0))
        assertEquals(Decision.FreePages(freePages = 5, pageCount = 120), DocLimits.decide(pro = false, pageCount = 120, docsToday = 0))
    }

    @Test
    fun free_afterTodaysDocument_isLockedWhateverThePages() {
        assertEquals(Decision.DailyLimit, DocLimits.decide(pro = false, pageCount = 2, docsToday = 1))
        assertEquals(Decision.DailyLimit, DocLimits.decide(pro = false, pageCount = 30, docsToday = 1))
        assertEquals(Decision.DailyLimit, DocLimits.decide(pro = false, pageCount = 1, docsToday = 4))
    }

    @Test
    fun pro_hasNoDailyLimit() {
        assertEquals(Decision.Go(pages = 10, capped = false), DocLimits.decide(pro = true, pageCount = 10, docsToday = 25))
    }

    @Test
    fun pro_upToFiftyPages_thenTheFirstFifty() {
        assertEquals(Decision.Go(pages = 50, capped = false), DocLimits.decide(pro = true, pageCount = 50, docsToday = 0))
        assertEquals(Decision.Go(pages = 50, capped = true), DocLimits.decide(pro = true, pageCount = 51, docsToday = 0))
        assertEquals(Decision.Go(pages = 50, capped = true), DocLimits.decide(pro = true, pageCount = 400, docsToday = 0))
    }

    @Test
    fun maxPages() {
        assertEquals(5, DocLimits.maxPages(pro = false))
        assertEquals(50, DocLimits.maxPages(pro = true))
    }

    @Test
    fun countForDay_sameDayKeepsTheCount() {
        assertEquals(1, DocLimits.countForDay("2026-12-01", 1, "2026-12-01"))
    }

    @Test
    fun countForDay_anotherDayStartsAtZero() {
        assertEquals(0, DocLimits.countForDay("2026-11-30", 1, "2026-12-01"))
        assertEquals(0, DocLimits.countForDay(null, 3, "2026-12-01"))
    }

    @Test
    fun countForDay_negativeStoredCountIsZero() {
        assertEquals(0, DocLimits.countForDay("2026-12-01", -2, "2026-12-01"))
    }
}
