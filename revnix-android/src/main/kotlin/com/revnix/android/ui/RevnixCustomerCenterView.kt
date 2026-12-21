package com.revnix.android.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.android.billingclient.api.BillingClient
import com.revnix.CancelReason
import com.revnix.CustomerEntitlements
import com.revnix.Entitlement
import com.revnix.PlacementResolution
import com.revnix.RevnixClient
import com.revnix.android.BillingException
import java.net.URLEncoder
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun cancelEventName(step: String, reasonId: String? = null): String =
    if (reasonId == null) "cancel_$step" else "cancel_${step}_$reasonId"

internal fun manageSubscriptionsUrl(packageName: String, productId: String? = null): String =
    "https://play.google.com/store/account/subscriptions?package=" + URLEncoder.encode(packageName, "UTF-8") +
        (productId?.let { "&sku=" + URLEncoder.encode(it, "UTF-8") } ?: "")

public fun showManageSubscriptions(context: Context, productId: String? = null): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(manageSubscriptionsUrl(context.packageName, productId)))
    if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return runCatching { context.startActivity(intent) }.isSuccess
}

public class RevnixCustomerCenterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var client: RevnixClient? = null
    private var onPurchase: (suspend (String) -> Boolean)? = null
    private var onRestore: (suspend () -> Int)? = null
    private var packages: suspend (PlacementResolution) -> List<RevnixPaywallPackage> = { emptyList() }
    private var onClose: () -> Unit = {}
    private var leaving = false
    private var shown: CustomerEntitlements? = null

    private val theme: RevnixPaywallTheme
        get() = if (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) {
            RevnixPaywallTheme.DEFAULT
        } else {
            RevnixPaywallTheme.LIGHT
        }

    public fun bind(
        client: RevnixClient,
        onPurchase: suspend (packageId: String) -> Boolean,
        packages: suspend (PlacementResolution) -> List<RevnixPaywallPackage>,
        onRestore: (suspend () -> Int)? = null,
        onClose: () -> Unit,
    ) {
        this.client = client
        this.onPurchase = onPurchase
        this.onRestore = onRestore
        this.packages = packages
        this.onClose = onClose
        leaving = false
        shown = null
        showMain()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        viewScope.coroutineContext.cancelChildren()
    }

    private fun showMain(restored: Int? = null) {
        val client = client ?: return
        showSpinner()
        viewScope.launch {
            val previous = shown
            val snapshot = orNull {
                if (restored != null && restored > 0 && previous != null) {
                    client.waitForEntitlements(previous.cursor + 1)
                } else {
                    client.entitlements()
                }
            }
            shown = snapshot
            if (restored != null) {
                val message = if (restored > 0) "Purchases restored." else "Nothing to restore."
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
            val column = page()
            column.addView(text("Your subscription", 24f, bold = true), block(bottom = 20))
            if (snapshot == null) {
                column.addView(text("Could not load your subscription. Try again later.", 16f), block(bottom = 20))
                return@launch
            }
            val active = snapshot.entitlements.filter { it.isActive }
            if (active.isEmpty()) column.addView(text("You have no active subscription.", 16f), block(bottom = 20))
            for (entitlement in active) {
                column.addView(text(entitlement.entitlementId, 17f, bold = true), block(bottom = 2))
                column.addView(text(activeLine(entitlement), 15f, secondary = true), block(bottom = 16))
            }
            onRestore?.let { restore ->
                column.addView(button("Restore purchases") { runRestore(restore) }, block(bottom = 10))
            }
            if (active.any { e -> e.sources.any { it.kind == "subscription" && it.isActive } }) {
                column.addView(button("Cancel subscription") { startCancel() }, block(bottom = 10))
            }
        }
    }

    private fun activeLine(entitlement: Entitlement): String =
        entitlement.expiresAt?.let { "Active until " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it)) }
            ?: "Active"

    private fun runRestore(restore: suspend () -> Int) {
        showSpinner()
        viewScope.launch {
            val restored = orNull { restore() }
            if (restored == null) {
                Toast.makeText(context, "Could not restore purchases.", Toast.LENGTH_SHORT).show()
                showMain()
            } else {
                showMain(restored = restored)
            }
        }
    }

    private fun startCancel() {
        val client = client ?: return
        showSpinner()
        viewScope.launch {
            client.track(cancelEventName("started"))
            val reasons = client.cancelReasons()
            if (reasons.isEmpty()) {
                showManageSubscriptions(context)
                onClose()
                return@launch
            }
            val column = page()
            column.addView(text("Why do you want to cancel?", 22f, bold = true), block(bottom = 20))
            for (reason in reasons) {
                column.addView(button(reason.label) { pickReason(reason) }, block(bottom = 10))
            }
            column.addView(button("Back") { showMain() }, block(top = 10))
        }
    }

    private fun pickReason(reason: CancelReason) {
        val client = client ?: return
        showSpinner()
        viewScope.launch {
            client.track(cancelEventName("reason", reason.id))
            val resolution = reason.placementKey?.let { key -> orNull { client.resolvePlacement(key) } }
            val paywall = resolution?.paywall
            if (resolution == null || paywall == null) {
                leave(reason)
                return@launch
            }
            val offerPackages = orNull { packages(resolution) }
            if (offerPackages == null) {
                leave(reason)
                return@launch
            }
            removeAllViews()
            val paywallView = RevnixPaywallView(context)
            paywallView.bind(
                config = paywall.config,
                packages = offerPackages,
                onPurchase = { packageId -> buyOffer(paywallView, reason, packageId) },
                onClose = { if (!paywallView.loading) viewScope.launch { leave(reason) } },
                client = client,
                placementKey = resolution.placementKey,
                paywallId = paywall.paywallId,
                decisionId = resolution.decisionId,
            )
            addView(paywallView, LayoutParams(MATCH, MATCH))
        }
    }

    private fun buyOffer(paywallView: RevnixPaywallView, reason: CancelReason, packageId: String) {
        val client = client ?: return
        val purchase = onPurchase ?: return
        if (paywallView.loading) return
        paywallView.loading = true
        viewScope.launch {
            var refused = false
            val bought = withContext(NonCancellable) {
                val result = try {
                    purchase(packageId)
                } catch (err: BillingException) {
                    refused = err.responseCode == BillingClient.BillingResponseCode.DEVELOPER_ERROR && !err.isRetryable
                    false
                } catch (err: Throwable) {
                    false
                }
                result.also { if (it) client.track(cancelEventName("saved", reason.id)) }
            }
            paywallView.loading = false
            if (refused) {
                leave(reason)
                return@launch
            }
            if (!bought) return@launch
            val column = page()
            column.addView(text("Thanks for staying.", 22f, bold = true), block(bottom = 20))
            column.addView(button("Done") { onClose() }, block())
        }
    }

    private suspend fun leave(reason: CancelReason) {
        if (leaving) return
        leaving = true
        client?.track(cancelEventName("left", reason.id))
        showManageSubscriptions(context)
        onClose()
    }

    private suspend fun <T> orNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            null
        }

    private fun showSpinner() {
        removeAllViews()
        setBackgroundColor(theme.background)
        addView(ProgressBar(context), LayoutParams(dp(40), dp(40), Gravity.CENTER))
        addCloseControl()
    }

    private fun page(): LinearLayout {
        removeAllViews()
        setBackgroundColor(theme.background)
        val column = LinearLayout(context)
        column.orientation = LinearLayout.VERTICAL
        column.setPadding(dp(24), dp(64), dp(24), dp(24))
        val scroll = ScrollView(context)
        scroll.addView(column, ViewGroup.LayoutParams(MATCH, WRAP))
        addView(scroll, LayoutParams(MATCH, MATCH))
        addCloseControl()
        return column
    }

    private fun addCloseControl() {
        val ink = theme.textPrimary
        val close = TextView(context).apply {
            text = "\u00d7"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(ink)
            gravity = Gravity.CENTER
            contentDescription = "Close"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((ink and 0x00FFFFFF) or (0x24 shl 24))
            }
            setOnClickListener { onClose() }
        }
        addView(close, LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(8)
            marginEnd = dp(8)
        })
    }

    private fun text(value: String, sizeSp: Float, bold: Boolean = false, secondary: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(if (secondary) theme.textSecondary else theme.textPrimary)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun button(label: String, onClick: () -> Unit): View =
        text(label, 16f, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(theme.background)
                setStroke(dp(1), theme.border)
            }
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun block(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = dp(top)
            bottomMargin = dp(bottom)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
