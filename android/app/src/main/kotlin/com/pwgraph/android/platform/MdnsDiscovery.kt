// 职责：用系统 NsdManager（mDNS/DNS-SD）在局域网里找正在等同步的电脑。
// 设计初心：同步的第 2 级降级通道。手机记着上次的 IP 就直连，记的地址失效时不必让用户先扫码——
//          只要电脑还在同一个网段并广播 _pwgraph-sync._tcp，就能自己找回来。
//          找不到不算错：往下一级（扫重连二维码 / 手输 / USB）走，界面照常可用。
// 数据源与口径：服务类型必须与桌面 sync_server 的广播名一致：_pwgraph-sync._tcp.
// 上下游调用关系：被 PwGraphViewModel 调用，结果拼进 SyncClient 的候选地址列表。

package com.pwgraph.android.platform

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MdnsDiscovery(private val context: Context) {

    companion object {
        const val SERVICE_TYPE = "_pwgraph-sync._tcp."
    }

    /** 返回 [(host, port)]，按发现顺序；超时或系统不支持就返回空。 */
    fun discover(timeoutMs: Long = 2500): List<Pair<String, Int>> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return emptyList()
        val raw = mutableListOf<NsdServiceInfo>()
        val found = CountDownLatch(1)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                found.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                synchronized(raw) { raw.add(serviceInfo) }
            }
        }
        return try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            found.await(timeoutMs, TimeUnit.MILLISECONDS)
            // 给 onServiceFound 一点时间把手上的都收齐
            Thread.sleep(300)
            val out = mutableListOf<Pair<String, Int>>()
            val snapshot = synchronized(raw) { raw.toList() }
            for (svc in snapshot) {
                val resolved = resolve(nsd, svc)
                if (resolved != null && resolved.first.isNotEmpty() && resolved.second > 0) {
                    out.add(resolved)
                }
            }
            out.distinct()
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
                host = serviceInfo.host?.hostAddress ?: ""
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
