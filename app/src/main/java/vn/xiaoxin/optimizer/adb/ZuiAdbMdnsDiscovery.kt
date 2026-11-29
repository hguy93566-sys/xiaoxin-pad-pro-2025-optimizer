package vn.xiaoxin.optimizer.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Custom mDNS discovery tailored for Lenovo ZUI 16 / Android 14+.
 * Replaces libadb-android's AdbMdns which fails on Android 14 because
 * NetworkInterface.getNetworkInterfaces() is restricted for targetSdk >= 30
 * and AndroidUtils.getHostIpAddress() returns 127.0.0.1 instead of the LAN IPv4.
 */
class ZuiAdbMdnsDiscovery(
    private val context: Context,
    private val serviceType: String,
    private val onResolved: (hostIp: String, port: Int) -> Unit
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager

    @Volatile
    private var isDiscovering = false

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Log.w(TAG, "Start discovery failed for $serviceType: $errorCode")
            isDiscovering = false
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            isDiscovering = false
        }

        override fun onDiscoveryStarted(serviceType: String?) {
            isDiscovering = true
        }

        override fun onDiscoveryStopped(serviceType: String?) {
            isDiscovering = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
            if (serviceInfo == null) return
            resolveCompat(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
    }

    @Suppress("DEPRECATION")
    private fun resolveCompat(serviceInfo: NsdServiceInfo) {
        try {
            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                    Log.w(TAG, "Resolve failed ($serviceType): $errorCode")
                }

                override fun onServiceResolved(info: NsdServiceInfo?) {
                    if (info == null) return
                    val port = info.port
                    val resolvedHost = info.host?.hostAddress
                    if (port <= 0) return

                    val localIps = getLocalDeviceIps(context)
                    val candidateHosts = buildList {
                        if (!resolvedHost.isNullOrBlank()) add(resolvedHost)
                        addAll(localIps)
                        add("127.0.0.1")
                    }.distinct()

                    // Verify which host IP actually has this ADB TLS port open on this tablet
                    for (host in candidateHosts) {
                        if (isTcpPortOpen(host, port)) {
                            Log.i(TAG, "Resolved $serviceType -> $host:$port")
                            onResolved(host, port)
                            return
                        }
                    }

                    // Even if quick socket probe timed out, if resolvedHost matches local IP, report it
                    if (resolvedHost != null && (localIps.isEmpty() || resolvedHost in localIps)) {
                        onResolved(resolvedHost, port)
                    }
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "resolveCompat error", t)
        }
    }

    fun start() {
        if (isDiscovering) return
        try {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (t: Throwable) {
            Log.w(TAG, "discoverServices failed", t)
        }
    }

    fun stop() {
        if (!isDiscovering) return
        try {
            nsdManager.stopServiceDiscovery(discoveryListener)
        } catch (_: Throwable) {
        } finally {
            isDiscovering = false
        }
    }

    companion object {
        private const val TAG = "ZuiAdbMdns"
        const val TYPE_TLS_PAIRING = "_adb-tls-pairing._tcp."
        const val TYPE_TLS_CONNECT = "_adb-tls-connect._tcp."

        /**
         * Reliably obtains the tablet's active Wi-Fi / LAN IPv4 addresses on Android 14 / ZUI 16
         * using ConnectivityManager#getLinkProperties (requires only ACCESS_NETWORK_STATE, no location permission).
         */
        fun getLocalDeviceIps(context: Context): List<String> {
            val ips = mutableListOf<String>()
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val allNets = buildList {
                    cm.activeNetwork?.let { add(it) }
                    @Suppress("DEPRECATION")
                    addAll(cm.allNetworks)
                }.distinct()

                for (net in allNets) {
                    val lp = cm.getLinkProperties(net) ?: continue
                    for (la in lp.linkAddresses) {
                        val addr = la.address ?: continue
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            addr.hostAddress?.let { ips.add(it) }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            return ips.distinct()
        }

        fun isTcpPortOpen(host: String, port: Int, timeoutMs: Int = 350): Boolean {
            return try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                }
            } catch (_: Throwable) {
                false
            }
        }
    }
}
