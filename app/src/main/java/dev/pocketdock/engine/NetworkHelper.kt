package dev.pocketdock.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkHelper {

    fun getCurrentLanIp(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            val isLan = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            if (isLan) {
                val linkProps = cm.getLinkProperties(active)
                val v4 = linkProps?.linkAddresses
                    ?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                if (v4?.hostAddress != null) return v4.hostAddress!!
            }
        }
        // Fallback: enumerate wlan/eth/ap interfaces (covers Wi-Fi hotspot mode).
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                if (!iface.name.startsWith("wlan") && !iface.name.startsWith("eth") && !iface.name.startsWith("ap")) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.hostAddress.isNullOrBlank()) {
                        return addr.hostAddress!!
                    }
                }
            }
            ""
        }.getOrDefault("")
    }
}
