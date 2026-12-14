package com.joeblau.flashpaper.feature.auth

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.GlassPillSurface
import com.joeblau.flashpaper.core.model.BillingRepository
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SubscriptionStatus
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import com.joeblau.flashpaper.core.design.R as DesignR

/**
 * Icon category for a single paywall value proposition card (1:1 upgrade of Apple's
 * `SubscriptionValueViewController` model).
 */
enum class SubscriptionValueIcon {
    ENCRYPTED,
    GROUPS,
    EPHEMERAL,
}

@Stable
data class SubscriptionValuePage(
    val title: String,
    val description: String,
    val accentColor: Color,
    val icon: SubscriptionValueIcon,
) {
    val vector: ImageVector
        get() = when (icon) {
            SubscriptionValueIcon.ENCRYPTED -> Icons.Rounded.Lock
            SubscriptionValueIcon.GROUPS -> Icons.Rounded.Groups
            SubscriptionValueIcon.EPHEMERAL -> Icons.Rounded.Bolt
        }
}

@Stable
data class SubscriptionPlanOption(
    val productId: String,
    val title: String,
    val priceLabel: String,
    val subtitle: String,
    val badge: String? = null,
)

/**
 * Pure Kotlin presentation helpers for [SubscriptionPaywallScreen] covering localized
 * billing status copy (`Purchasing`, `Purchased`, `Restored`, `Deferred`, `Failed`) and
 * Annual/Monthly Google Play Billing SKU offerings.
 */
object SubscriptionPaywallCatalog {
    val DEFAULT_VALUE_PAGES: List<SubscriptionValuePage> = listOf(
        SubscriptionValuePage(
            title = "Private by Design",
            description = "Every photo and video tap is end-to-end encrypted before it leaves your phone.",
            accentColor = FlashpaperColors.SensorLockPurple,
            icon = SubscriptionValueIcon.ENCRYPTED,
        ),
        SubscriptionValuePage(
            title = "One-Tap Groups",
            description = "Send instant photos and 10-second videos to your closest circles with a single tap.",
            accentColor = FlashpaperColors.SelectionBlue,
            icon = SubscriptionValueIcon.GROUPS,
        ),
        SubscriptionValuePage(
            title = "Burn After Viewing",
            description = "Taps ignite and vanish once viewed, with optional weather, location, and music context.",
            accentColor = FlashpaperColors.EmberOrange,
            icon = SubscriptionValueIcon.EPHEMERAL,
        ),
    )

    fun defaultPlans(
        annualPriceLabel: String = "$4.99/year",
        monthlyPriceLabel: String = "$0.99/month",
    ): List<SubscriptionPlanOption> = listOf(
        SubscriptionPlanOption(
            productId = Constants.SUBSCRIPTION_PRODUCT_ID,
            title = "Annual",
            priceLabel = annualPriceLabel,
            subtitle = "Billed yearly via Google Play",
            badge = "Best Value",
        ),
        SubscriptionPlanOption(
            productId = Constants.SUBSCRIPTION_MONTHLY_ID,
            title = "Monthly",
            priceLabel = monthlyPriceLabel,
            subtitle = "Flexible month-to-month plan",
            badge = null,
        ),
    )

    /**
     * Resolves exact localized status copy matching Apple `Localizable.strings` and `:core:design`
     * (`Purchasing`, `Purchased`, `Restored`, `Deferred`, `Failed`).
     */
    fun statusCopy(
        status: SubscriptionStatus,
        wasRestoreFlow: Boolean = false,
    ): String? = when (status) {
        SubscriptionStatus.PURCHASING -> "Purchasing"
        SubscriptionStatus.ACTIVE -> if (wasRestoreFlow) "Restored" else "Purchased"
        SubscriptionStatus.DEFERRED -> "Deferred"
        SubscriptionStatus.FAILED -> "Failed"
        SubscriptionStatus.EXPIRED,
        SubscriptionStatus.UNKNOWN,
        -> null
    }
}

/**
 * Subscription paywall featuring:
 * - Horizontal spring-snapping value proposition carousel (`HorizontalPager`)
 * - Selectable Annual & Monthly Google Play Billing plans (`Constants.SUBSCRIPTION_PRODUCT_ID` /
 *   `Constants.SUBSCRIPTION_MONTHLY_ID`)
 * - `"Restore Purchases"` button
 * - Live billing state feedback (`Purchasing`, `Purchased`, `Restored`, `Deferred`, `Failed`)
 * - Exact haptics (`TAP` on CTA/restore, `SELECTION` on pager/plan change, `SUCCESS` on active,
 *   `ERROR` on failure).
 */
@Composable
fun SubscriptionPaywallScreen(
    billingRepository: BillingRepository,
    haptics: HapticsEngine,
    onSubscribed: () -> Unit,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
    pages: List<SubscriptionValuePage> = SubscriptionPaywallCatalog.DEFAULT_VALUE_PAGES,
) {
    val subscriptionState by billingRepository.subscriptionState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val plans = remember(subscriptionState.formattedPrice) {
        SubscriptionPaywallCatalog.defaultPlans(
            annualPriceLabel = subscriptionState.formattedPrice.ifBlank { "$4.99/year" },
        )
    }
    var selectedPlanId by remember { mutableStateOf(Constants.SUBSCRIPTION_PRODUCT_ID) }
    var isRestoring by remember { mutableStateOf(false) }
    var lastActionWasRestore by remember { mutableStateOf(false) }
    var localStatusOverride by remember { mutableStateOf<SubscriptionStatus?>(null) }
    var statusDetailMessage by remember { mutableStateOf<String?>(null) }
    var didNotifySubscribed by remember { mutableStateOf(false) }

    val effectiveStatus = localStatusOverride ?: subscriptionState.status
    val isBusy = isRestoring || effectiveStatus == SubscriptionStatus.PURCHASING

    val displayPages = remember(pages) {
        pages.ifEmpty { SubscriptionPaywallCatalog.DEFAULT_VALUE_PAGES }
    }
    val pagerState = rememberPagerState(pageCount = { displayPages.size })

    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .drop(1)
            .collect {
                haptics.play(HapticCue.SELECTION)
            }
    }

        LaunchedEffect(subscriptionState.status) {
            if (subscriptionState.status == SubscriptionStatus.ACTIVE && !didNotifySubscribed) {
                didNotifySubscribed = true
                onSubscribed()
            }
        }

        val selectedPlan = plans.firstOrNull { it.productId == selectedPlanId } ?: plans.first()
        val statusLabel = when (effectiveStatus) {
            SubscriptionStatus.PURCHASING -> stringResource(DesignR.string.purchasing)
            SubscriptionStatus.ACTIVE -> if (lastActionWasRestore) {
                stringResource(DesignR.string.restored)
            } else {
                stringResource(DesignR.string.purchased)
            }

            SubscriptionStatus.DEFERRED -> stringResource(DesignR.string.deferred)
            SubscriptionStatus.FAILED -> stringResource(DesignR.string.failed)
            SubscriptionStatus.EXPIRED,
            SubscriptionStatus.UNKNOWN,
            -> null
        }

        fun handlePurchase() {
            if (isBusy) return
            haptics.play(HapticCue.TAP)
            lastActionWasRestore = false
            localStatusOverride = SubscriptionStatus.PURCHASING
            statusDetailMessage = null

            scope.launch {
                val result = runCatching {
                    billingRepository.launchPurchase(selectedPlan.productId)
                }.getOrElse { Result.failure(it) }

                result.fold(
                    onSuccess = { state ->
                        localStatusOverride = state.status
                        when (state.status) {
                            SubscriptionStatus.ACTIVE -> {
                                haptics.play(HapticCue.SUCCESS)
                                if (!didNotifySubscribed) {
                                    didNotifySubscribed = true
                                    onSubscribed()
                                }
                            }

                            SubscriptionStatus.DEFERRED -> {
                                haptics.play(HapticCue.WARNING)
                                statusDetailMessage = "Your purchase is pending approval in Google Play."
                            }

                            SubscriptionStatus.FAILED -> {
                                haptics.play(HapticCue.ERROR)
                                statusDetailMessage = "Purchase could not be completed. Please try again."
                            }

                            else -> Unit
                        }
                    },
                    onFailure = {
                        localStatusOverride = SubscriptionStatus.FAILED
                        haptics.play(HapticCue.ERROR)
                        statusDetailMessage = "Purchase could not be completed. Please try again."
                    },
                )
            }
        }

        fun handleRestore() {
            if (isBusy) return
            haptics.play(HapticCue.TAP)
            isRestoring = true
            lastActionWasRestore = true
            statusDetailMessage = null

            scope.launch {
                val result = runCatching { billingRepository.restorePurchases() }
                    .getOrElse { Result.failure(it) }
                isRestoring = false

                result.fold(
                    onSuccess = { state ->
                        localStatusOverride = state.status
                        when (state.status) {
                            SubscriptionStatus.ACTIVE -> {
                                haptics.play(HapticCue.SUCCESS)
                                if (!didNotifySubscribed) {
                                    didNotifySubscribed = true
                                    onSubscribed()
                                }
                            }

                            SubscriptionStatus.DEFERRED -> {
                                haptics.play(HapticCue.WARNING)
                                statusDetailMessage = "Your previous purchase is still pending confirmation."
                            }

                            else -> {
                                localStatusOverride = SubscriptionStatus.FAILED
                                haptics.play(HapticCue.ERROR)
                                statusDetailMessage = "No active Google Play subscription was found for this account."
                            }
                        }
                    },
                    onFailure = {
                        localStatusOverride = SubscriptionStatus.FAILED
                        haptics.play(HapticCue.ERROR)
                        statusDetailMessage = "Couldn’t restore purchases. Please try again."
                    },
                )
            }
        }

        Box(
            modifier = modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .safeDrawingPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 480.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Header row with optional close button
                Box(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = FlashpaperColors.EmberGold,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Flashpaper",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                    }

                    if (onDismiss != null) {
                        IconButton(
                            onClick = {
                                haptics.play(HapticCue.CANCEL)
                                onDismiss()
                            },
                            modifier = Modifier.align(Alignment.CenterEnd),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(DesignR.string.title_cancel),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Horizontal Value Proposition Carousel
                HorizontalPager(
                    state = pagerState,
                    key = { pageIndex -> "${displayPages[pageIndex].icon.name}_${displayPages[pageIndex].title}_$pageIndex" },
                    contentPadding = PaddingValues(horizontal = 4.dp),
                    pageSpacing = 14.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) { pageIndex ->
                    val page = displayPages[pageIndex]
                    SubscriptionValueCard(page = page)
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Carousel Page Dots (isolated so currentPage reads never recompose the paywall screen)
                SubscriptionPaywallPageIndicator(
                    pagerState = pagerState,
                    pageCount = displayPages.size,
                )

                Spacer(modifier = Modifier.height(24.dp))

                // Annual & Monthly Plan Options
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    plans.forEach { plan ->
                        SubscriptionPlanRow(
                            plan = plan,
                            selected = plan.productId == selectedPlan.productId,
                            enabled = !isBusy,
                            onSelect = {
                                if (selectedPlanId != plan.productId) {
                                    selectedPlanId = plan.productId
                                    haptics.play(HapticCue.SELECTION)
                                }
                            },
                        )
                    }
                }

                if (statusLabel != null) {
                    Spacer(modifier = Modifier.height(14.dp))
                    SubscriptionStatusBanner(
                        status = effectiveStatus,
                        label = statusLabel,
                        detail = statusDetailMessage,
                    )
                }

                Spacer(modifier = Modifier.height(20.dp))

                Button(
                    onClick = ::handlePurchase,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(percent = 50),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlashpaperColors.SelectionBlue,
                        contentColor = Color.White,
                        disabledContainerColor = FlashpaperColors.SelectionBlue.copy(alpha = 0.6f),
                        disabledContentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 15.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp),
                ) {
                    if (effectiveStatus == SubscriptionStatus.PURCHASING) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = stringResource(DesignR.string.purchasing),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    } else {
                        Text(
                            text = "Subscribe · ${selectedPlan.priceLabel}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                TextButton(
                    onClick = ::handleRestore,
                    enabled = !isBusy,
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    if (isRestoring) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                    Text(
                        text = "Restore Purchases",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = "Subscriptions auto-renew through Google Play unless canceled at least 24 hours before the end of the current billing period.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }
}

@Composable
private fun SubscriptionPaywallPageIndicator(
    pagerState: PagerState,
    pageCount: Int,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val currentPage = pagerState.currentPage
        repeat(pageCount) { index ->
            val active = currentPage == index
            val dotWidth by animateDpAsState(
                targetValue = if (active) 20.dp else 7.dp,
                animationSpec = tween(240),
                label = "paywallDotWidth_$index",
            )
            val dotColor by animateColorAsState(
                targetValue = if (active) Color.White else Color.White.copy(alpha = 0.28f),
                animationSpec = tween(240),
                label = "paywallDotColor_$index",
            )
            Box(
                modifier = Modifier
                    .size(width = dotWidth, height = 7.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
    }
}

@Composable
private fun SubscriptionValueCard(
    page: SubscriptionValuePage,
    modifier: Modifier = Modifier,
) {
    val cardGradient = remember(page.accentColor) {
        Brush.verticalGradient(
            colors = listOf(
                page.accentColor.copy(alpha = 0.22f),
                Color.Transparent,
            ),
        )
    }
    GlassPillSurface(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 216.dp),
        cornerRadius = 26.dp,
        fillColor = FlashpaperColors.SurfaceDark,
        strokeColor = page.accentColor.copy(alpha = 0.4f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(cardGradient)
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(page.accentColor.copy(alpha = 0.22f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = page.vector,
                    contentDescription = null,
                    tint = page.accentColor,
                    modifier = Modifier.size(32.dp),
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            Text(
                text = page.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = page.description,
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.74f),
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun SubscriptionPlanRow(
    plan: SubscriptionPlanOption,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor by animateColorAsState(
        targetValue = if (selected) FlashpaperColors.SelectionBlue else FlashpaperColors.GlassStrokeDark,
        animationSpec = tween(200),
        label = "planBorder_${plan.productId}",
    )
    val fillColor by animateColorAsState(
        targetValue = if (selected) {
            FlashpaperColors.SelectionBlue.copy(alpha = 0.16f)
        } else {
            FlashpaperColors.SurfaceDark
        },
        animationSpec = tween(200),
        label = "planFill_${plan.productId}",
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(enabled = enabled, onClick = onSelect),
        shape = RoundedCornerShape(18.dp),
        color = fillColor,
        border = BorderStroke(if (selected) 1.75.dp else 1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = plan.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    if (!plan.badge.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(percent = 50),
                            color = FlashpaperColors.SelectionBlue,
                        ) {
                            Text(
                                text = plan.badge,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = plan.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.65f),
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Text(
                text = plan.priceLabel,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
    }
}

@Composable
private fun SubscriptionStatusBanner(
    status: SubscriptionStatus,
    label: String,
    detail: String?,
    modifier: Modifier = Modifier,
) {
    val accent = when (status) {
        SubscriptionStatus.ACTIVE -> FlashpaperColors.ExportSuccessGreen
        SubscriptionStatus.DEFERRED -> FlashpaperColors.EmberGold
        SubscriptionStatus.FAILED -> FlashpaperColors.RecordCrimson
        SubscriptionStatus.PURCHASING,
        SubscriptionStatus.EXPIRED,
        SubscriptionStatus.UNKNOWN,
        -> FlashpaperColors.SelectionBlue
    }
    val icon = when (status) {
        SubscriptionStatus.ACTIVE -> Icons.Rounded.CheckCircle
        SubscriptionStatus.DEFERRED -> Icons.Rounded.Schedule
        SubscriptionStatus.FAILED -> Icons.Rounded.ErrorOutline
        else -> null
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = accent.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.4f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                )
            }
            if (!detail.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.78f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
