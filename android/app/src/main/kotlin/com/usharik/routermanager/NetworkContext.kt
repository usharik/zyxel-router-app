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
    /** По адресу отвечает веб-интерфейс роутера другого производителя ([vendor] — название для экрана). */
    data class NotZyxel(val vendor: String) : UnreachableHint
    /** По адресу отвечает Zyxel, но только по HTTP: доступ по HTTPS из локальной сети выключен или прошивка старая. */
    data object ZyxelHttpOnly : UnreachableHint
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

/**
 * Вход не начинается вовсе: адрес локальный, а телефон не в Wi-Fi и не в Ethernet (мобильная сеть или без сети).
 * Такой вход всё равно закончился бы таймаутом через десятки секунд, а человек решил бы, что приложение не работает.
 * Публичный адрес или имя (удалённый доступ к роутеру) не трогаем: он может работать и через мобильную сеть.
 */
internal fun needsWifiBeforeLogin(address: String, net: NetworkContext): Boolean =
    net.gateway == null && (net.link == LinkKind.CELLULAR || net.link == LinkKind.NONE) && RouterClient.isPrivateIPv4(RouterClient.hostOf(address))

/**
 * Уточнение подсказки по ответу на HTTP (порт 80) по тому же адресу. Меняются только подсказки «не отвечает» и
 * «общая»: про другой адрес, VPN и отсутствие Wi-Fi телефон знает точнее.
 */
internal fun refineHint(hint: UnreachableHint, vendor: RouterVendor): UnreachableHint {
    if (hint != UnreachableHint.NotResponding && hint != UnreachableHint.Generic) return hint
    return when {
        vendor == RouterVendor.ZYXEL -> UnreachableHint.ZyxelHttpOnly
        vendor.display != null -> UnreachableHint.NotZyxel(vendor.display)
        else -> hint
    }
}

/** Код подсказки для аналитики. */
internal fun UnreachableHint.code(): String = when (this) {
    UnreachableHint.NoWifi -> "no_wifi"
    UnreachableHint.Vpn -> "vpn"
    is UnreachableHint.OtherAddress -> "other_address"
    UnreachableHint.NotResponding -> "not_responding"
    UnreachableHint.Generic -> "generic"
    is UnreachableHint.NotZyxel -> "not_zyxel"
    UnreachableHint.ZyxelHttpOnly -> "zyxel_http_only"
}

/**
 * Производитель устройства по адресу роутера, узнанный по его веб-странице на порту 80. [code] уходит в аналитику
 * (параметр vendor события login_failed) вместо адреса, заголовков или заголовка страницы — в них бывают имена сетей.
 * Порядок важен: Keenetic раньше Zyxel (старые модели назывались «ZyXEL Keenetic», но API у них другой).
 */
enum class RouterVendor(val code: String, val display: String?, vararg val markers: String) {
    KEENETIC("keenetic", "Keenetic", "keenetic", "ndms"),
    ZYXEL("zyxel", "Zyxel", "zyxel"),
    TPLINK("tplink", "TP-Link", "tp-link", "tplink", "tp_link"),
    MERCUSYS("mercusys", "Mercusys", "mercusys"),
    ASUS("asus", "ASUS", "asuswrt", "asus"),
    NETGEAR("netgear", "NETGEAR", "netgear"),
    HUAWEI("huawei", "Huawei", "huawei", "hg8245", "echolife"),
    ZTE("zte", "ZTE", "zte"),
    MIKROTIK("mikrotik", "MikroTik", "mikrotik", "routeros"),
    FRITZ("fritz", "FRITZ!Box", "fritz!box", "fritzbox", "avm"),
    LINKSYS("linksys", "Linksys", "linksys"),
    DLINK("dlink", "D-Link", "d-link", "dlink"),
    TENDA("tenda", "Tenda", "tenda"),
    XIAOMI("xiaomi", "Xiaomi", "miwifi", "xiaomi"),
    SAGEMCOM("sagemcom", "Sagemcom", "sagemcom"),
    TECHNICOLOR("technicolor", "Technicolor", "technicolor", "thomson"),
    NOKIA("nokia", "Nokia", "nokia"),
    UBIQUITI("ubiquiti", "Ubiquiti", "ubiquiti", "unifi", "airos"),
    OPENWRT("openwrt", "OpenWrt", "openwrt", "luci"),
    NETIS("netis", "Netis", "netis"),
    TOTOLINK("totolink", "TOTOLINK", "totolink"),
    /** На порту 80 ответили, но производитель не узнан. */
    UNKNOWN("unknown", null),
    /** На порту 80 никто не ответил. */
    NO_ANSWER("no_http", null),
    ;

    companion object {
        /** Производитель по сырому ответу HTTP: заголовки (Server, WWW-Authenticate, Location) и начало страницы. */
        fun of(response: String?): RouterVendor {
            if (response == null) return NO_ANSWER
            val text = response.lowercase()
            return entries.firstOrNull { v -> v.markers.any { marker -> containsWord(text, marker) } } ?: UNKNOWN
        }

        /** Метка как отдельное слово: «zte» не должно находиться в «gazette», «avm» — в «javmail». */
        private fun containsWord(text: String, marker: String): Boolean {
            var from = 0
            while (true) {
                val i = text.indexOf(marker, from)
                if (i < 0) return false
                val before = text.getOrNull(i - 1)
                val after = text.getOrNull(i + marker.length)
                if ((before == null || !before.isLetterOrDigit()) && (after == null || !after.isLetterOrDigit())) return true
                from = i + 1
            }
        }
    }
}

/**
 * Кто отвечает по HTTP на адресе роутера: GET / на порт 80 за [timeoutMs]. Через сокет, а не системный клиент:
 * Android запрещает приложениям незашифрованный HTTP. Пароль и куки не отправляются.
 */
internal fun probeRouterVendor(address: String, timeoutMs: Long = 2_500): RouterVendor {
    val host = RouterClient.hostOf(address)
    if (!RouterClient.isPrivateIPv4(host)) return RouterVendor.NO_ANSWER
    val response = runCatching { httpExchange(java.net.URL("http://$host/"), System.currentTimeMillis() + timeoutMs, limit = 16 * 1024) }.getOrNull()
    return RouterVendor.of(response)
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
