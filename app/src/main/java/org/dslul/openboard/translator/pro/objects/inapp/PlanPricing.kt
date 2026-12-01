package org.dslul.openboard.translator.pro.objects.inapp

import kotlin.math.floor

/**
 * The paywall's discount tags and price lines, worked out from the prices Google Play returns,
 * so a tag never claims a discount the store doesn't give. Plain Kotlin (no billing classes) so the
 * JVM unit tests can run it.
 *
 * A plan is the pricing phases of the offer bought at checkout ([InAppUtils.bestOffer]): an
 * optional free trial, an optional paid intro price, then the base price that renews for good.
 */
object PlanPricing {

    /** One pricing phase, as Play returns it. */
    data class Phase(
        val priceMicros: Long,
        val currency: String,
        /** ISO 8601, e.g. P3D, P1W, P1M, P1Y. */
        val billingPeriod: String,
        /** How many periods the phase lasts; 0 for the base price, which renews until cancelled. */
        val cycles: Int,
        val formattedPrice: String,
    )

    enum class Span { DAY, WEEK, MONTH, YEAR }

    /** A length of time in one unit: 3 days, 1 week, 6 months. */
    data class Duration(val count: Int, val unit: Span)

    /** The price that renews until cancelled: the last phase. */
    fun base(phases: List<Phase>): Phase? = phases.lastOrNull()?.takeIf { it.priceMicros > 0 }

    fun freeTrial(phases: List<Phase>): Phase? = phases.firstOrNull { it.priceMicros == 0L }

    /** A paid intro price that costs less per week than the base price (e.g. first month 50% off). */
    fun intro(phases: List<Phase>): Phase? {
        val base = base(phases) ?: return null
        val baseWeekly = perWeek(base) ?: return null
        return phases.dropLast(1).firstOrNull { phase ->
            phase.priceMicros > 0 && phase.currency == base.currency &&
                (perWeek(phase) ?: return@firstOrNull false) < baseWeekly
        }
    }

    /** Percent the intro price takes off the base price, rounded down; null when there's none. */
    fun introDiscountPercent(phases: List<Phase>): Int? {
        val base = base(phases) ?: return null
        val intro = intro(phases) ?: return null
        return percentOff(perWeek(intro), perWeek(base))
    }

    /**
     * Percent [plan]'s base price saves over paying [reference]'s base price for the same length
     * of time (monthly vs. four and a third weeks of weekly), rounded down; null when it saves
     * nothing or the two are in different currencies.
     */
    fun savingsPercent(plan: List<Phase>, reference: List<Phase>): Int? {
        val planBase = base(plan) ?: return null
        val referenceBase = base(reference) ?: return null
        if (planBase.currency != referenceBase.currency) return null
        return percentOff(perWeek(planBase), perWeek(referenceBase))
    }

    /** The tag on a plan: its own intro discount, else what it saves over [reference]. */
    fun tag(plan: List<Phase>, reference: List<Phase>?): Tag? {
        introDiscountPercent(plan)?.let { return Tag.Off(it) }
        if (reference == null) return null
        return savingsPercent(plan, reference)?.let { Tag.Save(it) }
    }

    sealed class Tag {
        abstract val percent: Int

        /** "50% OFF": an intro price below the plan's own base price. */
        data class Off(override val percent: Int) : Tag()

        /** "SAVE 40%": a longer plan that costs less than paying weekly. */
        data class Save(override val percent: Int) : Tag()
    }

    /** How long [phase] lasts in total: a 3-day trial, a 1-month intro of 3 cycles = 3 months. */
    fun length(phase: Phase): Duration? {
        val period = duration(phase.billingPeriod) ?: return null
        return period.copy(count = period.count * phase.cycles.coerceAtLeast(1))
    }

    /** P3D = 3 days, P1W = 1 week, P6M = 6 months; null for mixed units or anything else. */
    fun duration(isoPeriod: String): Duration? {
        val match = Regex("""P(\d+)([DWMY])""").matchEntire(isoPeriod) ?: return null
        val count = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val unit = when (match.groupValues[2]) {
            "D" -> Span.DAY
            "W" -> Span.WEEK
            "M" -> Span.MONTH
            else -> Span.YEAR
        }
        return Duration(count, unit)
    }

    /** Weeks in an ISO 8601 period: P1W = 1, P1M = 52/12, P1Y = 52, P3D = 3/7. */
    fun weeks(isoPeriod: String): Double? {
        val match = Regex("""P(?:(\d+)Y)?(?:(\d+)M)?(?:(\d+)W)?(?:(\d+)D)?""")
            .matchEntire(isoPeriod) ?: return null
        val (years, months, weeks, days) = match.destructured
        val total = (years.toIntOrNull() ?: 0) * 52.0 +
            (months.toIntOrNull() ?: 0) * 52.0 / 12 +
            (weeks.toIntOrNull() ?: 0) +
            (days.toIntOrNull() ?: 0) / 7.0
        return total.takeIf { it > 0 }
    }

    private fun perWeek(phase: Phase): Double? = weeks(phase.billingPeriod)?.let { phase.priceMicros / it }

    /** Whole percent [price] is below [full], rounded down so a tag never overstates; null below 1%. */
    private fun percentOff(price: Double?, full: Double?): Int? {
        if (price == null || full == null || full <= 0 || price >= full) return null
        val percent = floor((1 - price / full) * 100 + 1e-9).toInt()
        return percent.takeIf { it >= 1 }
    }
}
