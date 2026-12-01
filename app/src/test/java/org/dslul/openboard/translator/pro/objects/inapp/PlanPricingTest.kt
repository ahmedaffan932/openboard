package org.dslul.openboard.translator.pro.objects.inapp

import org.dslul.openboard.translator.pro.objects.inapp.PlanPricing.Duration
import org.dslul.openboard.translator.pro.objects.inapp.PlanPricing.Phase
import org.dslul.openboard.translator.pro.objects.inapp.PlanPricing.Span
import org.dslul.openboard.translator.pro.objects.inapp.PlanPricing.Tag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlanPricingTest {

    private fun phase(rupees: Double, period: String, cycles: Int = 0, currency: String = "PKR") =
        Phase((rupees * 1_000_000).toLong(), currency, period, cycles, "Rs $rupees")

    // What Play returns today for "weekly": a 3-day free trial, then Rs 5,500 a week.
    private val weeklyTrial = listOf(phase(0.0, "P3D", 1), phase(5500.0, "P1W"))
    private val weekly = listOf(phase(5500.0, "P1W"))

    @Test
    fun weeklyWithTrialOnly_hasNoDiscountTag() {
        assertNull(PlanPricing.intro(weeklyTrial))
        assertNull(PlanPricing.tag(weeklyTrial, null))
        assertEquals(5500_000_000L, PlanPricing.base(weeklyTrial)!!.priceMicros)
        assertEquals(Duration(3, Span.DAY), PlanPricing.length(PlanPricing.freeTrial(weeklyTrial)!!))
    }

    @Test
    fun monthly_savesOverFourAndAThirdWeeksOfWeekly() {
        // 9,900 a month = 2,284.6 a week, 58.46% under 5,500: rounded down to 58.
        val monthly = listOf(phase(9900.0, "P1M"))
        assertEquals(58, PlanPricing.savingsPercent(monthly, weeklyTrial))
        assertEquals(Tag.Save(58), PlanPricing.tag(monthly, weeklyTrial))
    }

    @Test
    fun monthlyCostingMoreThanWeekly_hasNoTag() {
        val monthly = listOf(phase(30000.0, "P1M"))
        assertNull(PlanPricing.savingsPercent(monthly, weekly))
        assertNull(PlanPricing.tag(monthly, weekly))
    }

    @Test
    fun differentCurrencies_areNotCompared() {
        val monthly = listOf(phase(9.99, "P1M", currency = "USD"))
        assertNull(PlanPricing.savingsPercent(monthly, weekly))
    }

    @Test
    fun introPrice_isTheDiscountOnItsOwnPlan() {
        // First 4 weeks at half price, then the full weekly price.
        val intro = listOf(phase(2750.0, "P1W", 4), phase(5500.0, "P1W"))
        assertEquals(50, PlanPricing.introDiscountPercent(intro))
        assertEquals(Tag.Off(50), PlanPricing.tag(intro, null))
        assertEquals(Duration(4, Span.WEEK), PlanPricing.length(PlanPricing.intro(intro)!!))
    }

    @Test
    fun introPrice_winsOverSavingsVsWeekly() {
        val monthlyIntro = listOf(phase(4950.0, "P1M", 1), phase(9900.0, "P1M"))
        assertEquals(Tag.Off(50), PlanPricing.tag(monthlyIntro, weekly))
    }

    @Test
    fun trialThenIntro_findsBoth() {
        val plan = listOf(phase(0.0, "P3D", 1), phase(4000.0, "P1M", 1), phase(9900.0, "P1M"))
        assertEquals(59, PlanPricing.introDiscountPercent(plan))
        assertEquals(Duration(3, Span.DAY), PlanPricing.length(PlanPricing.freeTrial(plan)!!))
    }

    @Test
    fun singlePaymentIntro_comparedPerWeek() {
        // One payment of 12,000 for 3 months vs 9,900 a month: 4,000 a month, 59.6% off.
        val plan = listOf(phase(12000.0, "P3M", 1), phase(9900.0, "P1M"))
        assertEquals(59, PlanPricing.introDiscountPercent(plan))
    }

    @Test
    fun percentOff_neverRoundsUp() {
        val plan = listOf(phase(2.0, "P1W", 1), phase(3.0, "P1W"))
        assertEquals(33, PlanPricing.introDiscountPercent(plan))
    }

    @Test
    fun weeks_readsIsoPeriods() {
        assertEquals(1.0, PlanPricing.weeks("P1W")!!, 1e-9)
        assertEquals(52.0 / 12, PlanPricing.weeks("P1M")!!, 1e-9)
        assertEquals(13.0, PlanPricing.weeks("P3M")!!, 1e-9)
        assertEquals(52.0, PlanPricing.weeks("P1Y")!!, 1e-9)
        assertEquals(3.0 / 7, PlanPricing.weeks("P3D")!!, 1e-9)
        assertNull(PlanPricing.weeks("P0D"))
        assertNull(PlanPricing.weeks("garbage"))
    }

    @Test
    fun duration_readsSingleUnitPeriods() {
        assertEquals(Duration(6, Span.MONTH), PlanPricing.duration("P6M"))
        assertEquals(Duration(1, Span.YEAR), PlanPricing.duration("P1Y"))
        assertNull(PlanPricing.duration("P1Y2M"))
    }
}
