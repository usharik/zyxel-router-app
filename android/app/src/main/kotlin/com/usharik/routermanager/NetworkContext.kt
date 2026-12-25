package com.usharik.routermanager

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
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
    val link = when {
        caps == null -> LinkKind.NONE
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> LinkKind.VPN
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkKind.WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkKind.ETHERNET
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkKind.CELLULAR
        else -> LinkKind.OTHER
    }
    // Шлюз берётся у Wi-Fi или Ethernet, даже если активна VPN или мобильная сеть: роутер — там.
    val local = active?.takeIf { isLocal(caps) } ?: localNetwork(context, cm)
    val gateway = local?.let(cm::getLinkProperties)?.routes
        ?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address && !it.gateway!!.isAnyLocalAddress }
        ?.gateway?.hostAddress
        ?.takeIf(RouterClient::isPrivateIPv4)
    NetworkContext(link, gateway)
}.getOrDefault(NetworkContext.UNKNOWN)

/**
 * Сама сеть Wi-Fi или Ethernet. У VPN поверх Wi-Fi в свойствах есть и VPN, и Wi-Fi, но шлюза роутера в ней нет:
 * туннель локальной сетью не считается.
 */
private fun isLocal(c: NetworkCapabilities?) = c != null && !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
    (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))

private fun localNetwork(context: Context, cm: ConnectivityManager): Network? =
    LocalNetworks.all(context).firstOrNull { isLocal(cm.getNetworkCapabilities(it)) }

/**
 * Сеть, через которую надо обращаться к роутеру, если Android сам пошёл бы не туда: телефон в Wi-Fi, но основной
 * выбрана мобильная сеть (у Wi-Fi нет интернета или он слабый). Запрос к 192.168.x.x уходил бы оператору и кончался
 * тайм-аутом. null — обычный путь: основная сеть и есть Wi-Fi, другой нет, или включён VPN (обойти его система может
 * и не дать, а многие VPN сами пропускают локальные адреса).
 */
internal fun routeToRouter(context: Context): Network? = runCatching {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val caps = cm.activeNetwork?.let(cm::getNetworkCapabilities)
    if (isLocal(caps) || caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) null else localNetwork(context, cm)
}.getOrNull()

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
    /** HTTPS по адресу есть, но защищённое соединение не устанавливается: у прошивки устаревшее шифрование. */
    data object OldTls : UnreachableHint
    /**
     * Роутер телефона не пускает на свою страницу ни по HTTPS, ни по HTTP: так бывает в гостевой сети, за повторителем
     * и при раздаче интернета с другого телефона.
     */
    data object SettingsClosed : UnreachableHint
    /** Веб-интерфейс по адресу есть, но не такой, как у поддерживаемых моделей; [name] — модель или производитель, если узнали. */
    data class Unsupported(val name: String?) : UnreachableHint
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

/** Почему роутер не ответил — код для аналитики (параметр `cause`), без адресов. */
internal enum class UnreachableCause(val code: String) {
    NO_WIFI("no_wifi"), VPN("vpn"), OTHER_ADDRESS("other_address"),
    /** HTTPS отвечает, но рукопожатие TLS не проходит. */
    TLS("tls"),
    /** Порт HTTPS закрыт, а по HTTP страница есть: чаще всего чужой или старый роутер. */
    HTTP_ONLY("http_only"),
    /** По HTTP страница есть, а HTTPS молчит. */
    HTTPS_TIMEOUT("https_timeout"),
    /** Устройство на месте, но оба порта закрыты: повторитель, точка доступа, раздача с телефона. */
    CLOSED("closed"),
    /** Не отвечает ничего: гостевая сеть, изоляция клиентов или по адресу никого нет. */
    SILENT("silent"),
    UNKNOWN("unknown"),
}

/** Причина по тому, что знает телефон ([hint]), по ошибке HTTPS ([io], см. [RouterClient.ioErrorKind]) и отпечатку. */
internal fun unreachableCause(hint: UnreachableHint?, io: String, fingerprint: RouterFingerprint?): UnreachableCause {
    // У клиента вид ошибки часто теряется («connect» без кода): точнее его видит сырой сокет отпечатка.
    val https = fingerprint?.httpsError?.ifEmpty { null } ?: io
    return when {
        hint == UnreachableHint.NoWifi -> UnreachableCause.NO_WIFI
        hint == UnreachableHint.Vpn -> UnreachableCause.VPN
        hint is UnreachableHint.OtherAddress -> UnreachableCause.OTHER_ADDRESS
        io.startsWith("tls") || https.startsWith("tls") -> UnreachableCause.TLS
        fingerprint == null -> UnreachableCause.UNKNOWN
        fingerprint.httpStatus != 0 -> if (https == "timeout") UnreachableCause.HTTPS_TIMEOUT else UnreachableCause.HTTP_ONLY
        https == "refused" || https == "connect" -> UnreachableCause.CLOSED
        https == "timeout" || https == "no_route" -> UnreachableCause.SILENT
        else -> UnreachableCause.UNKNOWN
    }
}

/**
 * Уточнение подсказки по ответу на HTTP (порт 80) по тому же адресу и по причине. Меняются только подсказки
 * «не отвечает» и «общая»: про другой адрес, VPN и отсутствие Wi-Fi телефон знает точнее.
 */
internal fun refineHint(hint: UnreachableHint, vendor: RouterVendor, cause: UnreachableCause = UnreachableCause.UNKNOWN): UnreachableHint {
    if (hint != UnreachableHint.NotResponding && hint != UnreachableHint.Generic) return hint
    return when {
        vendor.display != null && vendor != RouterVendor.ZYXEL -> UnreachableHint.NotZyxel(vendor.display)
        cause == UnreachableCause.TLS -> UnreachableHint.OldTls
        vendor == RouterVendor.ZYXEL -> UnreachableHint.ZyxelHttpOnly
        // Только если адрес — точно роутер телефона: иначе вероятнее опечатка в адресе, о ней говорит «общая» подсказка.
        hint == UnreachableHint.NotResponding && (cause == UnreachableCause.CLOSED || cause == UnreachableCause.SILENT) -> UnreachableHint.SettingsClosed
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
    UnreachableHint.OldTls -> "old_tls"
    UnreachableHint.SettingsClosed -> "settings_closed"
    is UnreachableHint.Unsupported -> "unsupported"
}

/**
 * Подсказка к отказу «роутер не поддерживается»: известный производитель — не Zyxel, иначе — «эта модель пока не
 * поддерживается» с названием, если его удалось узнать (модель из `getBasicInformation` или со страницы входа).
 */
internal fun unsupportedHint(basicModel: String, fingerprint: RouterFingerprint?): UnreachableHint {
    val vendor = fingerprint?.vendor
    if (vendor != null && vendor.display != null && vendor != RouterVendor.ZYXEL && fingerprint.model.isEmpty()) return UnreachableHint.NotZyxel(vendor.display)
    return UnreachableHint.Unsupported(basicModel.ifEmpty { null } ?: fingerprint?.displayName)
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
    CUDY("cudy", "Cudy", "cudy"),
    RUIJIE("ruijie", "Ruijie", "ruijie", "reyee"),
    CISCO("cisco", "Cisco", "cisco"),
    SERCOMM("sercomm", "Sercomm", "sercomm"),
    ARCADYAN("arcadyan", "Arcadyan", "arcadyan"),
    ASKEY("askey", "Askey", "askey"),
    ACTIONTEC("actiontec", "Actiontec", "actiontec"),
    ARRIS("arris", "ARRIS", "arris", "surfboard"),
    HITRON("hitron", "Hitron", "hitron"),
    COMTREND("comtrend", "Comtrend", "comtrend"),
    FIBERHOME("fiberhome", "FiberHome", "fiberhome"),
    // Оптические терминалы, частые у провайдеров Южной Азии. «cdata» без дефиса не берём: это «<![CDATA[» в HTML.
    VSOL("vsol", "V-SOL", "v-sol", "vsol"),
    BDCOM("bdcom", "BDCOM", "bdcom"),
    CDATA("cdata", "C-Data", "c-data"),
    SYROTECH("syrotech", "Syrotech", "syrotech"),
    GENEXIS("genexis", "Genexis", "genexis"),
    // Провайдерские названия на странице входа, когда производитель не назван.
    JIO("jio", "JioFiber", "jiofiber", "jio"),
    AIRTEL("airtel", "Airtel", "airtel"),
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

        /** Производитель по обозначению модели, если страница его не назвала: только серии, которые ни с кем не спутать. */
        fun ofModel(model: String): RouterVendor? = when {
            HUAWEI_ONT.containsMatchIn(model) -> HUAWEI
            TPLINK_ROUTER.containsMatchIn(model) -> TPLINK
            else -> null
        }

        /** Оптические терминалы Huawei: HG8145X6, HS8145C5, EG8145V5 (HG6… не берём: их делает и FiberHome). */
        private val HUAWEI_ONT = Regex("""^(?:HG8|HS8|EG8)\d{3}""")
        private val TPLINK_ROUTER = Regex("""^(?:TL-W|TD-W|TL-MR)""")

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

/** Что известно о роутере до входа, без пароля: экран входа показывает это сразу. Вход не блокирует ни один ответ. */
sealed interface RouterCheck {
    data object Checking : RouterCheck
    /** Отвечает как поддерживаемые Zyxel; [name] — модель и прошивка, пусто — не назвался. */
    data class Supported(val name: String) : RouterCheck
    /** По адресу другой производитель или незнакомый веб-интерфейс. */
    data class Unsupported(override val hint: UnreachableHint) : RouterCheck
    /** Не удалось определить; [hint] — что проверить, если это понятно. */
    data class Unknown(override val hint: UnreachableHint?) : RouterCheck

    val hint: UnreachableHint? get() = null
}

/** Итог проверки для аналитики. */
internal fun RouterCheck.code(): String = when (this) {
    RouterCheck.Checking -> "checking"
    is RouterCheck.Supported -> "supported"
    is RouterCheck.Unsupported -> "unsupported"
    is RouterCheck.Unknown -> "unknown"
}

/** Подсказка к молчащему адресу → итог проверки: чужой производитель — «не поддерживается», остальное — «не определить». */
internal fun checkOfUnreachable(hint: UnreachableHint): RouterCheck =
    if (hint is UnreachableHint.NotZyxel) RouterCheck.Unsupported(hint) else RouterCheck.Unknown(hint)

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

/** Сколько ждать после блокировки входа роутером: сколько он назвал, а если не назвал или назвал нелепое — минуту или час. */
internal fun lockSeconds(reported: Int): Int = if (reported <= 0) 60 else reported.coerceAtMost(3600)

/**
 * Отказ, после которого пароль мог дойти до роутера: такие отказы подряд включают паузу. «Недоступен» и смена
 * сертификата пароль не отправляли, а у блокировки роутера своя пауза.
 */
internal fun countsTowardsCooldown(e: RouterException): Boolean = when (e) {
    is RouterException.InvalidCredentials, is RouterException.LoginRejected, is RouterException.DataRefused,
    is RouterException.DuplicateSession, is RouterException.TooManySessions, is RouterException.LoginUnreadable,
    is RouterException.BadLoginData, is RouterException.SessionExpired -> true
    // Пароль ушёл, только если отказ пришёл на сам вход; при проверке до входа он не отправлялся.
    is RouterException.UnsupportedRouter -> e.endpoint == "UserLogin"
    else -> false
}
