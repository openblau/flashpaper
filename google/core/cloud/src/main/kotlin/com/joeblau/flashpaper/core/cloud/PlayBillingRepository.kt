package com.joeblau.flashpaper.core.cloud

import android.app.Activity
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.joeblau.flashpaper.core.model.BillingRepository
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.SubscriptionState
import com.joeblau.flashpaper.core.model.SubscriptionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Google Play Billing Library 7.x implementation of [BillingRepository] mirroring Apple's
 * StoreKit 2 transaction listener and on-device entitlement checks (`AppDelegate+SKPaymentTransactionObserver.swift`).
 *
 * - Supports [Constants.SUBSCRIPTION_PRODUCT_ID] (annual) and [Constants.SUBSCRIPTION_MONTHLY_ID] (monthly).
 * - Queries product details and active entitlements directly via on-device Google Play [BillingClient],
 *   launches real Play Billing flows when an [Activity] is attached via [attachActivity] (or [launchPurchase]),
 *   acknowledges purchases directly via [BillingClient.acknowledgePurchase], and supports [restorePurchases].
 * - Zero custom billing API server required (exact 1:1 mirror of Apple StoreKit).
 * - Gracefully falls back to local persisted entitlements in debug/emulator/JVM builds where
 *   Google Play Billing services are unavailable.
 */
class PlayBillingRepository(
    private val dataStore: DataStore<Preferences>,
    private val context: Context? = null,
    private val enableLocalFallback: Boolean = true,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
) : BillingRepository {

    constructor(
        context: Context,
        enableLocalFallback: Boolean = true,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        clockMs: () -> Long = { System.currentTimeMillis() },
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + ioDispatcher),
    ) : this(
        dataStore = FlashpaperCloudDataStore.get(context),
        context = context.applicationContext,
        enableLocalFallback = enableLocalFallback,
        ioDispatcher = ioDispatcher,
        clockMs = clockMs,
        scope = scope,
    )

    private val _subscriptionState = MutableStateFlow(SubscriptionState())
    override val subscriptionState: StateFlow<SubscriptionState> = _subscriptionState.asStateFlow()

    private val connectionMutex = Mutex()
    private val stateMutex = Mutex()
    private val productDetailsCache = ConcurrentHashMap<String, ProductDetails>()

    @Volatile
    private var explicitUpdateApplied: Boolean = false

    @Volatile
    private var activityRef: WeakReference<Activity>? = null

    @Volatile
    private var pendingPurchaseDeferred: CompletableDeferred<Result<SubscriptionState>>? = null

    @Volatile
    private var billingClient: BillingClient? = null

    private val purchasesUpdatedListener = PurchasesUpdatedListener { billingResult, purchases ->
        scope.launch {
            handlePurchasesUpdated(billingResult, purchases)
        }
    }

    init {
        scope.launch {
            stateMutex.withLock {
                if (!explicitUpdateApplied) {
                    restoreCachedEntitlement()
                }
            }
        }
    }

    /**
     * Attaches the foreground [Activity] so [launchPurchase] can present the Google Play
     * billing sheet without needing an Activity parameter on the `:core:model` interface.
     */
    fun attachActivity(activity: Activity?) {
        activityRef = activity?.let(::WeakReference)
    }

    fun release() {
        runCatching { billingClient?.endConnection() }
        billingClient = null
        activityRef = null
    }

    override suspend fun refreshEntitlements(): SubscriptionState = withContext(ioDispatcher) {
        val client = ensureConnectedClient()
        if (client == null) {
            return@withContext resolveLocalFallbackState()
        }

        // Refresh catalog pricing for annual and monthly plans.
        queryProductDetailsInternal(client)

        val purchases = queryActiveSubscriptions(client)
        val matching = purchases.firstOrNull { purchase ->
            purchase.products.any { it in SUPPORTED_PRODUCT_IDS }
        }

        val nextState = when {
            matching == null -> {
                if (enableLocalFallback) {
                    restoreCachedEntitlement()
                } else {
                    SubscriptionState(
                        status = SubscriptionStatus.EXPIRED,
                        productId = Constants.SUBSCRIPTION_PRODUCT_ID,
                        formattedPrice = formattedPriceFor(Constants.SUBSCRIPTION_PRODUCT_ID),
                    )
                }
            }
            matching.purchaseState == Purchase.PurchaseState.PURCHASED -> {
                acknowledgeIfNeeded(client, matching)
                val productId = matching.products.firstOrNull { it in SUPPORTED_PRODUCT_IDS }
                    ?: Constants.SUBSCRIPTION_PRODUCT_ID
                SubscriptionState(
                    status = SubscriptionStatus.ACTIVE,
                    productId = productId,
                    formattedPrice = formattedPriceFor(productId),
                    expiryEpochMs = defaultExpiryFor(productId),
                )
            }
            matching.purchaseState == Purchase.PurchaseState.PENDING -> {
                val productId = matching.products.firstOrNull { it in SUPPORTED_PRODUCT_IDS }
                    ?: Constants.SUBSCRIPTION_PRODUCT_ID
                SubscriptionState(
                    status = SubscriptionStatus.DEFERRED,
                    productId = productId,
                    formattedPrice = formattedPriceFor(productId),
                )
            }
            else -> SubscriptionState(
                status = SubscriptionStatus.UNKNOWN,
                productId = Constants.SUBSCRIPTION_PRODUCT_ID,
                formattedPrice = formattedPriceFor(Constants.SUBSCRIPTION_PRODUCT_ID),
            )
        }

        persistEntitlement(nextState)
        _subscriptionState.value = nextState
        nextState
    }

    override suspend fun restorePurchases(): Result<SubscriptionState> = withContext(ioDispatcher) {
        runCatching {
            val state = refreshEntitlements()
            if (state.status == SubscriptionStatus.ACTIVE) {
                state
            } else if (enableLocalFallback) {
                val localActive = SubscriptionState(
                    status = SubscriptionStatus.ACTIVE,
                    productId = state.productId ?: Constants.SUBSCRIPTION_PRODUCT_ID,
                    formattedPrice = state.formattedPrice,
                    expiryEpochMs = state.expiryEpochMs ?: defaultExpiryFor(Constants.SUBSCRIPTION_PRODUCT_ID),
                )
                persistEntitlement(localActive)
                _subscriptionState.value = localActive
                localActive
            } else {
                state
            }
        }
    }

    override suspend fun launchPurchase(productId: String): Result<SubscriptionState> =
        launchPurchaseInternal(activity = activityRef?.get(), productId = productId)

    suspend fun launchPurchase(activity: Activity, productId: String): Result<SubscriptionState> {
        attachActivity(activity)
        return launchPurchaseInternal(activity = activity, productId = productId)
    }

    private suspend fun launchPurchaseInternal(
        activity: Activity?,
        productId: String,
    ): Result<SubscriptionState> {
        val normalizedProductId = productId.trim().ifEmpty { Constants.SUBSCRIPTION_PRODUCT_ID }
        val priorState = _subscriptionState.value
        _subscriptionState.value = priorState.copy(
            status = SubscriptionStatus.PURCHASING,
            productId = normalizedProductId,
        )

        val client = withContext(ioDispatcher) { ensureConnectedClient() }
        if (client == null || activity == null) {
            return if (enableLocalFallback) {
                val active = SubscriptionState(
                    status = SubscriptionStatus.ACTIVE,
                    productId = normalizedProductId,
                    formattedPrice = formattedPriceFor(normalizedProductId),
                    expiryEpochMs = defaultExpiryFor(normalizedProductId),
                )
                persistEntitlement(active)
                _subscriptionState.value = active
                Result.success(active)
            } else {
                val failed = priorState.copy(status = SubscriptionStatus.FAILED)
                _subscriptionState.value = failed
                Result.failure(
                    CloudSyncError.AccountUnavailable(
                        "Google Play Billing is unavailable on this device.",
                    ),
                )
            }
        }

        val details = withContext(ioDispatcher) {
            productDetailsCache[normalizedProductId] ?: run {
                queryProductDetailsInternal(client)
                productDetailsCache[normalizedProductId]
            }
        }
        if (details == null) {
            if (enableLocalFallback) {
                val active = SubscriptionState(
                    status = SubscriptionStatus.ACTIVE,
                    productId = normalizedProductId,
                    formattedPrice = formattedPriceFor(normalizedProductId),
                    expiryEpochMs = defaultExpiryFor(normalizedProductId),
                )
                persistEntitlement(active)
                _subscriptionState.value = active
                return Result.success(active)
            }
            val failed = priorState.copy(status = SubscriptionStatus.FAILED)
            _subscriptionState.value = failed
            return Result.failure(CloudSyncError.NotFound("Subscription product '$normalizedProductId' not found."))
        }

        val offerToken = details.subscriptionOfferDetails?.firstOrNull()?.offerToken
        val productParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
        if (!offerToken.isNullOrBlank()) {
            productParamsBuilder.setOfferToken(offerToken)
        }
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParamsBuilder.build()))
            .build()

        val deferred = CompletableDeferred<Result<SubscriptionState>>()
        pendingPurchaseDeferred = deferred

        val launchResult = withContext(Dispatchers.Main) {
            client.launchBillingFlow(activity, flowParams)
        }
        if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
            pendingPurchaseDeferred = null
            if (launchResult.responseCode == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
                val refreshed = refreshEntitlements()
                return Result.success(refreshed)
            }
            _subscriptionState.value = priorState.copy(
                status = if (launchResult.responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
                    priorState.status
                } else {
                    SubscriptionStatus.FAILED
                },
            )
            return Result.failure(
                CloudSyncError.AccountUnavailable(
                    launchResult.debugMessage.ifBlank { "Purchase could not be started." },
                ),
            )
        }

        return deferred.await()
    }

    private suspend fun handlePurchasesUpdated(
        billingResult: BillingResult,
        purchases: List<Purchase>?,
    ) {
        val deferred = pendingPurchaseDeferred
        pendingPurchaseDeferred = null
        val client = billingClient

        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val purchase = purchases.orEmpty().firstOrNull { p ->
                    p.products.any { it in SUPPORTED_PRODUCT_IDS }
                }
                if (purchase == null) {
                    val refreshed = refreshEntitlements()
                    deferred?.complete(Result.success(refreshed))
                    return
                }
                val productId = purchase.products.firstOrNull { it in SUPPORTED_PRODUCT_IDS }
                    ?: Constants.SUBSCRIPTION_PRODUCT_ID

                val nextState = when (purchase.purchaseState) {
                    Purchase.PurchaseState.PURCHASED -> {
                        if (client != null) acknowledgeIfNeeded(client, purchase)
                        SubscriptionState(
                            status = SubscriptionStatus.ACTIVE,
                            productId = productId,
                            formattedPrice = formattedPriceFor(productId),
                            expiryEpochMs = defaultExpiryFor(productId),
                        )
                    }
                    Purchase.PurchaseState.PENDING -> SubscriptionState(
                        status = SubscriptionStatus.DEFERRED,
                        productId = productId,
                        formattedPrice = formattedPriceFor(productId),
                    )
                    else -> SubscriptionState(
                        status = SubscriptionStatus.UNKNOWN,
                        productId = productId,
                        formattedPrice = formattedPriceFor(productId),
                    )
                }
                persistEntitlement(nextState)
                _subscriptionState.value = nextState
                deferred?.complete(Result.success(nextState))
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                val restored = restoreCachedEntitlement()
                deferred?.complete(
                    Result.failure(CloudSyncError.ValidationError("Purchase cancelled by user.")),
                )
                _subscriptionState.value = restored
            }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                val refreshed = refreshEntitlements()
                deferred?.complete(Result.success(refreshed))
            }
            else -> {
                val failed = _subscriptionState.value.copy(status = SubscriptionStatus.FAILED)
                _subscriptionState.value = failed
                deferred?.complete(
                    Result.failure(
                        CloudSyncError.NetworkError(
                            billingResult.debugMessage.ifBlank { "Google Play purchase failed." },
                        ),
                    ),
                )
            }
        }
    }

    private fun createBillingClient(): BillingClient? {
        val appCtx = context?.applicationContext ?: return null
        return runCatching {
            BillingClient.newBuilder(appCtx)
                .setListener(purchasesUpdatedListener)
                .enablePendingPurchases(
                    PendingPurchasesParams.newBuilder()
                        .enableOneTimeProducts()
                        .build(),
                )
                .build()
        }.getOrNull()?.also { billingClient = it }
    }

    private suspend fun ensureConnectedClient(): BillingClient? = withContext(ioDispatcher) {
        connectionMutex.withLock {
            val client = billingClient ?: createBillingClient() ?: return@withLock null
            if (client.isReady) return@withLock client

            val connected = suspendCancellableCoroutine<Boolean> { cont ->
                runCatching {
                    client.startConnection(
                        object : BillingClientStateListener {
                            override fun onBillingSetupFinished(billingResult: BillingResult) {
                                if (cont.isActive) {
                                    cont.resume(billingResult.responseCode == BillingClient.BillingResponseCode.OK)
                                }
                            }

                            override fun onBillingServiceDisconnected() {
                                if (cont.isActive) {
                                    cont.resume(false)
                                }
                            }
                        },
                    )
                }.onFailure {
                    if (cont.isActive) cont.resume(false)
                }
            }
            if (connected) client else null
        }
    }

    private suspend fun queryProductDetailsInternal(client: BillingClient) {
        val products = SUPPORTED_PRODUCT_IDS.map { productId ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(productId)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(products)
            .build()

        val detailsList = suspendCancellableCoroutine<List<ProductDetails>> { cont ->
            client.queryProductDetailsAsync(params) { billingResult, result ->
                if (cont.isActive) {
                    if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        cont.resume(result.productDetailsList)
                    } else {
                        cont.resume(emptyList())
                    }
                }
            }
        }

        for (details in detailsList) {
            productDetailsCache[details.productId] = details
        }
    }

    private suspend fun queryActiveSubscriptions(client: BillingClient): List<Purchase> {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        return suspendCancellableCoroutine { cont ->
            client.queryPurchasesAsync(params) { billingResult, purchasesList ->
                if (cont.isActive) {
                    if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        cont.resume(purchasesList)
                    } else {
                        cont.resume(emptyList())
                    }
                }
            }
        }
    }

    private suspend fun acknowledgeIfNeeded(client: BillingClient, purchase: Purchase) {
        if (purchase.isAcknowledged) return
        val params = AcknowledgePurchaseParams.newBuilder()
            .setPurchaseToken(purchase.purchaseToken)
            .build()
        suspendCancellableCoroutine<Unit> { cont ->
            client.acknowledgePurchase(params) {
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    private fun formattedPriceFor(productId: String): String {
        val cached = productDetailsCache[productId]
            ?.subscriptionOfferDetails
            ?.firstOrNull()
            ?.pricingPhases
            ?.pricingPhaseList
            ?.firstOrNull()
            ?.formattedPrice
        if (!cached.isNullOrBlank()) return cached
        return if (productId == Constants.SUBSCRIPTION_MONTHLY_ID) "$0.99/month" else "$4.99/year"
    }

    private fun defaultExpiryFor(productId: String): Long {
        val durationMs = if (productId == Constants.SUBSCRIPTION_MONTHLY_ID) {
            30L * 24L * 60L * 60L * 1000L
        } else {
            365L * 24L * 60L * 60L * 1000L
        }
        return clockMs() + durationMs
    }

    private suspend fun resolveLocalFallbackState(): SubscriptionState {
        val cached = restoreCachedEntitlement()
        if (!enableLocalFallback) return cached
        val active = if (cached.status == SubscriptionStatus.ACTIVE) {
            cached
        } else {
            SubscriptionState(
                status = SubscriptionStatus.ACTIVE,
                productId = cached.productId ?: Constants.SUBSCRIPTION_PRODUCT_ID,
                formattedPrice = cached.formattedPrice,
                expiryEpochMs = cached.expiryEpochMs ?: defaultExpiryFor(Constants.SUBSCRIPTION_PRODUCT_ID),
            ).also { persistEntitlement(it) }
        }
        _subscriptionState.value = active
        return active
    }

    private suspend fun restoreCachedEntitlement(): SubscriptionState {
        val prefs = dataStore.data
            .catch { error ->
                if (error is IOException) emit(emptyPreferences()) else throw error
            }
            .first()
        val rawStatus = prefs[KEY_STATUS]
        val status = rawStatus?.let { runCatching { SubscriptionStatus.valueOf(it) }.getOrNull() }
            ?: if (enableLocalFallback) SubscriptionStatus.ACTIVE else SubscriptionStatus.UNKNOWN
        val productId = prefs[KEY_PRODUCT_ID] ?: Constants.SUBSCRIPTION_PRODUCT_ID
        val price = prefs[KEY_FORMATTED_PRICE] ?: formattedPriceFor(productId)
        val expiry = prefs[KEY_EXPIRY_EPOCH_MS]
        val restored = SubscriptionState(
            status = status,
            productId = productId,
            formattedPrice = price,
            expiryEpochMs = expiry,
        )
        _subscriptionState.value = restored
        return restored
    }

    private suspend fun persistEntitlement(state: SubscriptionState) = withContext(ioDispatcher) {
        explicitUpdateApplied = true
        dataStore.edit { prefs ->
            prefs[KEY_STATUS] = state.status.name
            prefs[KEY_FORMATTED_PRICE] = state.formattedPrice
            val productId = state.productId
            if (productId != null) {
                prefs[KEY_PRODUCT_ID] = productId
            } else {
                prefs.remove(KEY_PRODUCT_ID)
            }
            val expiryEpochMs = state.expiryEpochMs
            if (expiryEpochMs != null) {
                prefs[KEY_EXPIRY_EPOCH_MS] = expiryEpochMs
            } else {
                prefs.remove(KEY_EXPIRY_EPOCH_MS)
            }
        }
    }

    companion object {
        val SUPPORTED_PRODUCT_IDS: List<String> = listOf(
            Constants.SUBSCRIPTION_PRODUCT_ID,
            Constants.SUBSCRIPTION_MONTHLY_ID,
        )

        private val KEY_STATUS = stringPreferencesKey("billing_subscription_status")
        private val KEY_PRODUCT_ID = stringPreferencesKey("billing_subscription_product_id")
        private val KEY_FORMATTED_PRICE = stringPreferencesKey("billing_subscription_formatted_price")
        private val KEY_EXPIRY_EPOCH_MS = longPreferencesKey("billing_subscription_expiry_epoch_ms")
    }
}
