package com.usharik.routermanager

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address

/** Через что телефон сейчас в сети. VPN отдельно: он может уводить запросы к адресу роутера в туннель. */
enum class LinkKind { WIFI, ETHERNET, CELLULAR, VPN, NONE, OTHER }

/**
 * Сеть телефона глазами экрана входа: тип подключения и шлюз по умолчанию локальной сети (Wi-Fi или Ethernet).
 * Шлюз — это адрес роутера, к которому телефон подключён; он остаётся на телефоне и в аналитику не уходит.
 */
data class NetworkContext(val link: LinkKind, val gateway: String? = null) {
    companion object { val UNKNOWN = NetworkContext(LinkKind.OTHER) }
}

/** Сеть телефона по данным Android. Без разрешений сверх ACCESS_NETWORK_STATE. */
fun currentNetwork(context: Context): NetworkContext = runCatching {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return NetworkContext.UNKNOWN
    val active = cm.activeNetwork
    val caps = active?.let(cm::getNetworkCapabilities)
    fun localCaps(c: NetworkCapabilities?) = c != null && (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    val link = when {
        caps == null -> LinkKind.NONE
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> LinkKind.VPN
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkKind.WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkKind.ETHERNET
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkKind.CELLULAR
        else -> LinkKind.OTHER
    }
    // Шлюз берётся у Wi-Fi или Ethernet, даже если активна VPN или мобильная сеть: роутер — там.
    @Suppress("DEPRECATION")
    val local = active?.takeIf { localCaps(caps) } ?: cm.allNetworks.firstOrNull { localCaps(cm.getNetworkCapabilities(it)) }
    val gateway = local?.let(cm::getLinkProperties)?.routes
        ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address && !it.gateway!!.isAnyLocalAddress }
        ?.gateway?.hostAddress
        ?.takeIf(RouterClient::isPrivateIPv4)
    NetworkContext(link, gateway)
}.getOrDefault(NetworkContext.UNKNOWN)

/** Подсказка под ошибкой «роутер недоступен»: что, судя по сети телефона, вероятнее всего не так. */
sealed interface UnreachableHint {
    /** Телефон не в Wi-Fi: запросы к локальному адресу идут в никуда. */
    data object NoWifi : UnreachableHint
    /** Включён VPN: запросы к адресу роутера могут уходить в туннель. */
    data object Vpn : UnreachableHint
    /** Роутер телефона — по другому адресу; его можно подставить одной кнопкой. */
    data class OtherAddress(val gateway: String) : UnreachableHint
    /** Адрес совпадает с роутером телефона, но HTTPS не отвечает: скорее всего, роутер не Zyxel или старая прошивка. */
    data object NotResponding : UnreachableHint
    /** Шлюз неизвестен: общая проверка. */
    data object Generic : UnreachableHint
}

internal fun unreachableHint(address: String, net: NetworkContext): UnreachableHint {
    val host = RouterClient.hostOf(address)
    return when {
        net.gateway != null && net.gateway != host -> UnreachableHint.OtherAddress(net.gateway)
        net.link == LinkKind.VPN -> UnreachableHint.Vpn
        net.gateway == host -> UnreachableHint.NotResponding
        net.link == LinkKind.NONE || net.link == LinkKind.CELLULAR -> UnreachableHint.NoWifi
        else -> UnreachableHint.Generic
    }
}

/** Код подсказки для аналитики. */
internal fun UnreachableHint.code(): String = when (this) {
    UnreachableHint.NoWifi -> "no_wifi"
    UnreachableHint.Vpn -> "vpn"
    is UnreachableHint.OtherAddress -> "other_address"
    UnreachableHint.NotResponding -> "not_responding"
    UnreachableHint.Generic -> "generic"
}

/** Совпадает ли введённый адрес с роутером телефона — для аналитики, без самих адресов. */
internal fun gatewayMatch(address: String, net: NetworkContext): String = when (net.gateway) {
    null -> "unknown"
    RouterClient.hostOf(address) -> "same"
    else -> "differs"
}

internal fun LinkKind.code(): String = name.lowercase()

/**
 * Пауза перед следующим входом после [failures] отказов роутера подряд. Первые два отказа — без паузы (опечатка в
 * пароле), дальше 10, 30 и 60 секунд: частые повторы занимают сессии роутера и могут заблокировать учётную запись.
 */
internal fun loginCooldownMs(failures: Int): Long = when {
    failures < 3 -> 0
    failures == 3 -> 10_000
    failures == 4 -> 30_000
    else -> 60_000
}

/**
 * Отказ, после которого пароль мог дойти до роутера: такие отказы подряд включают паузу. «Недоступен» и смена
 * сертификата пароль не отправляли, а у блокировки роутера своя пауза.
 */
internal fun countsTowardsCooldown(e: RouterException): Boolean = when (e) {
    is RouterException.InvalidCredentials, is RouterException.LoginRejected, is RouterException.DataRefused,
    is RouterException.DuplicateSession, is RouterException.TooManySessions, is RouterException.LoginUnreadable,
    is RouterException.BadLoginData, is RouterException.SessionExpired -> true
    else -> false
}
