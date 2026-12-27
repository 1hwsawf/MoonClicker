package com.xaxaxax.moonclicker.adb

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.backend.ChannelFailoverController
import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference

/**
 * 无线 ADB 自举通道连接状态。
 */
enum class WirelessAdbConnectionStatus {
    /** 尚未生成/配对 ADB 密钥。 */
    UNPAIRED,

    /** 已存在持久化 ADB 密钥，但当前尚未连接到远端 `app_process` 服务。 */
    PAIRED_DISCONNECTED,

    /** 正在通过无线 ADB 握手并自举拉起 `MoonClickerService`。 */
    CONNECTING,

    /** 已持有存活的 `IMoonClickerService` Binder。 */
    CONNECTED,
}

/**
 * 无线 ADB 通道可观测状态快照（供 UI、体检器、SystemHealthService 与 MCP 统一读取）。
 */
data class WirelessAdbStatusSnapshot(
    val status: WirelessAdbConnectionStatus = WirelessAdbConnectionStatus.UNPAIRED,
    val paired: Boolean = false,
    val connected: Boolean = false,
    val lastHost: String? = null,
    val lastPort: Int = 0,
    val lastError: String? = null,
)

/**
 * M9-3 无线 ADB 通道全生命周期管理器：
 * - 统一管理 `AdbKeyStore` 配对态、`WirelessAdbBinderReceiver` 令牌握手、`IMoonClickerService` Binder 存活监听与对称断开；
 * - 关键状态转换（连接、断连、死亡回调、失败）默认落盘至 [PersistentLogStore]；
 * - 远端进程异常退出时经 `IBinder.DeathRecipient` 自动清空状态并通知 [onBinderDied] 触发故障切换。
 */
class WirelessAdbChannelManager(
    private val keyStore: AdbKeyStore,
    private val persistentLogStore: PersistentLogStore? = null,
    private val onBinderDied: () -> Unit = {},
) {
    private val stateLock = Any()
    private val connectMutex = Mutex()
    val binderReceiver = WirelessAdbBinderReceiver()

    private val _serviceFlow = MutableStateFlow<IMoonClickerService?>(null)
    val serviceFlow: StateFlow<IMoonClickerService?> = _serviceFlow.asStateFlow()

    private val _statusFlow = MutableStateFlow(initialSnapshot())
    val statusFlow: StateFlow<WirelessAdbStatusSnapshot> = _statusFlow.asStateFlow()

    private var activeBinder: IBinder? = null
    private var activeDeathRecipient: IBinder.DeathRecipient? = null

    init {
        activeReceiverRef.set(binderReceiver)
    }

    private fun initialSnapshot(): WirelessAdbStatusSnapshot {
        val paired = runCatching { keyStore.hasPersistedKey() }.getOrDefault(false)
        return WirelessAdbStatusSnapshot(
            status = if (paired) WirelessAdbConnectionStatus.PAIRED_DISCONNECTED else WirelessAdbConnectionStatus.UNPAIRED,
            paired = paired,
            connected = false,
        )
    }

    fun isHealthy(): Boolean = synchronized(stateLock) {
        val svc = _serviceFlow.value ?: return@synchronized false
        runCatching { svc.asBinder().isBinderAlive }.getOrDefault(false)
    }

    fun refreshPairingStatus(): WirelessAdbStatusSnapshot = synchronized(stateLock) {
        val paired = runCatching { keyStore.hasPersistedKey() }.getOrDefault(false)
        val current = _statusFlow.value
        val alive = isHealthy()
        val nextStatus = when {
            alive -> WirelessAdbConnectionStatus.CONNECTED
            current.status == WirelessAdbConnectionStatus.CONNECTING -> WirelessAdbConnectionStatus.CONNECTING
            paired -> WirelessAdbConnectionStatus.PAIRED_DISCONNECTED
            else -> WirelessAdbConnectionStatus.UNPAIRED
        }
        current.copy(
            status = nextStatus,
            paired = paired,
            connected = alive,
        ).also { _statusFlow.value = it }
    }

    /**
     * 挂载已通过令牌校验的 `IMoonClickerService` Binder，并绑定 `DeathRecipient` 监测远端进程存活。
     */
    fun attachServiceBinder(
        binder: IBinder,
        host: String? = null,
        port: Int = 0,
    ): Boolean {
        if (!runCatching { binder.isBinderAlive }.getOrDefault(false)) {
            Timber.w("WirelessAdbChannelManager: rejected dead binder")
            return false
        }
        val service = IMoonClickerService.Stub.asInterface(binder) ?: run {
            Timber.w("WirelessAdbChannelManager: binder did not resolve to IMoonClickerService")
            return false
        }

        val deathRecipient = IBinder.DeathRecipient {
            handleBinderDied(binder)
        }
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (t: Throwable) {
            Timber.w(t, "WirelessAdbChannelManager: linkToDeath failed")
            return false
        }

        synchronized(stateLock) {
            unlinkActiveBinderLocked()
            activeBinder = binder
            activeDeathRecipient = deathRecipient
            _serviceFlow.value = service
            val prev = _statusFlow.value
            val resolvedHost = host?.trim()?.takeIf { it.isNotEmpty() && !it.any { ch -> ch.code < 0x20 || ch.isWhitespace() } } ?: prev.lastHost
            val resolvedPort = if (port in 1..65535) port else prev.lastPort
            _statusFlow.value = WirelessAdbStatusSnapshot(
                status = WirelessAdbConnectionStatus.CONNECTED,
                paired = true,
                connected = true,
                lastHost = resolvedHost,
                lastPort = resolvedPort,
                lastError = null,
            )
        }
        appendChannelLog("无线 ADB 常驻服务已连接 (endpoint=${host ?: "local"}:$port)")
        return true
    }

    /**
     * 使用 6 位配对码完成无线调试 TLS 配对，成功后刷新持久化密钥状态并落盘审计日志。
     */
    suspend fun pair(
        host: String,
        port: Int,
        pairingCode: String,
    ): AdbPairingResult {
        val result = try {
            withContext(Dispatchers.IO) {
                AdbPairingClient(keyStore).pair(host = host, port = port, pairingCode = pairingCode)
            }
        } catch (ce: CancellationException) {
            refreshPairingStatus()
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "WirelessAdbChannelManager.pair(%s:%d) failed", host, port)
            AdbPairingResult.Failed(t.message ?: t.javaClass.simpleName)
        }
        refreshPairingStatus()
        when (result) {
            is AdbPairingResult.Success -> appendChannelLog("无线 ADB 密钥配对成功 ($host:$port)")
            is AdbPairingResult.Failed -> appendChannelLog("无线 ADB 密钥配对失败 ($host:$port): ${result.reason}")
        }
        return result
    }

    /**
     * 通过本机无线 ADB 端口自举拉起 `MoonClickerService` 并等待 Binder 回传。
     */
    suspend fun connect(
        apkPath: String,
        appPackage: String,
        host: String = "127.0.0.1",
        port: Int,
        useTls: Boolean = true,
        binderTimeoutMs: Long = DEFAULT_BINDER_TIMEOUT_MS,
    ): WirelessAdbBootstrapResult = connectMutex.withLock {
        val cleanHost = host.trim()
        if (host.any { it.code < 0x20 } || cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() } || port !in 1..65535) {
            val reason = "无效的无线 ADB 端点：$cleanHost:$port"
            val paired = runCatching { keyStore.hasPersistedKey() }.getOrDefault(false)
            updateErrorStatus(reason, host = null, port = 0, paired = paired)
            return@withLock WirelessAdbBootstrapResult.Failed(reason)
        }
        val paired = runCatching { keyStore.hasPersistedKey() }.getOrDefault(false)
        if (!paired) {
            val reason = "尚未完成无线 ADB 密钥配对"
            updateErrorStatus(reason, cleanHost, port, paired = false)
            return@withLock WirelessAdbBootstrapResult.Failed(reason)
        }
        synchronized(stateLock) {
            _statusFlow.value = _statusFlow.value.copy(
                status = WirelessAdbConnectionStatus.CONNECTING,
                paired = true,
                lastHost = cleanHost,
                lastPort = port,
                lastError = null,
            )
        }
        activeReceiverRef.set(binderReceiver)
        val token = WirelessAdbCommands.generateHandshakeToken()
        binderReceiver.beginHandshake(token)

        try {
            val result = withContext(Dispatchers.IO) {
                val bootstrapper = WirelessAdbBootstrapper(keyStore)
                bootstrapper.connectAndBootstrap(
                    host = cleanHost,
                    port = port,
                    apkPath = apkPath,
                    appPackage = appPackage,
                    token = token,
                    useTls = useTls,
                )
            }

            if (result !is WirelessAdbBootstrapResult.Success) {
                val reason = (result as WirelessAdbBootstrapResult.Failed).reason
                binderReceiver.reset()
                updateErrorStatus(reason, cleanHost, port, paired = true)
                appendChannelLog("无线 ADB 自举失败 ($cleanHost:$port): $reason")
                return@withLock result
            }

            val binder = binderReceiver.awaitBinder(binderTimeoutMs)
            if (binder == null || !attachServiceBinder(binder, cleanHost, port)) {
                val reason = "已启动远端服务但等待 Binder 回传超时 (${binderTimeoutMs}ms)"
                binderReceiver.reset()
                updateErrorStatus(reason, cleanHost, port, paired = true)
                appendChannelLog("无线 ADB Binder 回传超时 ($cleanHost:$port)")
                return@withLock WirelessAdbBootstrapResult.Failed(reason)
            }
            return@withLock result
        } catch (e: CancellationException) {
            binderReceiver.reset()
            updateErrorStatus("无线 ADB 连接已取消", cleanHost, port, paired = true)
            throw e
        } catch (t: Throwable) {
            val reason = t.message ?: t.javaClass.simpleName
            Timber.w(t, "WirelessAdbChannelManager.connect(%s:%d) failed unexpectedly", cleanHost, port)
            binderReceiver.reset()
            updateErrorStatus(reason, cleanHost, port, paired = true)
            appendChannelLog("无线 ADB 连接异常 ($cleanHost:$port): $reason")
            return@withLock WirelessAdbBootstrapResult.Failed(reason)
        }
    }

    /**
     * 使用最近一次成功/配置的无线 ADB 端点尝试原地重连（供心跳与故障恢复调用）。
     */
    suspend fun reconnectLastEndpoint(
        apkPath: String,
        appPackage: String,
        useTls: Boolean = true,
    ): Boolean {
        val snap = _statusFlow.value
        val host = snap.lastHost ?: return false
        val port = snap.lastPort
        if (port !in 1..65535) return false
        return connect(apkPath = apkPath, appPackage = appPackage, host = host, port = port, useTls = useTls) is WirelessAdbBootstrapResult.Success
    }

    /**
     * 对称断开无线 ADB 服务连接，可选通知远端 `app_process` 进程退出。
     */
    suspend fun disconnect(stopRemote: Boolean = false, useTls: Boolean = true) {
        val (host, port) = synchronized(stateLock) {
            unlinkActiveBinderLocked()
            _serviceFlow.value = null
            binderReceiver.reset()
            val prev = _statusFlow.value
            val paired = runCatching { keyStore.hasPersistedKey() }.getOrDefault(false)
            _statusFlow.value = prev.copy(
                status = if (paired) WirelessAdbConnectionStatus.PAIRED_DISCONNECTED else WirelessAdbConnectionStatus.UNPAIRED,
                paired = paired,
                connected = false,
            )
            prev.lastHost to prev.lastPort
        }

        if (stopRemote && !host.isNullOrBlank() && port in 1..65535) {
            withContext(Dispatchers.IO) {
                runCatching {
                    WirelessAdbBootstrapper(keyStore).stopRemoteServer(host, port, useTls = useTls)
                }.onFailure { err ->
                    Timber.w(err, "WirelessAdbChannelManager: stopRemoteServer failed for %s:%d", host, port)
                }
            }
        }
        appendChannelLog("无线 ADB 通道已断开 (stopRemote=$stopRemote)")
    }

    fun probeDetail(): String {
        val snap = _statusFlow.value
        return when (snap.status) {
            WirelessAdbConnectionStatus.CONNECTED -> {
                val ep = if (!snap.lastHost.isNullOrBlank() && snap.lastPort > 0) {
                    "${snap.lastHost}:${snap.lastPort}"
                } else {
                    "active"
                }
                "connected($ep)"
            }
            WirelessAdbConnectionStatus.CONNECTING -> "connecting"
            WirelessAdbConnectionStatus.PAIRED_DISCONNECTED ->
                snap.lastError?.let { "paired_disconnected: $it" } ?: "paired_disconnected"
            WirelessAdbConnectionStatus.UNPAIRED -> "unpaired"
        }
    }

    private fun handleBinderDied(deadBinder: IBinder) {
        val wasActive = synchronized(stateLock) {
            if (activeBinder !== deadBinder) return@synchronized false
            unlinkActiveBinderLocked()
            _serviceFlow.value = null
            val paired = runCatching { keyStore.hasPersistedKey() }.getOrDefault(false)
            _statusFlow.value = _statusFlow.value.copy(
                status = if (paired) WirelessAdbConnectionStatus.PAIRED_DISCONNECTED else WirelessAdbConnectionStatus.UNPAIRED,
                paired = paired,
                connected = false,
                lastError = "远端服务进程已断开",
            )
            true
        }
        if (wasActive) {
            appendChannelLog("无线 ADB 远端服务 Binder 断开，准备触发通道恢复")
            runCatching { onBinderDied() }
                .onFailure { Timber.w(it, "WirelessAdbChannelManager: onBinderDied callback failed") }
        }
    }

    private fun unlinkActiveBinderLocked() {
        val binder = activeBinder
        val recipient = activeDeathRecipient
        activeBinder = null
        activeDeathRecipient = null
        if (binder != null && recipient != null) {
            runCatching { binder.unlinkToDeath(recipient, 0) }
                .onFailure { Timber.w(it, "WirelessAdbChannelManager: unlinkToDeath failed") }
        }
    }

    private fun appendChannelLog(message: String) {
        val store = persistentLogStore ?: return
        runCatching {
            store.appendSystem(ChannelFailoverController.CHANNEL_LOG_ID, "WIRELESS_ADB", message)
        }.onFailure { err ->
            Timber.w(err, "WirelessAdbChannelManager: failed to append channel log")
        }
    }

    private fun updateErrorStatus(reason: String, host: String?, port: Int, paired: Boolean) {
        synchronized(stateLock) {
            _statusFlow.value = WirelessAdbStatusSnapshot(
                status = if (paired) WirelessAdbConnectionStatus.PAIRED_DISCONNECTED else WirelessAdbConnectionStatus.UNPAIRED,
                paired = paired,
                connected = false,
                lastHost = host ?: _statusFlow.value.lastHost,
                lastPort = if (port > 0) port else _statusFlow.value.lastPort,
                lastError = reason,
            )
        }
    }

    companion object {
        const val DEFAULT_BINDER_TIMEOUT_MS = 8_000L
        private val activeReceiverRef = AtomicReference<WirelessAdbBinderReceiver?>(null)

        fun deliverIncomingBinder(token: String?, binder: IBinder?): Boolean {
            val receiver = activeReceiverRef.get() ?: return false
            return receiver.deliverBinder(token, binder)
        }
    }
}

/**
 * 接收来自 `WirelessAdbServerMain`（UID 2000 `shell`）的 `IMoonClickerService` Binder 桥接 Provider。
 * 入口由 192-bit 随机一次性令牌常量时间校验保护。
 */
class WirelessAdbBinderProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val result = Bundle()
        if (method != WirelessAdbServerMain.METHOD_DELIVER_BINDER || extras == null) {
            result.putBoolean("accepted", false)
            return result
        }
        val accepted = runCatching {
            val token = extras.getString(WirelessAdbServerMain.EXTRA_TOKEN)
            val binder = extras.getBinder(WirelessAdbServerMain.EXTRA_BINDER)
            WirelessAdbChannelManager.deliverIncomingBinder(token, binder)
        }.onFailure { err ->
            Timber.w(err, "WirelessAdbBinderProvider.call failed")
        }.getOrDefault(false)
        result.putBoolean("accepted", accepted)
        return result
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
