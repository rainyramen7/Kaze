package com.kaze.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.InetAddress
import java.util.ArrayDeque
import java.util.concurrent.Executors

data class DiscoveredMac(
    val serviceName: String,
    val host: String,
    val port: Int,
    val fingerprintPrefix: String? = null
)

interface MacDiscoverySource {
    val discovered: StateFlow<List<DiscoveredMac>>
    fun start()
    fun stop()
    fun restart() {
        stop()
        start()
    }
}

/**
 * Discovers KazeMac servers on local Wi-Fi via mDNS (`_kaze._tcp.`).
 * Discovery is strictly a locator; cryptographic trust is enforced by pinned P-256 keys.
 *
 * Key reliability & battery measures:
 * - Holds a WifiManager.MulticastLock strictly while browsing (released immediately on stop()).
 * - Uses NsdManager.registerServiceInfoCallback on Android 14+ (API 34+) to receive all host
 *   addresses and live IP updates, preferring IPv4 over IPv6 link-local addresses.
 * - Clears cached discoveries on stop() so subsequent sessions always emit fresh updates.
 */
class KazeNsdDiscovery(context: Context) : MacDiscoverySource {
    private val appContext = context.applicationContext
    private val nsdManager = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val _discovered = MutableStateFlow<List<DiscoveredMac>>(emptyList())
    override val discovered: StateFlow<List<DiscoveredMac>> = _discovered.asStateFlow()

    private val lock = Any()
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // API 34+ live service-info callbacks (tracks host/port updates automatically)
    private val activeInfoCallbacks = mutableMapOf<String, Any>()
    private val callbackExecutor by lazy { Executors.newSingleThreadExecutor() }

    // Pre-API 34 serialized resolveService fallback
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val queuedNames = mutableSetOf<String>()
    private var isResolving = false

    override fun start() {
        val listenerToRegister = synchronized(lock) {
            if (discoveryListener != null) return
            acquireMulticastLockLocked()
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    if (!serviceInfo.serviceType.contains("_kaze._tcp")) return
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        registerServiceInfoCallbackApi34(serviceInfo)
                    } else {
                        enqueueResolveLegacy(serviceInfo)
                    }
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        unregisterServiceInfoCallbackApi34(serviceInfo.serviceName)
                    }
                    _discovered.update { list -> list.filterNot { it.serviceName == serviceInfo.serviceName } }
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    synchronized(lock) {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            releaseMulticastLockLocked()
                        }
                    }
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    synchronized(lock) {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            releaseMulticastLockLocked()
                        }
                    }
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    synchronized(lock) {
                        if (discoveryListener === this) {
                            discoveryListener = null
                            releaseMulticastLockLocked()
                        }
                    }
                }
            }
            discoveryListener = listener
            listener
        }

        runCatching {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listenerToRegister)
        }.onFailure {
            synchronized(lock) {
                if (discoveryListener === listenerToRegister) {
                    discoveryListener = null
                    releaseMulticastLockLocked()
                }
            }
        }
    }

    override fun stop() {
        val (listener, callbacksToUnregister) = synchronized(lock) {
            resolveQueue.clear()
            queuedNames.clear()
            isResolving = false
            val current = discoveryListener
            discoveryListener = null
            val callbacks = activeInfoCallbacks.values.toList()
            activeInfoCallbacks.clear()
            releaseMulticastLockLocked()
            current to callbacks
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            callbacksToUnregister.forEach { cb ->
                @Suppress("UNCHECKED_CAST")
                runCatching {
                    nsdManager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                }
            }
        }

        if (listener != null) {
            runCatching { nsdManager.stopServiceDiscovery(listener) }
        }

        // Clear stale entries so the next start() always emits fresh StateFlow updates
        _discovered.value = emptyList()
    }

    private fun acquireMulticastLockLocked() {
        if (multicastLock?.isHeld == true) return
        runCatching {
            val lockObj = multicastLock ?: wifiManager?.createMulticastLock("kaze-nsd-lock")?.apply {
                setReferenceCounted(false)
            }
            multicastLock = lockObj
            lockObj?.acquire()
        }
    }

    private fun releaseMulticastLockLocked() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerServiceInfoCallbackApi34(serviceInfo: NsdServiceInfo) {
        val name = serviceInfo.serviceName
        val existing: NsdManager.ServiceInfoCallback?
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                synchronized(lock) {
                    if (activeInfoCallbacks[name] === this) {
                        activeInfoCallbacks.remove(name)
                    }
                }
            }

            override fun onServiceUpdated(info: NsdServiceInfo) {
                val hostAddr = selectBestHostAddress(info.hostAddresses) ?: return
                val port = info.port
                if (port <= 0) return
                val fpPrefix = info.attributes["fp"]?.let { String(it, Charsets.UTF_8) }
                val item = DiscoveredMac(
                    serviceName = info.serviceName,
                    host = hostAddr,
                    port = port,
                    fingerprintPrefix = fpPrefix
                )
                _discovered.update { current ->
                    current.filterNot { it.serviceName == item.serviceName } + item
                }
            }

            override fun onServiceLost() {
                _discovered.update { list -> list.filterNot { it.serviceName == name } }
            }

            override fun onServiceInfoCallbackUnregistered() = Unit
        }

        val shouldRegister = synchronized(lock) {
            if (discoveryListener == null) return
            existing = activeInfoCallbacks[name] as? NsdManager.ServiceInfoCallback
            activeInfoCallbacks[name] = callback
            true
        }
        if (!shouldRegister) return
        if (existing != null) {
            runCatching { nsdManager.unregisterServiceInfoCallback(existing) }
        }
        runCatching {
            nsdManager.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
        }.onFailure {
            synchronized(lock) {
                if (activeInfoCallbacks[name] === callback) {
                    activeInfoCallbacks.remove(name)
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterServiceInfoCallbackApi34(serviceName: String) {
        val existing = synchronized(lock) {
            activeInfoCallbacks.remove(serviceName) as? NsdManager.ServiceInfoCallback
        } ?: return
        runCatching { nsdManager.unregisterServiceInfoCallback(existing) }
    }

    private fun enqueueResolveLegacy(serviceInfo: NsdServiceInfo) {
        val next = synchronized(lock) {
            if (discoveryListener == null) return
            if (!queuedNames.add(serviceInfo.serviceName)) return
            resolveQueue.addLast(serviceInfo)
            if (isResolving) return
            isResolving = true
            resolveQueue.removeFirst()
        }
        resolveNextLegacy(next)
    }

    @Suppress("DEPRECATION")
    private fun resolveNextLegacy(serviceInfo: NsdServiceInfo) {
        runCatching {
            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    finishAndPumpNextLegacy(serviceInfo.serviceName)
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    val hostAddr = info.host?.let { selectBestHostAddress(listOf(it)) }
                    val port = info.port
                    if (hostAddr != null && port > 0) {
                        val fpBytes = info.attributes["fp"]
                        val fpPrefix = fpBytes?.let { String(it, Charsets.UTF_8) }
                        val item = DiscoveredMac(
                            serviceName = info.serviceName,
                            host = hostAddr,
                            port = port,
                            fingerprintPrefix = fpPrefix
                        )
                        _discovered.update { current ->
                            current.filterNot { it.serviceName == item.serviceName } + item
                        }
                    }
                    finishAndPumpNextLegacy(serviceInfo.serviceName)
                }
            })
        }.onFailure {
            finishAndPumpNextLegacy(serviceInfo.serviceName)
        }
    }

    private fun finishAndPumpNextLegacy(completedName: String) {
        val next = synchronized(lock) {
            queuedNames.remove(completedName)
            if (discoveryListener == null || resolveQueue.isEmpty()) {
                isResolving = false
                null
            } else {
                resolveQueue.removeFirst()
            }
        }
        if (next != null) {
            resolveNextLegacy(next)
        }
    }

    companion object {
        const val SERVICE_TYPE = "_kaze._tcp."

        /**
         * Prefers standard IPv4 LAN addresses over IPv6 link-local addresses (fe80::)
         * which frequently lack interface scopes or fail TCP connect across routers.
         */
        internal fun selectBestHostAddress(addresses: List<InetAddress>): String? {
            val usable = addresses.filterNot { it.isLoopbackAddress || it.isAnyLocalAddress }
            val ipv4 = usable.firstOrNull { it is Inet4Address }
            if (ipv4 != null) return ipv4.hostAddress
            val globalIpv6 = usable.firstOrNull { !it.isLinkLocalAddress }
            if (globalIpv6 != null) return globalIpv6.hostAddress
            return usable.firstOrNull()?.hostAddress ?: addresses.firstOrNull()?.hostAddress
        }
    }
}
