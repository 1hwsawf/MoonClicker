package com.xaxaxax.moonclicker.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicInteger

enum class AdbMdnsServiceKind(val serviceType: String) {
    PAIRING("_adb-tls-pairing._tcp."),
    CONNECT("_adb-tls-connect._tcp.");

    companion object {
        fun fromServiceType(raw: String?): AdbMdnsServiceKind? {
            val normalized = raw?.trim()?.trimEnd('.')?.lowercase().orEmpty()
            return entries.firstOrNull { it.serviceType.trimEnd('.') == normalized }
        }
    }
}

data class AdbDiscoveredEndpoint(
    val kind: AdbMdnsServiceKind,
    val serviceName: String,
    val host: String,
    val port: Int,
    val discoveredAtMs: Long,
)

/**
 * 纯 JVM 可测的无线 ADB mDNS 端点注册表：
 * - 严格过滤非法端口（1..65535）、空白主机名与非本机地址；
 * - 支持按服务名去重更新、消失移除、超时淘汰与对称清空。
 */
class AdbMdnsEndpointRegistry(
    private val localAddressesProvider: () -> Set<String> = ::detectLocalIpv4Addresses,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val endpointsByKey = LinkedHashMap<String, AdbDiscoveredEndpoint>()

    private val _pairingEndpoint = MutableStateFlow<AdbDiscoveredEndpoint?>(null)
    val pairingEndpoint: StateFlow<AdbDiscoveredEndpoint?> = _pairingEndpoint.asStateFlow()

    private val _connectEndpoint = MutableStateFlow<AdbDiscoveredEndpoint?>(null)
    val connectEndpoint: StateFlow<AdbDiscoveredEndpoint?> = _connectEndpoint.asStateFlow()

    fun onServiceResolved(
        kind: AdbMdnsServiceKind,
        serviceName: String,
        host: String,
        port: Int,
        requireLocalAddress: Boolean = true,
    ): Boolean {
        if (serviceName.any { it.code < 0x20 } || host.any { it.code < 0x20 }) return false
        val cleanName = serviceName.trim()
        val cleanHost = host.trim().trimStart('/')
        if (cleanName.isEmpty() || cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() } || port !in 1..65535) {
            return false
        }
        if (requireLocalAddress && !isLocalHost(cleanHost)) return false

        val endpoint = AdbDiscoveredEndpoint(
            kind = kind,
            serviceName = cleanName,
            host = cleanHost,
            port = port,
            discoveredAtMs = clockMs(),
        )
        val key = keyOf(kind, cleanName)
        synchronized(lock) {
            if (!endpointsByKey.containsKey(key) && endpointsByKey.size >= MAX_TRACKED_ENDPOINTS) {
                val oldestKey = endpointsByKey.entries.minByOrNull { it.value.discoveredAtMs }?.key
                if (oldestKey != null) endpointsByKey.remove(oldestKey)
            }
            endpointsByKey[key] = endpoint
            publishLocked()
        }
        return true
    }

    fun onServiceLost(kind: AdbMdnsServiceKind, serviceName: String): Boolean {
        val cleanName = serviceName.trim()
        if (cleanName.isEmpty()) return false
        synchronized(lock) {
            val removed = endpointsByKey.remove(keyOf(kind, cleanName)) != null
            if (removed) publishLocked()
            return removed
        }
    }

    fun snapshot(): List<AdbDiscoveredEndpoint> = synchronized(lock) {
        endpointsByKey.values.toList()
    }

    /** 对称淘汰超时未刷新的过期 mDNS 端点（防系统漏发 onServiceLost 导致陈旧端口常驻）。 */
    fun pruneStale(maxAgeMs: Long): Int {
        if (maxAgeMs <= 0L) return 0
        val now = clockMs()
        synchronized(lock) {
            val staleKeys = endpointsByKey.entries
                .filter { (_, ep) -> now >= ep.discoveredAtMs && (now - ep.discoveredAtMs) > maxAgeMs }
                .map { it.key }
            if (staleKeys.isEmpty()) return 0
            staleKeys.forEach { endpointsByKey.remove(it) }
            publishLocked()
            return staleKeys.size
        }
    }

    fun clear() = synchronized(lock) {
        endpointsByKey.clear()
        _pairingEndpoint.value = null
        _connectEndpoint.value = null
    }

    private fun publishLocked() {
        _pairingEndpoint.value = endpointsByKey.values
            .filter { it.kind == AdbMdnsServiceKind.PAIRING }
            .maxByOrNull { it.discoveredAtMs }
        _connectEndpoint.value = endpointsByKey.values
            .filter { it.kind == AdbMdnsServiceKind.CONNECT }
            .maxByOrNull { it.discoveredAtMs }
    }

    private fun isLocalHost(host: String): Boolean {
        if (host == "127.0.0.1" || host == "::1" || host.equals("localhost", ignoreCase = true)) {
            return true
        }
        val localIps = runCatching { localAddressesProvider() }.getOrDefault(emptySet())
        return host in localIps
    }

    private fun keyOf(kind: AdbMdnsServiceKind, serviceName: String): String = "${kind.name}:$serviceName"

    companion object {
        const val MAX_TRACKED_ENDPOINTS = 64

        fun detectLocalIpv4Addresses(): Set<String> {
            val result = LinkedHashSet<String>()
            result.add("127.0.0.1")
            runCatching {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address) {
                            addr.hostAddress?.let { result.add(it) }
                        }
                    }
                }
            }.onFailure { err ->
                Timber.w(err, "detectLocalIpv4Addresses failed")
            }
            return result
        }
    }
}

/**
 * Android 11+ 无线调试 mDNS 端口自动发现器（对称启停、异常隔离）。
 */
class AdbMdnsDiscovery(
    context: Context,
    val registry: AdbMdnsEndpointRegistry = AdbMdnsEndpointRegistry(),
) {
    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val lock = Any()
    private val generation = AtomicInteger(0)
    private val activeListeners = LinkedHashMap<AdbMdnsServiceKind, NsdManager.DiscoveryListener>()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    val pairingEndpoint: StateFlow<AdbDiscoveredEndpoint?> = registry.pairingEndpoint
    val connectEndpoint: StateFlow<AdbDiscoveredEndpoint?> = registry.connectEndpoint

    fun start(kinds: Set<AdbMdnsServiceKind> = setOf(AdbMdnsServiceKind.PAIRING, AdbMdnsServiceKind.CONNECT)) {
        val manager = nsdManager ?: run {
            Timber.w("AdbMdnsDiscovery: NsdManager unavailable")
            return
        }
        synchronized(lock) {
            val currentGen = generation.incrementAndGet()
            for (kind in kinds) {
                if (activeListeners.containsKey(kind)) continue
                val listener = createDiscoveryListener(manager, kind, currentGen)
                runCatching {
                    manager.discoverServices(kind.serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                    activeListeners[kind] = listener
                }.onFailure { err ->
                    Timber.w(err, "AdbMdnsDiscovery failed to start discovery for %s", kind.serviceType)
                }
            }
            _isDiscovering.value = activeListeners.isNotEmpty()
        }
    }

    /** 对称停止全部 mDNS 发现监听并清理状态。 */
    fun stop(clearEndpoints: Boolean = false) {
        val manager = nsdManager
        val listenersToStop = synchronized(lock) {
            generation.incrementAndGet()
            val copy = activeListeners.values.toList()
            activeListeners.clear()
            _isDiscovering.value = false
            copy
        }
        if (manager != null) {
            for (listener in listenersToStop) {
                runCatching {
                    manager.stopServiceDiscovery(listener)
                }.onFailure { err ->
                    Timber.w(err, "AdbMdnsDiscovery stopServiceDiscovery failed")
                }
            }
        }
        if (clearEndpoints) {
            registry.clear()
        }
    }

    @Suppress("DEPRECATION")
    private fun createDiscoveryListener(
        manager: NsdManager,
        kind: AdbMdnsServiceKind,
        listenerGen: Int,
    ): NsdManager.DiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Timber.w("AdbMdnsDiscovery onStartDiscoveryFailed type=%s code=%d", serviceType, errorCode)
            synchronized(lock) {
                activeListeners.remove(kind)
                _isDiscovering.value = activeListeners.isNotEmpty()
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
            Timber.w("AdbMdnsDiscovery onStopDiscoveryFailed type=%s code=%d", serviceType, errorCode)
        }

        override fun onDiscoveryStarted(serviceType: String?) = Unit
        override fun onDiscoveryStopped(serviceType: String?) = Unit

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            runCatching {
                manager.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                            Timber.w("AdbMdnsDiscovery resolve failed name=%s code=%d", info?.serviceName, errorCode)
                        }

                        override fun onServiceResolved(info: NsdServiceInfo) {
                            if (!_isDiscovering.value || generation.get() != listenerGen) return
                            val host = info.host?.hostAddress ?: return
                            registry.onServiceResolved(
                                kind = kind,
                                serviceName = info.serviceName.orEmpty(),
                                host = host,
                                port = info.port,
                                requireLocalAddress = true,
                            )
                        }
                    },
                )
            }.onFailure { err ->
                Timber.w(err, "AdbMdnsDiscovery resolveService threw for %s", serviceInfo.serviceName)
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            registry.onServiceLost(kind, serviceInfo.serviceName.orEmpty())
        }
    }
}
