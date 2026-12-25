package com.usharik.routermanager

// Чистая логика рекламы и покупки «без рекламы»: без Android, покрывается JVM-тестами.

/** Идентификатор разовой покупки в Play Console (Монетизация → Разовые продукты). */
const val REMOVE_ADS_PRODUCT_ID = "remove_ads"

/** Покупка Play, сведённая к полям, нужным для решения «реклама отключена». */
data class PurchaseSnapshot(val products: List<String>, val purchased: Boolean, val pending: Boolean, val acknowledged: Boolean, val token: String)

data class RemoveAdsStatus(val owned: Boolean, val pending: Boolean, val tokensToAcknowledge: List<String>)

/** Что показывает интерфейс про покупку: цена из Play (null, пока неизвестна), ожидающая оплата и действующая скидка. */
data class RemoveAdsOffer(val formattedPrice: String? = null, val pending: Boolean = false, val sale: RemoveAdsSale? = null)

/** Скидка Play на отключение рекламы: [fullPrice] — цена без неё, [endsAt] — конец действия (мс Unix, не включая). */
data class RemoveAdsSale(val offerId: String, val percent: Int, val fullPrice: String, val endsAt: Long?)

/** Предложение Play на покупку, сведённое к полям выбора; [offerId] null — базовая цена варианта покупки. */
data class OfferSnapshot(
    val offerId: String?,
    val token: String,
    val formattedPrice: String,
    val priceMicros: Long,
    val fullPriceMicros: Long? = null,
    val percent: Int? = null,
    val startsAt: Long? = null,
    val endsAt: Long? = null,
)

/** Цена и скидка для кнопок «Отключить рекламу». */
data class RemoveAdsChoice(val offer: OfferSnapshot, val sale: RemoveAdsSale?)

object RemoveAdsOffers {
    /**
     * Самое дешёвое предложение, действующее в [now]. Скидка (например, рождественская) заводится в Play Console как
     * предложение варианта покупки; когда её срок выходит, Play перестаёт её отдавать, но список мог быть получен раньше.
     */
    fun choose(offers: List<OfferSnapshot>, now: Long): RemoveAdsChoice? {
        val active = offers.filter { it.token.isNotEmpty() && (it.startsAt ?: Long.MIN_VALUE) <= now && now < (it.endsAt ?: Long.MAX_VALUE) }
        val best = active.minByOrNull { it.priceMicros } ?: return null
        val base = active.firstOrNull { it.offerId == null }
        val full = best.fullPriceMicros ?: base?.priceMicros
        val fullText = base?.formattedPrice
        val sale = if (best.offerId != null && full != null && fullText != null && full > best.priceMicros) {
            val percent = best.percent ?: Math.round(100.0 * (full - best.priceMicros) / full).toInt()
            RemoveAdsSale(best.offerId, percent, fullText, best.endsAt)
        } else null
        return RemoveAdsChoice(best, sale)
    }
}

/** Почему покупку сейчас не сделать: от этого зависит, что посоветовать пользователю. */
enum class PurchaseProblem {
    /** Google Play не продаёт на этом телефоне или этому аккаунту (нет аккаунта, страна, старый Play). */
    BILLING_UNAVAILABLE,
    /** Play на связи, но этого товара аккаунту не предлагает. */
    NO_PRODUCT,
    /** Нет связи с Play или временный сбой: стоит повторить. */
    PLAY_ERROR,
}

/** Что происходит с начатой покупкой, для сообщения внизу экрана. */
sealed interface PurchaseNotice {
    data object Loading : PurchaseNotice
    data class Failed(val problem: PurchaseProblem) : PurchaseNotice
}

object RemoveAdsLoading {
    /** Сколько ждать Play после нажатия «Отключить рекламу», если цена ещё не загружена. */
    const val BUY_TIMEOUT_MS = 15_000L
    /** Пауза между попытками, пока пользователь ждёт. */
    const val BUY_RETRY_MS = 2_000L
    private val BACKGROUND_RETRIES = listOf(3_000L, 15_000L, 60_000L)

    /** Через сколько повторить загрузку цены в фоне после [failures] неудач подряд; null — ждать возвращения в приложение. */
    fun retryDelayMs(failures: Int): Long? = BACKGROUND_RETRIES.getOrNull(failures - 1)

    /** Причина по коду ответа Play ([com.android.billingclient.api.BillingClient.BillingResponseCode]); null — ответа не было. */
    fun problem(responseCode: Int?): PurchaseProblem = when (responseCode) {
        3, -2 -> PurchaseProblem.BILLING_UNAVAILABLE   // BILLING_UNAVAILABLE, FEATURE_NOT_SUPPORTED
        4 -> PurchaseProblem.NO_PRODUCT                // ITEM_UNAVAILABLE
        else -> PurchaseProblem.PLAY_ERROR
    }
}

object RemoveAdsPurchases {
    /**
     * Новое значение «без рекламы». Покупку выдаёт любой ответ, а отзывает (возврат денег) только полный список
     * покупок, начатый после последнего обновления: иначе запрос, ушедший до покупки, отменил бы её.
     */
    fun nextAdFree(current: Boolean, status: RemoveAdsStatus, fullList: Boolean): Boolean =
        if (status.owned || fullList) status.owned else current

    fun evaluate(purchases: List<PurchaseSnapshot>): RemoveAdsStatus {
        val removeAds = purchases.filter { REMOVE_ADS_PRODUCT_ID in it.products }
        val owned = removeAds.filter { it.purchased }
        return RemoveAdsStatus(
            owned = owned.isNotEmpty(),
            pending = owned.isEmpty() && removeAds.any { it.pending },
            // Play возвращает деньги за покупку, не подтверждённую за три дня.
            tokensToAcknowledge = owned.filterNot { it.acknowledged }.map { it.token },
        )
    }
}

/** Повод для полноэкранной рекламы: естественная пауза, когда пользователь закончил дело. */
enum class AdBreak(val analyticsName: String) {
    /** Роутер ушёл в перезагрузку: пользователь всё равно ждёт несколько минут. */
    REBOOT("reboot"),
    /** Профиль родительского контроля сохранён или удалён, диалог закрыт. */
    CHANGE_SAVED("change_saved"),
}

/** Пауза и момент действия пользователя, после которого она наступила (SystemClock.elapsedRealtime). */
data class AdBreakEvent(val reason: AdBreak, val actionAt: Long)

/** Всё, от чего зависит частота рекламы и предложений; время — миллисекунды Unix, хранится между запусками. */
data class AdPacingState(
    /** Первый запуск после установки (или после обновления до версии с рекламой). */
    val firstLaunchAt: Long = 0,
    /** Сколько раз приложение успешно подключалось к роутеру (не чаще раза за запуск процесса). */
    val sessions: Int = 0,
    /** Сохранённых изменений с последней полноэкранной рекламы. */
    val changesSinceAd: Int = 0,
    val lastInterstitialAt: Long = 0,
    /** Когда пользователь ответил на предложение отключить рекламу (купил или «не сейчас»). */
    val offerHandledAt: Long = 0,
    val reviewAskedAt: Long = 0,
    val reviewAskedVersion: Int = 0,
    /** Скидка ([RemoveAdsSale.offerId]), о которой пользователь уже узнал: купил или ответил «не сейчас». */
    val saleSeen: String = "",
)

/**
 * Правила, чтобы реклама не раздражала:
 * - первые [GRACE_MS] после установки полноэкранной рекламы нет совсем;
 * - полноэкранная реклама — только в паузах ([AdBreak]) и не чаще раза в [MIN_INTERSTITIAL_INTERVAL_MS];
 *   после сохранения изменений — лишь каждое [CHANGES_PER_AD]-е;
 * - никогда во время ввода, при открытом окне и после нового касания экрана ([interfaceIdle]), не на экране входа;
 * - предложение отключить рекламу — карточкой после [OFFER_AFTER_SESSIONS] подключений, затем раз в [OFFER_REPEAT_MS],
 *   и диалогом сразу после закрытой рекламы, но не чаще раза в [AFTER_AD_OFFER_REPEAT_MS];
 * - о скидке карточка сообщает всем сразу, без порога подключений, и один раз на каждую скидку ([saleOfferDue]).
 */
object AdPacing {
    const val GRACE_MS = 24 * 60 * 60 * 1000L
    const val MIN_INTERSTITIAL_INTERVAL_MS = 20 * 60 * 1000L
    const val CHANGES_PER_AD = 3
    const val OFFER_AFTER_SESSIONS = 5
    const val OFFER_REPEAT_MS = 30L * 24 * 60 * 60 * 1000
    const val AFTER_AD_OFFER_REPEAT_MS = 7L * 24 * 60 * 60 * 1000
    const val REVIEW_AFTER_SESSIONS = 4
    const val REVIEW_REPEAT_MS = 90L * 24 * 60 * 60 * 1000

    fun launched(state: AdPacingState, now: Long) = if (state.firstLaunchAt == 0L) state.copy(firstLaunchAt = now) else state

    fun sessionStarted(state: AdPacingState) = state.copy(sessions = state.sessions + 1)

    fun changeSaved(state: AdPacingState) = state.copy(changesSinceAd = state.changesSinceAd + 1)

    fun interstitialShown(state: AdPacingState, now: Long) = state.copy(changesSinceAd = 0, lastInterstitialAt = now)

    fun offerHandled(state: AdPacingState, now: Long, saleId: String? = null) =
        state.copy(offerHandledAt = now, saleSeen = saleId ?: state.saleSeen)

    fun reviewAsked(state: AdPacingState, now: Long, version: Int) = state.copy(reviewAskedAt = now, reviewAskedVersion = version)

    fun interstitialDue(state: AdPacingState, now: Long, reason: AdBreak): Boolean {
        if (state.firstLaunchAt == 0L || within(state.firstLaunchAt, now, GRACE_MS)) return false
        if (within(state.lastInterstitialAt, now, MIN_INTERSTITIAL_INTERVAL_MS)) return false
        return when (reason) {
            AdBreak.REBOOT -> true
            AdBreak.CHANGE_SAVED -> state.changesSinceAd >= CHANGES_PER_AD
        }
    }

    fun offerDue(state: AdPacingState, now: Long) =
        state.sessions >= OFFER_AFTER_SESSIONS && !within(state.offerHandledAt, now, OFFER_REPEAT_MS)

    /** Объявление о скидке [saleId]: показывается, пока пользователь на него не ответил. */
    fun saleOfferDue(state: AdPacingState, saleId: String) = state.saleSeen != saleId

    fun afterAdOfferDue(state: AdPacingState, now: Long) = !within(state.offerHandledAt, now, AFTER_AD_OFFER_REPEAT_MS)

    /** Просьба об оценке: постоянному пользователю, раз за версию и не чаще раза в [REVIEW_REPEAT_MS]. */
    fun reviewDue(state: AdPacingState, now: Long, version: Int) =
        state.sessions >= REVIEW_AFTER_SESSIONS && state.reviewAskedVersion != version && !within(state.reviewAskedAt, now, REVIEW_REPEAT_MS)

    /** Сколько живёт повод для рекламы: вернувшись в приложение позже, пользователь её не ждёт. */
    const val BREAK_MAX_AGE_MS = 15_000L

    fun breakFresh(actionAt: Long, now: Long) = now - actionAt in 0..BREAK_MAX_AGE_MS

    /**
     * Можно ли показать полноэкранную рекламу прямо сейчас: нет открытых окон и клавиатуры, и пользователь не касался
     * экрана после действия, которое привело к паузе. Иначе реклама выскочила бы посреди следующего дела — лучше
     * пропустить этот повод совсем.
     */
    fun interfaceIdle(overlays: Int, keyboardVisible: Boolean, lastTouchAt: Long, actionAt: Long) =
        overlays == 0 && !keyboardVisible && lastTouchAt <= actionAt

    /**
     * Можно ли собирать аналитику. [privacyRequired] — UMP требует согласия в регионе пользователя (ЕЭЗ,
     * Великобритания, Швейцария); null — регион ещё неизвестен. В таких регионах нужна цель 1 TCF
     * («хранение и доступ к информации на устройстве») из [tcfPurposeConsents] — строки IABTCF_PurposeConsents.
     */
    fun analyticsAllowed(privacyRequired: Boolean?, tcfPurposeConsents: String?) = when (privacyRequired) {
        false -> true
        true -> tcfPurposeConsents?.firstOrNull() == '1'
        null -> false
    }

    /** Часы, переведённые назад, не должны навсегда заблокировать показ: такое время считается прошедшим. */
    private fun within(since: Long, now: Long, period: Long) = since != 0L && now - since in 0 until period
}
