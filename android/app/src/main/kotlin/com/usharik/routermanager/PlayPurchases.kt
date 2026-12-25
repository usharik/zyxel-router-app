package com.usharik.routermanager

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.edit
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Разовая покупка [REMOVE_ADS_PRODUCT_ID] через Google Play Billing. Сервера нет, поэтому право «без рекламы» следует
 * списку покупок в Play: полный запрос и выдаёт, и отзывает его (возврат денег), обновление после покупки только выдаёт.
 * Флаг хранится локально, чтобы при запуске купившему не мелькнул баннер, пока Play отвечает.
 * Billing вызывает колбэки в своих потоках; всё состояние класса живёт на главном.
 */
/** Ответ на «Восстановить покупку». */
enum class RestoreResult { CHECKING, RESTORED, PENDING, NOT_FOUND, FAILED }

class PlayPurchases(context: Context) {
    private val prefs = context.getSharedPreferences("billing", Context.MODE_PRIVATE)
    private val adFreeState = MutableStateFlow(prefs.getBoolean(KEY_AD_FREE, false))
    val adFree: StateFlow<Boolean> = adFreeState.asStateFlow()

    private val offerState = MutableStateFlow(RemoveAdsOffer())
    val offer: StateFlow<RemoveAdsOffer> = offerState.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private var productDetails: ProductDetails? = null
    /** Все предложения на [REMOVE_ADS_PRODUCT_ID]: базовая цена и скидки, если они заведены в Play. */
    private var offers: List<OfferSnapshot> = emptyList()
    private var connecting = false
    /** Покупка, начатая до того, как Play отдал цену: окно откроется само, как только она придёт. */
    private class PendingBuy(val activity: WeakReference<Activity>, val source: String)
    private var pendingBuy: PendingBuy? = null
    /** Неудачных загрузок цены подряд. */
    private var productFailures = 0
    private val retryProduct = Runnable { refresh() }
    private val buyTimeout = Runnable { failPendingBuy(PurchaseProblem.PLAY_ERROR, lastProductError) }
    /** Последняя неудача загрузки цены для аналитики. */
    private var lastProductError: Map<String, Any> = emptyMap()

    private val noticeState = MutableStateFlow<PurchaseNotice?>(null)
    val notice: StateFlow<PurchaseNotice?> = noticeState.asStateFlow()

    /** Сообщение о неудаче показано. */
    fun clearNotice() { if (noticeState.value is PurchaseNotice.Failed) noticeState.value = null }

    /** Растёт с каждым обновлением покупок: запрос, начатый раньше, не должен отозвать только что сделанную покупку. */
    private var purchaseUpdates = 0

    /** Итог «Восстановить покупку» для окна «О приложении»; null — восстановление не запрашивали. */
    private val restoreState = MutableStateFlow<RestoreResult?>(null)
    val restore: StateFlow<RestoreResult?> = restoreState.asStateFlow()

    /** «Восстановить покупку»: тот же запрос к Play, но с ответом пользователю, нашлась ли покупка. */
    fun restore() {
        if (restoreState.value == RestoreResult.CHECKING) return
        restoreState.value = RestoreResult.CHECKING
        Telemetry.event("remove_ads_restore_clicked")
        // Play может не ответить вовсе (нет сервиса): пользователь не должен ждать вечно.
        main.postDelayed({ if (restoreState.value == RestoreResult.CHECKING) restoreState.value = RestoreResult.FAILED }, 15_000)
        refresh()
    }

    fun clearRestore() { if (restoreState.value != RestoreResult.CHECKING) restoreState.value = null }

    private fun restoreFailed() { if (restoreState.value == RestoreResult.CHECKING) restoreState.value = RestoreResult.FAILED }

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases -> main.post { onPurchasesUpdated(result, purchases.orEmpty()) } }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    /** Подключается к Play и сверяет покупки; можно звать при каждом возвращении в приложение. */
    fun refresh() {
        if (client.isReady) return syncWithPlay()
        if (connecting) return
        connecting = true
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) = onMain {
                connecting = false
                if (result.responseCode == BillingResponseCode.OK) syncWithPlay() else {
                    Log.w(TAG, "Billing setup failed: ${result.describe()}")
                    restoreFailed()
                    if (productDetails == null) productFailed("setup", RemoveAdsLoading.problem(result.responseCode), result.responseCode)
                }
            }

            override fun onBillingServiceDisconnected() = onMain {
                connecting = false
                restoreFailed()
                if (productDetails == null) productFailed("disconnected", PurchaseProblem.PLAY_ERROR)
            }
        })
    }

    /**
     * Открывает окно покупки Play. Если цена ещё не загружена (нет сети, Play не успел ответить), загружает её заново и
     * открывает окно, когда она придёт; не пришла — [notice] говорит почему.
     */
    fun launchRemoveAds(activity: Activity, source: String) {
        Telemetry.event("remove_ads_clicked", buildMap {
            put("source", source)
            offerState.value.sale?.let { put("offer_id", it.offerId) }
        })
        val details = productDetails
        if (details != null) return openPurchase(activity, details)
        pendingBuy = PendingBuy(WeakReference(activity), source)
        noticeState.value = PurchaseNotice.Loading
        main.removeCallbacks(buyTimeout)
        main.postDelayed(buyTimeout, RemoveAdsLoading.BUY_TIMEOUT_MS)
        main.removeCallbacks(retryProduct)
        refresh()
    }

    private fun openPurchase(activity: Activity, details: ProductDetails) {
        noticeState.value = null
        val offerToken = RemoveAdsOffers.choose(offers, System.currentTimeMillis())?.offer?.token ?: run {
            failed("no_offer", null)
            noticeState.value = PurchaseNotice.Failed(PurchaseProblem.NO_PRODUCT)
            return
        }
        val params = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details).setOfferToken(offerToken).build()))
            .build()
        // Отказ запустить окно приходит и в onPurchasesUpdated с тем же кодом — там он и записывается.
        client.launchBillingFlow(activity, params)
    }

    private fun productLoaded(details: ProductDetails) {
        productFailures = 0
        main.removeCallbacks(retryProduct)
        val buy = pendingBuy ?: return
        pendingBuy = null
        main.removeCallbacks(buyTimeout)
        val activity = buy.activity.get()
        // Ушли из приложения, пока ждали: окно покупки поверх чужого экрана не нужно. Фокус окна не подходит: его нет и
        // тогда, когда поверх открыт наш собственный диалог.
        val resumed = (activity as? LifecycleOwner)?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
        if (activity == null || !resumed) noticeState.value = null
        else {
            Telemetry.event("remove_ads_loaded_late", mapOf("source" to buy.source))
            openPurchase(activity, details)
        }
    }

    /** Цена не загрузилась: [stage] — на каком шаге, [code] — ответ Play, [status] — почему он не отдал сам товар. */
    private fun productFailed(stage: String, problem: PurchaseProblem, code: Int? = null, status: Int? = null) {
        productFailures++
        lastProductError = buildMap {
            put("stage", stage)
            code?.let { put("response_code", it.toLong()) }
            status?.let { put("product_status", it.toLong()) }
        }
        main.removeCallbacks(retryProduct)
        if (problem != PurchaseProblem.PLAY_ERROR) return failPendingBuy(problem, lastProductError)   // повтор не поможет
        val delay = if (pendingBuy != null) RemoveAdsLoading.BUY_RETRY_MS else RemoveAdsLoading.retryDelayMs(productFailures)
        if (delay != null) main.postDelayed(retryProduct, delay)
    }

    private fun failPendingBuy(problem: PurchaseProblem, details: Map<String, Any>) {
        val buy = pendingBuy ?: return
        pendingBuy = null
        main.removeCallbacks(buyTimeout)
        failed("product_not_loaded", null, details + mapOf("source" to buy.source))
        noticeState.value = PurchaseNotice.Failed(problem)
    }

    private fun syncWithPlay() {
        // Скидка могла закончиться, пока приложение было открыто: цена без неё и новые предложения — из Play.
        if (productDetails == null || offerState.value.sale?.endsAt?.let { System.currentTimeMillis() >= it } == true) queryProduct()
        queryPurchases()
    }

    private fun queryProduct() {
        val product = QueryProductDetailsParams.Product.newBuilder().setProductId(REMOVE_ADS_PRODUCT_ID).setProductType(BillingClient.ProductType.INAPP).build()
        client.queryProductDetailsAsync(QueryProductDetailsParams.newBuilder().setProductList(listOf(product)).build()) { result, details ->
            onMain {
                if (result.responseCode != BillingResponseCode.OK) {
                    Log.w(TAG, "Product query failed: ${result.describe()}")
                    if (productDetails == null) productFailed("query", RemoveAdsLoading.problem(result.responseCode), result.responseCode)
                    return@onMain
                }
                val removeAds = details.productDetailsList.firstOrNull { it.productId == REMOVE_ADS_PRODUCT_ID }
                productDetails = removeAds
                offers = removeAds?.oneTimePurchaseOfferDetailsList.orEmpty().map { it.snapshot() }
                val choice = RemoveAdsOffers.choose(offers, System.currentTimeMillis())
                offerState.update { it.copy(formattedPrice = choice?.offer?.formattedPrice, sale = choice?.sale) }
                if (removeAds != null) productLoaded(removeAds)
                else productFailed("missing", PurchaseProblem.NO_PRODUCT, status = details.unfetchedProductList.firstOrNull { it.productId == REMOVE_ADS_PRODUCT_ID }?.statusCode)
            }
        }
    }

    private fun queryPurchases() {
        val updatesAtStart = purchaseUpdates
        client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()) { result, purchases ->
            onMain {
                if (result.responseCode != BillingResponseCode.OK) {
                    Log.w(TAG, "Purchase query failed: ${result.describe()}")
                    restoreFailed()
                    return@onMain
                }
                val status = RemoveAdsPurchases.evaluate(purchases.map { it.snapshot() })
                if (status.owned && !adFree.value) Telemetry.event("remove_ads_restored")
                apply(status, fullList = updatesAtStart == purchaseUpdates)
                if (restoreState.value == RestoreResult.CHECKING) {
                    restoreState.value = when {
                        status.owned -> RestoreResult.RESTORED
                        status.pending -> RestoreResult.PENDING
                        else -> RestoreResult.NOT_FOUND
                    }
                }
            }
        }
    }

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>) {
        purchaseUpdates++
        when (result.responseCode) {
            BillingResponseCode.OK -> {
                val status = RemoveAdsPurchases.evaluate(purchases.map { it.snapshot() })
                when {
                    status.owned && !adFree.value -> Telemetry.event("remove_ads_purchased")
                    status.pending -> Telemetry.event("remove_ads_pending")
                }
                apply(status, fullList = false)
            }
            // Куплено на другом устройстве или до переустановки: полный запрос восстановит покупку.
            BillingResponseCode.ITEM_ALREADY_OWNED -> queryPurchases()
            BillingResponseCode.USER_CANCELED -> Telemetry.event("remove_ads_cancelled")
            else -> {
                failed("billing_flow", result)
                noticeState.value = PurchaseNotice.Failed(RemoveAdsLoading.problem(result.responseCode))
            }
        }
    }

    private fun apply(status: RemoveAdsStatus, fullList: Boolean) {
        val next = RemoveAdsPurchases.nextAdFree(adFreeState.value, status, fullList)
        if (next != adFreeState.value) {
            adFreeState.value = next
            prefs.edit { putBoolean(KEY_AD_FREE, next) }
        }
        offerState.update { it.copy(pending = status.pending) }
        status.tokensToAcknowledge.forEach { token ->
            client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(token).build()) { ack ->
                if (ack.responseCode != BillingResponseCode.OK) Log.w(TAG, "Acknowledge failed: ${ack.describe()}")
            }
        }
    }

    private fun ProductDetails.OneTimePurchaseOfferDetails.snapshot() = OfferSnapshot(
        offerId = offerId,
        token = offerToken.orEmpty(),
        formattedPrice = formattedPrice,
        priceMicros = priceAmountMicros,
        fullPriceMicros = fullPriceMicros,
        percent = discountDisplayInfo?.percentageDiscount,
        startsAt = validTimeWindow?.startTimeMillis,
        endsAt = validTimeWindow?.endTimeMillis,
    )

    private fun Purchase.snapshot() = PurchaseSnapshot(
        // Billing 9.2: getProducts() устарел, список товаров покупки — getProductsList().
        products = productsList.map { it.productId },
        purchased = purchaseState == Purchase.PurchaseState.PURCHASED,
        pending = purchaseState == Purchase.PurchaseState.PENDING,
        acknowledged = isAcknowledged,
        token = purchaseToken,
    )

    private fun onMain(block: () -> Unit) { main.post(block) }

    private fun BillingResult.describe() = "$responseCode $debugMessage"

    private fun failed(type: String, result: BillingResult?, details: Map<String, Any> = emptyMap()) {
        result?.let { Log.w(TAG, "Purchase failed: ${it.describe()}") }
        Telemetry.event("remove_ads_failed", buildMap {
            put("error_type", type)
            if (result != null) put("response_code", result.responseCode.toLong())
            putAll(details)
        })
    }

    private companion object {
        const val TAG = "PlayPurchases"
        const val KEY_AD_FREE = "ad_free"
    }
}
