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
}
