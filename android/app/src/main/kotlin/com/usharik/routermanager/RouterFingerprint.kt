package com.usharik.routermanager

import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/**
 * Что за устройство отвечает по адресу роутера, если войти не удалось: по ответам на GET / по HTTP и HTTPS и по
 * сертификату. Нужен, чтобы назвать устройство на экране («TP-Link Archer C6 пока не поддерживается») и узнать из
 * аналитики, какие модели просят поддержать.
 *
 * В аналитику уходят только коды и обозначения моделей: адреса, заголовки и тексты страниц, поля сертификата —
 * нет (в них бывают имена сетей, серийные номера и MAC).
 */
data class RouterFingerprint(
    /** Производитель по страницам и сертификату (см. [RouterVendor]). */
    val vendor: RouterVendor,
    /** Код ответа на порту 80: 0 — не ответил, -1 — ответил не по HTTP. */
    val httpStatus: Int,
    /** Код ответа по HTTPS на порту адреса: 0 — не ответил, -1 — ответил не по HTTP. */
    val httpsStatus: Int,
    /** Программа веб-сервера из заголовка Server («lighttpd/1.4.59», «mini_httpd»); пусто — не назвалась. */
    val server: String,
    /** Обозначение модели со страницы входа («TL-WR840N», «HG8245H», «C3000Z»); пусто — не нашлось. */
    val model: String,
    /** Производитель по полям сертификата HTTPS: часто единственная подсказка, если страница — пустой каркас на JS. */
    val certVendor: RouterVendor,
    /** Почему не ответил порт 80 и порт HTTPS, одним словом ([RouterClient.ioErrorKind]); пусто — ответил. */
    val httpError: String = "",
    val httpsError: String = "",
    /**
     * Есть ли на порту 80 тот же API Zyxel (`getBasicInformation`), если HTTPS нет; null — не проверяли. Входа по HTTP
     * в приложении нет: это нужно, чтобы понять, сколько таких роутеров он открыл бы.
     */
    val zyxelApiOverHttp: Boolean? = null,
) {
    /** Название для экрана: производитель и модель, что из них известно; null — ничего. */
    val displayName: String?
        get() {
            val brand = vendor.display
            return when {
                model.isEmpty() -> brand
                brand == null || model.contains(brand, ignoreCase = true) -> model
                else -> "$brand $model"
            }
        }

    /** Параметры для событий аналитики: только коды, без адресов. */
    fun params(): Map<String, Any> = buildMap {
        put("fp_vendor", vendor.code)
        put("fp_http", httpStatus)
        put("fp_https", httpsStatus)
        put("fp_cert", certVendor.code)
        if (server.isNotEmpty()) put("fp_server", server)
        if (model.isNotEmpty()) put("fp_model", model)
        if (httpError.isNotEmpty()) put("fp_http_io", httpError)
        if (httpsError.isNotEmpty()) put("fp_https_io", httpsError)
        zyxelApiOverHttp?.let { put("fp_http_api", if (it) "yes" else "no") }
    }

    companion object {
        val NONE = RouterFingerprint(RouterVendor.NO_ANSWER, 0, 0, "", "", RouterVendor.NO_ANSWER)

        /** Разбор сырых ответов: [http] и [https] — строка статуса, заголовки и начало тела; [certificate] — субъект и издатель. */
        fun of(http: String?, https: String?, certificate: String?): RouterFingerprint {
            val certVendor = if (certificate == null) RouterVendor.NO_ANSWER else RouterVendor.of(certificate)
            val model = listOfNotNull(https, http).firstNotNullOfOrNull { modelOf(it).ifEmpty { null } }.orEmpty()
            // Страница точнее сертификата: сертификат бывает от чипа или прошивки, а не от производителя роутера.
            val vendor = listOf(RouterVendor.of(https), RouterVendor.of(http), certVendor).firstOrNull { it.display != null }
                ?: RouterVendor.ofModel(model)
                ?: if (https != null || http != null) RouterVendor.UNKNOWN else RouterVendor.NO_ANSWER
            val server = serverOf(https).ifEmpty { serverOf(http) }
            return RouterFingerprint(vendor, statusOf(http), statusOf(https), server, model, certVendor)
        }

        internal fun statusOf(response: String?): Int {
            if (response == null) return 0
            val m = STATUS_LINE.find(response.substringBefore('\n')) ?: return -1
            return m.groupValues[1].toInt()
        }

        private fun headers(response: String): List<String> =
            response.substringBefore("\r\n\r\n").substringBefore("\n\n").lines().drop(1)

        private fun header(response: String, name: String): String? =
            headers(response).firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()

        /** Первое слово заголовка Server, без комментариев в скобках; только буквы, цифры и «._/-». */
        internal fun serverOf(response: String?): String {
            val value = response?.let { header(it, "Server") } ?: return ""
            return value.substringBefore(' ').lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it in "._/-" }.take(30)
        }

        /**
         * Обозначение модели из заголовка страницы, realm Basic-авторизации, заголовка Server и типичных переменных
         * страницы («modelName = "…"»). Всё тело не просматривается: там бывают MAC и серийные номера.
         */
        internal fun modelOf(response: String): String {
            val sources = buildList {
                TITLE.find(response)?.let { add(it.groupValues[1]) }
                header(response, "WWW-Authenticate")?.let { REALM.find(it)?.let { m -> add(m.groupValues[1]) } }
                header(response, "Server")?.let { add(it) }
                MODEL_VARIABLE.findAll(response).take(5).forEach { add(it.groupValues[2]) }
            }
            return sources.firstNotNullOfOrNull { text -> MODEL.findAll(text.take(200)).map { it.value }.firstOrNull(::looksLikeModel) }.orEmpty()
        }

        /** Отсекает то, что похоже на модель только по форме: шифры, кодировки, MAC и серийные номера. */
        private fun looksLikeModel(token: String): Boolean {
            if (token.length > 20 || NOT_MODEL.matches(token)) return false
            if (token.length >= 8 && token.all { it.isDigit() || it in 'A'..'F' }) return false   // MAC или хеш без разделителей
            return token.count { it.isDigit() } <= 6   // длинные цифры — серийный номер, а не модель
        }

        private val STATUS_LINE = Regex("""^HTTP/\d(?:\.\d)? (\d{3})""")
        private val TITLE = Regex("""<title[^>]*>([^<]{1,200})</title>""", RegexOption.IGNORE_CASE)
        private val REALM = Regex("""realm="([^"]{1,100})"""", RegexOption.IGNORE_CASE)
        private val MODEL_VARIABLE = Regex("""(?i)\b(model_?name|product_?name|device_?model|model_?id|modelname|productname)\b["']?\s*[:=]\s*["']([^"'<>]{2,60})["']""")
        /** «TL-WR840N», «RT-AX58U», «HG8245H», «C3000Z», «EX5601-T1», «Archer C6» (здесь — «C6» не берём: мало цифр). */
        private val MODEL = Regex("""(?<![A-Za-z0-9])[A-Z]{1,5}-?[A-Z]{0,3}[0-9]{2,5}[A-Z0-9]{0,6}(?:[-_][A-Z0-9]{1,6}){0,2}(?![A-Za-z0-9])""")
        private val NOT_MODEL = Regex("""^(?:SHA|AES|RSA|UTF|ISO|IE|HTTP|HTML|CSS|MD|TLS|SSL|IEEE|RFC|DES|GMT|UTC|ECMA|ES|X)[-_]?\d.*""")
    }
}

/**
 * Снимает [RouterFingerprint] с частного адреса: HTTP на порту 80 и HTTPS на порту адреса одновременно, не дольше
 * [timeoutMs]. Отправляется только «GET /» — без пароля и cookie, поэтому HTTPS здесь принимает любой сертификат:
 * его поля нужны лишь для того, чтобы узнать производителя. [bind] привязывает сокет к нужной сети телефона
 * (см. [routeToRouter]). Не на главном потоке.
 */
internal fun fingerprintRouter(address: String, timeoutMs: Long = 3_000, httpPort: Int = 80, bind: (Socket) -> Unit = {}): RouterFingerprint {
    val (host, port) = RouterClient.parseAddress(address) ?: return RouterFingerprint.NONE
    if (!RouterClient.isPrivateIPv4(host)) return RouterFingerprint.NONE
    val deadline = System.currentTimeMillis() + timeoutMs
    return runBlocking(Dispatchers.IO) {
        val http = async { attempt { httpExchange(URL("http://$host:$httpPort/"), deadline, limit = 16 * 1024, bind = bind) } }
        var certificate: String? = null
        val https = async {
            attempt {
                httpExchange(URL("https://$host:${port ?: 443}/"), deadline, trustAnySockets, limit = 16 * 1024, bind = bind) { socket ->
                    val tls = socket as SSLSocket
                    tls.startHandshake()
                    (tls.session.peerCertificates.firstOrNull() as? X509Certificate)?.let {
                        certificate = it.subjectX500Principal.name + "\n" + it.issuerX500Principal.name
                    }
                }
            }
        }
        val (httpsReply, httpsError) = https.await()
        val (httpReply, httpError) = http.await()
        val seen = RouterFingerprint.of(httpReply, httpsReply, certificate).copy(httpError = httpError, httpsError = httpsError)
        // Только HTTP, и это Zyxel или неизвестно кто: проверяем, тот ли там API. Ответ открыт без входа, пароля в запросе нет.
        if (httpsReply != null || httpReply == null || (seen.vendor != RouterVendor.ZYXEL && seen.vendor != RouterVendor.UNKNOWN)) return@runBlocking seen
        val (basic, _) = attempt { httpExchange(URL("http://$host:$httpPort/getBasicInformation"), System.currentTimeMillis() + HTTP_API_TIMEOUT_MS, limit = 16 * 1024, bind = bind) }
        val json = basic?.takeIf { RouterFingerprint.statusOf(it) == 200 }?.let { runCatching { JSONObject(it.substringAfter("\r\n\r\n")) }.getOrNull() }
        val model = str(json?.opt("ModelName"))
        val zyxel = model.isNotEmpty()
        seen.copy(zyxelApiOverHttp = zyxel, vendor = if (zyxel) RouterVendor.ZYXEL else seen.vendor, model = if (zyxel) model.take(20) else seen.model)
    }
}

private const val HTTP_API_TIMEOUT_MS = 1_500L

/** Ответ или вид ошибки одним словом; ответа нет, а исключения не было — вышло время. */
private inline fun attempt(block: () -> String?): Pair<String?, String> =
    try { block().let { it to if (it == null) "timeout" else "" } } catch (e: Exception) { null to RouterClient.ioErrorKind(e) }

/** TLS без проверки сертификата — только для [fingerprintRouter], где ничего секретного не отправляется. */
private val trustAnySockets by lazy {
    val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }.socketFactory
}
