package org.dslul.openboard.translator.pro

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.Animation
import android.view.animation.ScaleAnimation
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams
import com.google.common.collect.ImmutableList
import com.google.firebase.analytics.ktx.analytics
import com.google.firebase.ktx.Firebase
import org.dslul.openboard.inputmethod.latin.R
import org.dslul.openboard.inputmethod.latin.databinding.ActivityPremiumScreenBinding
import org.dslul.openboard.inputmethod.latin.databinding.ItemPremiumPlanBinding
import org.dslul.openboard.translator.pro.classes.AppAnalytics
import org.dslul.openboard.translator.pro.classes.Misc
import org.dslul.openboard.translator.pro.objects.inapp.InAppProductsDetailsCallback
import org.dslul.openboard.translator.pro.objects.inapp.InAppUtils
import org.dslul.openboard.translator.pro.objects.inapp.PlanPricing

class PremiumScreenActivity : AppCompatActivity(), AppAnalytics.ScreenParams {
    lateinit var binding: ActivityPremiumScreenBinding
    private var selectedProductId = Misc.weeklyKey

    /** Where this premium screen was opened from, sent with every premium event. */
    private val premiumSource: String by lazy {
        when {
            shouldOpenLanguageAfterPremium() -> AppAnalytics.PREMIUM_SOURCE_LAUNCH
            intent.getStringExtra(Misc.data) != null -> AppAnalytics.PREMIUM_SOURCE_ONBOARDING
            else -> intent.getStringExtra(AppAnalytics.EXTRA_PREMIUM_SOURCE)
                ?: AppAnalytics.PREMIUM_SOURCE_IN_APP
        }
    }

    /** `screen_premium`'s parameters. */
    override fun analyticsScreenParams(): Bundle =
        Bundle().apply { putString("source", premiumSource) }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPremiumScreenBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (intent.getStringExtra(Misc.data) != null) {
            Firebase.analytics.logEvent("v_onboarding_PremiumScreen", null)
        } else {
            Firebase.analytics.logEvent("v_onboarding_PremiumScreenInflow", null)
        }

        Handler(Looper.getMainLooper()).postDelayed({
            Misc.zoomInView(binding.btnDismiss, this, 250)
        }, 3000)

        InAppUtils.showProducts(object : InAppProductsDetailsCallback {
            override fun onFetched(weeklyPrice: String, monthlyPrice: String, yearlyPrice: String) {
                runOnUiThread { if (!isFinishing && !isDestroyed) showPlans() }
            }
        })

        binding.clPB.setOnClickListener {

        }

        binding.tvTerms.setOnClickListener {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://zyroapps.com/terms-and-conditions.php")
                )
            )
        }

        binding.tvPrivacyPolicy.setOnClickListener {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://zyroapps.com/privacy-policy.php")
                )
            )
        }

        binding.btnGetPro.setOnClickListener {
            launchPurchaseFlow(selectedProductId)
        }

        binding.planWeekly.card.setOnClickListener { selectPlan(Misc.weeklyKey) }
        binding.planMonthly.card.setOnClickListener { selectPlan(Misc.monthlyKey) }

        binding.btnDismiss.setOnClickListener {
            closePremiumScreen()
        }
    }

    /**
     * Shows the plans Play returned. With both weekly and monthly there are two plan cards; each
     * can carry a discount tag: its own intro discount ("50% OFF"), or for monthly what it saves
     * over paying weekly ("SAVE 40%"). Tags come from Play's prices only (PlanPricing), so the
     * paywall never shows a discount the purchase sheet doesn't give.
     */
    private fun showPlans() {
        val weekly = InAppUtils.planPhases(Misc.weeklyKey)
        val monthly = InAppUtils.planPhases(Misc.monthlyKey)
        if (weekly != null && monthly != null) {
            binding.llPlans.visibility = View.VISIBLE
            bindPlanCard(binding.planWeekly, R.string.ui_launch_premium_plan_weekly, weekly, null)
            bindPlanCard(binding.planMonthly, R.string.ui_launch_premium_plan_monthly, monthly, weekly)
        } else {
            binding.llPlans.visibility = View.GONE
            if (monthly != null) selectedProductId = Misc.monthlyKey
        }
        renderSelectedPlan()
    }

    private fun bindPlanCard(
        card: ItemPremiumPlanBinding,
        @StringRes name: Int,
        plan: List<PlanPricing.Phase>,
        reference: List<PlanPricing.Phase>?,
    ) {
        card.tvPlanName.setText(name)
        card.tvPlanPrice.text = PlanPricing.base(plan)?.formattedPrice
        val tag = PlanPricing.tag(plan, reference)
        card.tvPlanTag.text = tag?.let(::tagText)
        card.tvPlanTag.visibility = if (tag != null) View.VISIBLE else View.GONE
    }

    private fun selectPlan(productId: String) {
        selectedProductId = productId
        renderSelectedPlan()
    }

    /** Card highlight, price line, button and fine print for the selected plan. */
    private fun renderSelectedPlan() {
        binding.planWeekly.card.setBackgroundResource(planBackground(Misc.weeklyKey))
        binding.planMonthly.card.setBackgroundResource(planBackground(Misc.monthlyKey))

        val plan = InAppUtils.planPhases(selectedProductId) ?: return
        binding.tvWeeklyPrice.text = priceLine(plan)

        // No picker: the one plan's tag sits above its price line.
        val singleTag = if (binding.llPlans.visibility == View.VISIBLE) null else PlanPricing.tag(plan, null)
        binding.tvPriceTag.text = singleTag?.let(::tagText)
        binding.tvPriceTag.visibility = if (singleTag != null) View.VISIBLE else View.GONE

        val trial = PlanPricing.freeTrial(plan) != null
        binding.btnGetPro.setText(
            if (trial) R.string.ui_launch_premium_cta else R.string.ui_launch_premium_cta_subscribe
        )
        binding.tv.setText(
            if (trial) R.string.premium_trial_terms else R.string.ui_launch_premium_renew_terms
        )
    }

    private fun planBackground(productId: String): Int =
        if (productId == selectedProductId) R.drawable.bg_ui_card_selected
        else R.drawable.bg_ui_card_clickable

    private fun tagText(tag: PlanPricing.Tag): String = when (tag) {
        is PlanPricing.Tag.Off -> getString(R.string.ui_launch_premium_tag_off, tag.percent)
        is PlanPricing.Tag.Save -> getString(R.string.ui_launch_premium_tag_save, tag.percent)
    }

    /**
     * "3 days free, then Rs 5,500.00 / week", "Rs 2,750.00 / week for 4 weeks, then
     * Rs 5,500.00 / week", or just "Rs 9,900.00 / month".
     */
    private fun priceLine(plan: List<PlanPricing.Phase>): String {
        val base = PlanPricing.base(plan) ?: return ""
        var line = perPeriod(base)
        PlanPricing.intro(plan)?.let { intro ->
            val length = PlanPricing.length(intro)
            if (length != null) {
                line = getString(R.string.ui_launch_premium_line_intro, perPeriod(intro), durationText(length), line)
            }
        }
        PlanPricing.freeTrial(plan)?.let(PlanPricing::length)?.let { length ->
            line = getString(R.string.ui_launch_premium_line_trial, durationText(length), line)
        }
        return line
    }

    /** "Rs 5,500.00 / week", or "Rs 15,000.00 / 3 months" for a multi-unit period. */
    private fun perPeriod(phase: PlanPricing.Phase): String {
        val period = PlanPricing.duration(phase.billingPeriod) ?: return phase.formattedPrice
        val unit = if (period.count == 1) {
            when (period.unit) {
                PlanPricing.Span.WEEK -> getString(R.string.ui_launch_premium_unit_week)
                PlanPricing.Span.MONTH -> getString(R.string.ui_launch_premium_unit_month)
                PlanPricing.Span.YEAR -> getString(R.string.ui_launch_premium_unit_year)
                PlanPricing.Span.DAY -> durationText(period)
            }
        } else {
            durationText(period)
        }
        return getString(R.string.ui_launch_premium_per, phase.formattedPrice, unit)
    }

    private fun durationText(duration: PlanPricing.Duration): String {
        val plural = when (duration.unit) {
            PlanPricing.Span.DAY -> R.plurals.ui_launch_premium_days
            PlanPricing.Span.WEEK -> R.plurals.ui_launch_premium_weeks
            PlanPricing.Span.MONTH -> R.plurals.ui_launch_premium_months
            PlanPricing.Span.YEAR -> R.plurals.ui_launch_premium_years
        }
        return resources.getQuantityString(plural, duration.count, duration.count)
    }

    @SuppressLint("MissingSuperCall")
    override fun onBackPressed() {
        if (intent.getStringExtra(Misc.data) != null || shouldOpenLanguageAfterPremium()) {
            closePremiumScreen()
        }
    }

    private fun closePremiumScreen() {
        AppAnalytics.premiumDismiss(premiumSource)
        when {
            shouldOpenLanguageAfterPremium() -> {
                startActivity(
                    Intent(this, AppLanguageSelectorActivity::class.java)
                        .putExtra(Misc.premiumShownBeforeLanguage, true)
                )
                finish()
            }

            intent.getStringExtra(Misc.data) == null -> {
                finish()
            }

            else -> {
                startActivity(Intent(this, FragmentsDashboardActivity::class.java))
                finish()
            }
        }
    }

    private fun shouldOpenLanguageAfterPremium(): Boolean {
        return intent.getBooleanExtra(Misc.premiumShownBeforeLanguage, false)
    }

    override fun onResume() {
        super.onResume()
        InAppUtils.billingClient.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()
        ) { billingResult: BillingResult, list: List<Purchase> ->
            if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                for (purchase in list) {
                    if (purchase.purchaseState == Purchase.PurchaseState.PURCHASED
                        && !purchase.isSuspended
                        && !purchase.isAcknowledged
                    ) {
                        verifySubPurchase(purchase)
                    }
                }
            }
        }
    }

    fun scaleView(v: View, startScale: Float, endScale: Float) {
        val anim: Animation = ScaleAnimation(
            1f, 1f,
            startScale, endScale,
            Animation.RELATIVE_TO_SELF, 0f,
            Animation.RELATIVE_TO_SELF, 1f
        )
        anim.fillAfter = true
        anim.duration = 1000
        v.startAnimation(anim)
    }

    private fun launchPurchaseFlow(productId: String) {
        AppAnalytics.premiumBuyTap(productId, premiumSource)
        try {
            val productDetails = InAppUtils.mProductDetailsList.firstOrNull { it.productId == productId }
            val offerToken = productDetails?.let { InAppUtils.bestOfferToken(it) }
            if (productDetails == null || offerToken == null) {
                // Prices never loaded (offline, or Play unavailable): the purchase sheet can't open.
                AppAnalytics.premiumPurchaseResult(productId, AppAnalytics.PURCHASE_UNAVAILABLE)
                Toast.makeText(
                    this,
                    getString(R.string.please_check_your_internet_connection_and_try_again),
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            val productDetailsParamsList = ImmutableList.of(
                BillingFlowParams.ProductDetailsParams.newBuilder()
                    .setProductDetails(productDetails)
                    .setOfferToken(offerToken)
                    .build()
            )
            val billingFlowParams = BillingFlowParams.newBuilder()
                .setProductDetailsParamsList(productDetailsParamsList)
                .build()
            // The outcome arrives in InAppUtils' purchases listener, which logs it against this plan.
            InAppUtils.lastLaunchedProductId = productId
            val launchResult = InAppUtils.billingClient.launchBillingFlow(this, billingFlowParams)
            if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
                AppAnalytics.premiumPurchaseResult(
                    productId, AppAnalytics.PURCHASE_FAILED, launchResult.responseCode
                )
            }
        } catch (e: Exception) {
            AppAnalytics.premiumPurchaseResult(productId, AppAnalytics.PURCHASE_FAILED)
            Toast.makeText(this, R.string.please_cehck_your_internet, Toast.LENGTH_SHORT)
                .show()
            e.printStackTrace()
        }
    }

    private fun verifySubPurchase(purchases: Purchase) {
        val acknowledgePurchaseParams = AcknowledgePurchaseParams
            .newBuilder()
            .setPurchaseToken(purchases.purchaseToken)
            .build()
        InAppUtils.billingClient.acknowledgePurchase(
            acknowledgePurchaseParams
        ) { billingResult: BillingResult ->
            if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                Toast.makeText(
                    this,
                    getString(R.string.subscription_activated),
                    Toast.LENGTH_SHORT
                ).show()
                Misc.setPurchasedStatus(this, true)
                if (shouldOpenLanguageAfterPremium()) {
                    startActivity(
                        Intent(this, AppLanguageSelectorActivity::class.java)
                            .putExtra(Misc.premiumShownBeforeLanguage, true)
                    )
                } else {
                    startActivity(Intent(this, FragmentsDashboardActivity::class.java))
                }
                finish()
            }
        }
    }
}
