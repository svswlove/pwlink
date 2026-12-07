// 职责：用系统 NsdManager（mDNS/DNS-SD）在局域网里找正在等同步的电脑。

package com.pwgraph.android.platform

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MdnsDiscovery(private val context: Context) {

    companion object {
        const val SERVICE_TYPE = "_pwgraph-sync._tcp."
    }

    /** 返回 [(host, port)]，IPv4 优先；发现首台设备后短窗收齐即返回，不空等满超时。 */
    fun discover(timeoutMs: Long = 2500): List<Pair<String, Int>> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return emptyList()
        val raw = mutableListOf<NsdServiceInfo>()
        val firstEvent = CountDownLatch(1)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                firstEvent.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                synchronized(raw) { raw.add(serviceInfo) }
                firstEvent.countDown()
            }
        }
        return try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            if (firstEvent.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Thread.sleep(250)
            }
            val snapshot = synchronized(raw) { raw.toList() }
            val ipv4 = mutableListOf<Pair<String, Int>>()
            val ipv6 = mutableListOf<Pair<String, Int>>()
            for (svc in snapshot) {
                val resolved = resolve(nsd, svc) ?: continue
                if (resolved.second <= 0 || resolved.first.isEmpty()) continue
                if (resolved.first.contains(':')) ipv6.add(resolved) else ipv4.add(resolved)
            }
            (ipv4 + ipv6).distinct()
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    private fun resolve(nsd: NsdManager, svc: NsdServiceInfo): Pair<String, Int>? {
        val latch = CountDownLatch(1)
        var host = ""
        var port = 0
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                latch.countDown()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val addr = serviceInfo.host
                val rawHost = addr?.hostAddress ?: ""
                host = if (addr is Inet4Address) rawHost else rawHost.substringBefore('%')
                port = serviceInfo.port
                latch.countDown()
            }
        }
        return try {
            nsd.resolveService(svc, listener)
            if (!latch.await(1500, TimeUnit.MILLISECONDS)) return null
            if (host.isEmpty()) null else host to port
        } catch (_: Exception) {
            null
        }
    }
}
