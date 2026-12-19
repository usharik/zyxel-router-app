package com.usharik.routermanager

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Сети Wi-Fi и Ethernet телефона, в том числе не основные (трафик идёт через VPN или мобильную сеть): роутер — в них.
 * Замена устаревшему ConnectivityManager.allNetworks: Android сообщает о таких сетях колбэком, список копится здесь.
 * Слежение запускается один раз (ZyxelApp.onCreate или первое обращение) и длится всё время жизни процесса.
 */
object LocalNetworks {
    private val networks = CopyOnWriteArrayList<Network>()
    @Volatile private var started = false

    fun start(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                // Роутер нужен и тогда, когда у его сети нет интернета.
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            runCatching {
                cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { networks.addIfAbsent(network) }
                    override fun onLost(network: Network) { networks.remove(network) }
                })
                started = true
            }
        }
    }

    /** Известные сейчас сети Wi-Fi и Ethernet. */
    fun all(context: Context): List<Network> {
        start(context)
        return networks.toList()
    }
}
