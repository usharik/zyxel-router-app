package com.usharik.routermanager

import android.app.Application
import java.io.File

/** Общие для всего процесса службы: аналитика, покупка «без рекламы», частота показа и сама реклама. */
class ZyxelApp : Application() {
    val purchases by lazy { PlayPurchases(this) }
    val pacing by lazy { AdPacingStore(this) }
    val ads by lazy { AdsController(this, purchases, pacing) }

    /**
     * Как ViewModel подключается к роутеру. Инструментальные тесты подменяют его до запуска Activity, чтобы
     * не обращаться к настоящему роутеру в сети эмулятора.
     */
    @Volatile var connectRouter: (address: String, pins: CertificatePins) -> RouterApi = { address, pins ->
        RouterClient(address, pins) { url -> routeToRouter(this)?.openConnection(url) ?: url.openConnection() }
    }

    /** Что за устройство отвечает на адресе, если это не поддерживаемый роутер; тесты подменяют, чтобы не ходить в сеть. */
    @Volatile var probeRouter: (address: String) -> RouterFingerprint = { address ->
        fingerprintRouter(address, bind = { socket -> routeToRouter(this)?.bindSocket(socket) })
    }

    /** Сеть телефона для экрана входа; тесты подменяют, чтобы шлюз эмулятора не менял адрес по умолчанию. */
    @Volatile var network: () -> NetworkContext = { currentNetwork(this) }

    override fun attachBaseContext(base: android.content.Context) = super.attachBaseContext(withLatinDigits(base))

    override fun onCreate() {
        super.onCreate()
        Telemetry.install(FirebaseSink.create(this))
        // Сети Wi-Fi и Ethernet Android сообщает колбэком: слежение заранее, чтобы к экрану входа список был готов.
        LocalNetworks.start(this)
        // QR-код сети с паролем внутри мог остаться, если процесс завершился при открытом окне «Поделиться».
        Thread { File(cacheDir, SHARED_CACHE_DIR).deleteRecursively() }.start()
    }

    companion object {
        /** Временные файлы для «Поделиться» (см. res/xml/file_paths.xml). */
        const val SHARED_CACHE_DIR = "shared"
    }
}
