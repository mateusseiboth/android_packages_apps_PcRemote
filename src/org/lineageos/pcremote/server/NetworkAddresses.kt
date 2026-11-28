package org.lineageos.pcremote.server

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet4Address
import java.net.Inet6Address

/** The addresses other computers can type to reach this one: IPv4 first, then global IPv6. */
object NetworkAddresses {
    fun current(context: Context): List<String> {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val addresses = connectivity.allNetworks.asSequence()
            .mapNotNull(connectivity::getLinkProperties)
            .flatMap { it.linkAddresses.asSequence() }
            .map { it.address }
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .toList()
        val v4 = addresses.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
        val v6 = addresses.filterIsInstance<Inet6Address>().filter { !it.isSiteLocalAddress }.mapNotNull { it.hostAddress?.substringBefore('%') }
        return (v4 + v6).distinct()
    }
}
