package com.usharik.routermanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Разбор неудачного входа: подсказки по сети телефона, пауза после отказов, коды для аналитики. */
class LoginTroubleTest {
    private fun net(link: LinkKind, gateway: String? = null) = NetworkContext(link, gateway)

    @Test fun phoneOnAnotherRouterSuggestsItsAddress() {
        assertEquals(UnreachableHint.OtherAddress("192.168.0.1"), unreachableHint("192.168.1.1", net(LinkKind.WIFI, "192.168.0.1")))
        // Порт в адресе не мешает сравнению.
        assertEquals(UnreachableHint.NotResponding, unreachableHint("192.168.0.1:8443", net(LinkKind.WIFI, "192.168.0.1")))
        // Другой адрес важнее VPN: его можно подставить одной кнопкой.
        assertEquals(UnreachableHint.OtherAddress("10.0.0.1"), unreachableHint("192.168.1.1", net(LinkKind.VPN, "10.0.0.1")))
    }

    @Test fun hintsWithoutGateway() {
        assertEquals(UnreachableHint.NoWifi, unreachableHint("192.168.1.1", net(LinkKind.CELLULAR)))
        assertEquals(UnreachableHint.NoWifi, unreachableHint("192.168.1.1", net(LinkKind.NONE)))
        assertEquals(UnreachableHint.Vpn, unreachableHint("192.168.1.1", net(LinkKind.VPN)))
        assertEquals(UnreachableHint.Vpn, unreachableHint("192.168.1.1", net(LinkKind.VPN, "192.168.1.1")))
        assertEquals(UnreachableHint.Generic, unreachableHint("192.168.1.1", net(LinkKind.WIFI)))
        assertEquals(UnreachableHint.Generic, unreachableHint("192.168.1.1", NetworkContext.UNKNOWN))
    }

    @Test fun routerOfThePhoneNotAnsweringIsNotResponding() {
        assertEquals(UnreachableHint.NotResponding, unreachableHint("192.168.1.1", net(LinkKind.WIFI, "192.168.1.1")))
        // Wi-Fi без интернета, активна мобильная сеть: адрес тот же — роутер не отвечает, а не «нет Wi-Fi».
        assertEquals(UnreachableHint.NotResponding, unreachableHint("192.168.1.1", net(LinkKind.CELLULAR, "192.168.1.1")))
    }

    @Test fun analyticsCodesHaveNoAddresses() {
        assertEquals("other_address", UnreachableHint.OtherAddress("192.168.0.1").code())
        assertEquals("same", gatewayMatch("192.168.1.1", net(LinkKind.WIFI, "192.168.1.1")))
        assertEquals("differs", gatewayMatch("192.168.1.1", net(LinkKind.WIFI, "192.168.0.1")))
        assertEquals("unknown", gatewayMatch("192.168.1.1", net(LinkKind.CELLULAR)))
        assertEquals("wifi", LinkKind.WIFI.code())
        assertEquals("data_refused", loginFailureReason(RouterException.DataRefused(403)))
    }

    @Test fun cooldownGrowsAfterRepeatedRefusals() {
        assertEquals(0L, loginCooldownMs(0))
        assertEquals("опечатка в пароле — без паузы", 0L, loginCooldownMs(2))
        assertEquals(10_000L, loginCooldownMs(3))
        assertEquals(30_000L, loginCooldownMs(4))
        assertEquals(60_000L, loginCooldownMs(5))
        assertEquals(60_000L, loginCooldownMs(100))
    }

    @Test fun lockTimeIsSane() {
        assertEquals("роутер не назвал время", 60, lockSeconds(0))
        assertEquals(45, lockSeconds(45))
        assertEquals(300, lockSeconds(300))
        assertEquals(3600, lockSeconds(300_000))
    }

    @Test fun onlyRefusalsAfterSendingPasswordCount() {
        assertTrue(countsTowardsCooldown(RouterException.DataRefused(504)))
        assertTrue(countsTowardsCooldown(RouterException.InvalidCredentials))
        assertTrue(countsTowardsCooldown(RouterException.LoginRejected("x")))
        assertFalse("пароль не отправлялся", countsTowardsCooldown(RouterException.Unreachable))
        assertFalse(countsTowardsCooldown(RouterException.CertificateChanged("AB")))
        assertFalse("у блокировки своя пауза", countsTowardsCooldown(RouterException.Locked(60)))
        assertFalse(countsTowardsCooldown(RouterException.BadAddress))
    }

    @Test fun dataRefusedIsALoginFailure() {
        assertTrue(isLoginFailure(RouterException.DataRefused(403)))
        assertFalse(keepPollingAfterReloginFailure(RouterException.DataRefused(403)))
    }

    @Test fun endpointNamesAreApiNamesOnly() {
        assertEquals("getBasicInformation", RouterClient.endpointName("/getBasicInformation"))
        assertEquals("UserLogin", RouterClient.endpointName("/UserLogin"))
        assertEquals("dal:cardpage_status", RouterClient.endpointName("/cgi-bin/DAL?oid=cardpage_status"))
        assertEquals("dal:paren_ctl", RouterClient.endpointName("/cgi-bin/DAL?oid=paren_ctl&Index=3"))
        assertEquals("cgi-bin/LogResult", RouterClient.endpointName("/cgi-bin/LogResult?action=GET_LOG"))
    }

    @Test fun ioErrorsByKind() {
        assertEquals("timeout", RouterClient.ioErrorKind(java.net.SocketTimeoutException("failed to connect to /192.168.1.1 after 30000ms")))
        assertEquals("refused", RouterClient.ioErrorKind(java.net.ConnectException("failed to connect to /192.168.1.1 (port 443): connect failed: ECONNREFUSED (Connection refused)")))
        assertEquals("no_route", RouterClient.ioErrorKind(java.net.ConnectException("connect failed: EHOSTUNREACH (No route to host)")))
        assertEquals("net_unreachable", RouterClient.ioErrorKind(java.net.ConnectException("connect failed: ENETUNREACH (Network is unreachable)")))
        assertEquals("no_route", RouterClient.ioErrorKind(java.net.NoRouteToHostException("x")))
        assertEquals("connect", RouterClient.ioErrorKind(java.net.ConnectException("x")))
        assertEquals("tls_handshake", RouterClient.ioErrorKind(javax.net.ssl.SSLHandshakeException("Handshake failed")))
        assertEquals("tls", RouterClient.ioErrorKind(javax.net.ssl.SSLException("x")))
        assertEquals("socket", RouterClient.ioErrorKind(java.net.SocketException("Connection reset")))
        // Причина внутри обёртки тоже находится.
        assertEquals("timeout", RouterClient.ioErrorKind(java.io.IOException("wrap", java.net.SocketTimeoutException())))
        assertEquals("IOException", RouterClient.ioErrorKind(java.io.IOException("x")))
    }

    @Test fun cellularWithLocalAddressAsksForWifiBeforeLogin() {
        assertTrue(needsWifiBeforeLogin("192.168.1.1", net(LinkKind.CELLULAR)))
        assertTrue(needsWifiBeforeLogin("10.0.0.1:8443", net(LinkKind.NONE)))
        // Wi-Fi без интернета при активной мобильной сети: шлюз есть — вход пробуем.
        assertFalse(needsWifiBeforeLogin("192.168.1.1", net(LinkKind.CELLULAR, "192.168.1.1")))
        // Удалённый доступ по публичному адресу или имени работает и через мобильную сеть.
        assertFalse(needsWifiBeforeLogin("203.0.113.5", net(LinkKind.CELLULAR)))
        assertFalse(needsWifiBeforeLogin("router.example.com", net(LinkKind.CELLULAR)))
        assertFalse(needsWifiBeforeLogin("192.168.1.1", net(LinkKind.WIFI)))
        assertFalse(needsWifiBeforeLogin("192.168.1.1", net(LinkKind.VPN)))
        assertFalse(needsWifiBeforeLogin("192.168.1.1", NetworkContext.UNKNOWN))
    }

    @Test fun vendorFromHttpAnswer() {
        assertEquals(RouterVendor.NO_ANSWER, RouterVendor.of(null))
        assertEquals(RouterVendor.TPLINK, RouterVendor.of("HTTP/1.1 200 OK\r\nServer: lighttpd\r\n\r\n<html><title>TP-LINK</title>"))
        assertEquals(RouterVendor.KEENETIC, RouterVendor.of("HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"ZyXEL Keenetic Lite\"\r\n\r\n"))
        assertEquals(RouterVendor.ZYXEL, RouterVendor.of("HTTP/1.1 200 OK\r\n\r\n<title>Zyxel VMG8623-T50B</title>"))
        assertEquals(RouterVendor.FRITZ, RouterVendor.of("HTTP/1.1 200 OK\r\n\r\n<title>FRITZ!Box</title>"))
        assertEquals(RouterVendor.MIKROTIK, RouterVendor.of("HTTP/1.1 200 OK\r\n\r\n<title>RouterOS router configuration page</title>"))
        // Метка — только отдельным словом.
        assertEquals(RouterVendor.UNKNOWN, RouterVendor.of("HTTP/1.1 302 Found\r\nLocation: https://192.168.1.1/gazette\r\n\r\n"))
        assertEquals("tplink", RouterVendor.TPLINK.code)
    }

    @Test fun fingerprintNamesModelWithoutPersonalData() {
        val tplink = RouterFingerprint.of(
            "HTTP/1.1 200 OK\r\nServer: lighttpd/1.4.59 (Linux)\r\n\r\n<html><title>TL-WR840N</title><p>MAC 001122AABBCC, SN 2219512003456</p>",
            null, null,
        )
        assertEquals("производитель — по обозначению модели", RouterVendor.TPLINK, tplink.vendor)
        assertEquals("TL-WR840N", tplink.model)
        assertEquals("lighttpd/1.4.59", tplink.server)
        assertEquals(200, tplink.httpStatus)
        assertEquals(0, tplink.httpsStatus)
        assertEquals("TP-Link TL-WR840N", tplink.displayName)

        // Модель из переменной страницы, производитель — из сертификата; тело страницы целиком не просматривается.
        val huawei = RouterFingerprint.of(null, "HTTP/1.1 200 OK\r\n\r\n<script>var ProductName = 'HG8245H';</script>", "CN=ont.home,O=Huawei Technologies")
        assertEquals(RouterVendor.HUAWEI, huawei.vendor)
        assertEquals(RouterVendor.HUAWEI, huawei.certVendor)
        assertEquals("HG8245H", huawei.model)
        assertEquals("Huawei HG8245H", huawei.displayName)

        // Ничего похожего на модель: шифры и кодировки, MAC без разделителей, серийные номера.
        assertEquals("", RouterFingerprint.modelOf("HTTP/1.1 200 OK\r\n\r\n<title>SHA256 UTF-8 AB12CD34EF56 S2219512003456</title>"))
        assertEquals("C3000Z", RouterFingerprint.modelOf("HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"C3000Z\"\r\n\r\n"))
        assertEquals(-1, RouterFingerprint.statusOf("SSH-2.0-dropbear"))
        assertEquals(RouterFingerprint.NONE.vendor, RouterFingerprint.of(null, null, null).vendor)

        val params = huawei.params()
        assertEquals("huawei", params["fp_vendor"])
        assertEquals("HG8245H", params["fp_model"])
        assertFalse("адресов в параметрах нет", params.values.any { "192.168" in it.toString() || "ont.home" in it.toString() })
    }

    @Test fun unsupportedHintPrefersModelThenBrand() {
        assertEquals(UnreachableHint.Unsupported("EX9999"), unsupportedHint("EX9999", null))
        assertEquals(UnreachableHint.Unsupported(null), unsupportedHint("", RouterFingerprint.NONE))
        val tplink = RouterFingerprint.NONE.copy(vendor = RouterVendor.TPLINK)
        assertEquals("известный чужой производитель без модели", UnreachableHint.NotZyxel("TP-Link"), unsupportedHint("", tplink))
        assertEquals(UnreachableHint.Unsupported("TP-Link Archer80"), unsupportedHint("", tplink.copy(model = "Archer80")))
        assertEquals("unsupported", UnreachableHint.Unsupported("x").code())
        assertEquals("unsupported_router", loginFailureReason(RouterException.UnsupportedRouter("UserLogin", 404)))
        assertTrue("пароль ушёл", countsTowardsCooldown(RouterException.UnsupportedRouter("UserLogin", 404)))
        assertFalse("до входа пароль не отправлялся", countsTowardsCooldown(RouterException.UnsupportedRouter("getRSAPublickKey", 404)))
    }

    @Test fun httpAnswerRefinesUnreachableHint() {
        assertEquals(UnreachableHint.NotZyxel("TP-Link"), refineHint(UnreachableHint.NotResponding, RouterVendor.TPLINK))
        assertEquals(UnreachableHint.NotZyxel("ASUS"), refineHint(UnreachableHint.Generic, RouterVendor.ASUS))
        assertEquals(UnreachableHint.ZyxelHttpOnly, refineHint(UnreachableHint.NotResponding, RouterVendor.ZYXEL))
        assertEquals(UnreachableHint.NotResponding, refineHint(UnreachableHint.NotResponding, RouterVendor.UNKNOWN))
        assertEquals(UnreachableHint.NotResponding, refineHint(UnreachableHint.NotResponding, RouterVendor.NO_ANSWER))
        // Что знает телефон о своей сети, важнее ответа по HTTP.
        assertEquals(UnreachableHint.NoWifi, refineHint(UnreachableHint.NoWifi, RouterVendor.TPLINK))
        assertEquals(UnreachableHint.OtherAddress("10.0.0.1"), refineHint(UnreachableHint.OtherAddress("10.0.0.1"), RouterVendor.TPLINK))
        assertEquals("not_zyxel", UnreachableHint.NotZyxel("TP-Link").code())
        assertEquals("zyxel_http_only", UnreachableHint.ZyxelHttpOnly.code())
    }

    @Test fun vendorByModelOnlyForUnmistakableSeries() {
        assertEquals(RouterVendor.HUAWEI, RouterVendor.ofModel("HG8145X6"))
        assertEquals(RouterVendor.HUAWEI, RouterVendor.ofModel("HS8145C5"))
        assertEquals("HG6… делает и FiberHome", null, RouterVendor.ofModel("HG6145F"))
        assertEquals(null, RouterVendor.ofModel("P-660HN-51"))
    }

    @Test fun causeOfSilence() {
        val fp = RouterFingerprint.NONE
        val here = UnreachableHint.NotResponding
        assertEquals(UnreachableCause.NO_WIFI, unreachableCause(UnreachableHint.NoWifi, "timeout", null))
        assertEquals(UnreachableCause.VPN, unreachableCause(UnreachableHint.Vpn, "timeout", null))
        assertEquals(UnreachableCause.OTHER_ADDRESS, unreachableCause(UnreachableHint.OtherAddress("10.0.0.1"), "timeout", null))
        assertEquals(UnreachableCause.TLS, unreachableCause(here, "tls_handshake", fp.copy(httpStatus = 200, httpsError = "tls")))
        // Клиент видит только «connect», сырой сокет — что порт закрыт.
        assertEquals(UnreachableCause.HTTP_ONLY, unreachableCause(here, "connect", fp.copy(httpStatus = 200, httpsError = "refused")))
        assertEquals(UnreachableCause.HTTPS_TIMEOUT, unreachableCause(here, "timeout", fp.copy(httpStatus = 200, httpsError = "timeout")))
        assertEquals(UnreachableCause.CLOSED, unreachableCause(here, "connect", fp.copy(httpError = "refused", httpsError = "refused")))
        assertEquals(UnreachableCause.SILENT, unreachableCause(here, "timeout", fp.copy(httpError = "timeout", httpsError = "timeout")))
        assertEquals(UnreachableCause.UNKNOWN, unreachableCause(here, "", null))
        assertEquals("коды разные", UnreachableCause.entries.size, UnreachableCause.entries.map { it.code }.toSet().size)
    }

    @Test fun causeRefinesHint() {
        val here = UnreachableHint.NotResponding
        assertEquals(UnreachableHint.SettingsClosed, refineHint(here, RouterVendor.NO_ANSWER, UnreachableCause.SILENT))
        assertEquals(UnreachableHint.SettingsClosed, refineHint(here, RouterVendor.NO_ANSWER, UnreachableCause.CLOSED))
        assertEquals("шлюз неизвестен — вероятнее ошибка в адресе", UnreachableHint.Generic, refineHint(UnreachableHint.Generic, RouterVendor.NO_ANSWER, UnreachableCause.SILENT))
        assertEquals("у Zyxel есть HTTPS, но старый: включать его незачем", UnreachableHint.OldTls, refineHint(here, RouterVendor.ZYXEL, UnreachableCause.TLS))
        assertEquals("чужому роутеру обновление не поможет", UnreachableHint.NotZyxel("Keenetic"), refineHint(here, RouterVendor.KEENETIC, UnreachableCause.TLS))
        assertEquals(here, refineHint(here, RouterVendor.UNKNOWN, UnreachableCause.HTTP_ONLY))
        assertEquals("old_tls", UnreachableHint.OldTls.code())
        assertEquals("settings_closed", UnreachableHint.SettingsClosed.code())
    }

    @Test fun onlyForeignVendorMeansUnsupported() {
        assertEquals("unsupported", checkOfUnreachable(UnreachableHint.NotZyxel("ASUS")).code())
        assertEquals("unknown", checkOfUnreachable(UnreachableHint.ZyxelHttpOnly).code())
        assertEquals("unknown", checkOfUnreachable(UnreachableHint.SettingsClosed).code())
    }

    /** Роутер только с HTTP: на порту 80 — [api] или чужая страница, порт HTTPS закрыт. */
    private fun httpOnlyRouter(api: String?, check: (RouterFingerprint) -> Unit) {
        val closed = java.net.ServerSocket(0).use { it.localPort }
        java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
            Thread {
                runCatching {
                    while (true) server.accept().use { s ->
                        val request = ByteArray(1024).let { String(it, 0, s.getInputStream().read(it)) }.lines().first()
                        asked += request
                        val body = if ("getBasicInformation" in request) api else "<title>Welcome</title>"
                        s.getOutputStream().write((if (body == null) "HTTP/1.1 404 Not Found\r\n\r\n" else "HTTP/1.1 200 OK\r\n\r\n$body").toByteArray())
                    }
                }
            }.apply { isDaemon = true }.start()
            check(fingerprintRouter("127.0.0.1:$closed", httpPort = server.localPort))
            assertTrue("только GET без входа: $asked", asked.all { it.startsWith("GET / ") || it.startsWith("GET /getBasicInformation ") })
        }
    }

    @Test fun zyxelApiOverHttpIsNoticed() {
        httpOnlyRouter("""{"ModelName":"VMG1312-T20B"}""") {
            assertEquals(true, it.zyxelApiOverHttp)
            assertEquals(RouterVendor.ZYXEL, it.vendor)
            assertEquals("VMG1312-T20B", it.model)
            assertEquals("refused", it.httpsError)
            assertEquals("yes", it.params()["fp_http_api"])
            assertEquals("refused", it.params()["fp_https_io"])
        }
        httpOnlyRouter(null) {
            assertEquals(false, it.zyxelApiOverHttp)
            assertEquals(RouterVendor.UNKNOWN, it.vendor)
        }
    }

    @Test fun httpExchangeReturnsAnyStatus() {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val thread = Thread {
                server.accept().use { s ->
                    s.getInputStream().read(ByteArray(1024))
                    s.getOutputStream().write("HTTP/1.1 401 Unauthorized\r\nWWW-Authenticate: Basic realm=\"NETGEAR R7000\"\r\n\r\n".toByteArray())
                }
            }.apply { start() }
            val answer = httpExchange(java.net.URL("http://127.0.0.1:${server.localPort}/"), System.currentTimeMillis() + 3_000)
            thread.join()
            assertEquals(RouterVendor.NETGEAR, RouterVendor.of(answer))
            assertEquals(null, httpGet(java.net.URL("http://127.0.0.1:1/"), System.currentTimeMillis() - 1))
        }
    }
}
