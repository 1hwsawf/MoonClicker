package com.xaxaxax.moonclicker.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.xaxaxax.moonclicker.MoonClickerActivity
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.backend.ChannelFailoverController
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * 针对主流国产 ROM 无线 ADB 模拟点击安全开关的厂商指引模型。
 */
data class WirelessAdbOemGuide(
    val id: String,
    val brandLabel: String,
    val criticalSwitchTitle: String,
    val steps: List<String>,
)

/**
 * 厂商安全开关指引目录（纯 JVM 可测，覆盖小米/HyperOS、OPPO/一加/真我、vivo/iQOO 及通用 Android 11+）。
 */
object WirelessAdbOemGuideCatalog {

    val XIAOMI_HYPEROS = WirelessAdbOemGuide(
        id = "xiaomi",
        brandLabel = "小米 / Redmi / POCO (MIUI / HyperOS)",
        criticalSwitchTitle = "必须开启「USB 调试（安全设置）」",
        steps = listOf(
            "打开「设置 → 更多设置 → 开发者选项」，开启「无线调试」。",
            "务必同时开启「USB 调试（安全设置）」（允许通过 USB/ADB 模拟点击与输入），否则仅能连接但无法注入触控。",
            "若系统提示「启用 MIUI 优化 / 权限监控」，请保持默认并在「省电策略」中为本应用设为无限制。",
        ),
    )

    val OPPO_COLOROS = WirelessAdbOemGuide(
        id = "oppo",
        brandLabel = "OPPO / 一加 / 真我 (ColorOS / Realme UI)",
        criticalSwitchTitle = "必须开启「禁止权限监控」",
        steps = listOf(
            "打开「设置 → 系统设置 → 开发者选项」，开启「无线调试」。",
            "下滑至开发者选项底部，务必开启「禁止权限监控」，否则 ADB shell 进程会被拦截无法注入触控。",
            "如重启后无线调试自动关闭，重新开启无线调试后在本应用点击「一键免重配重连」即可恢复。",
        ),
    )

    val VIVO_ORIGINOS = WirelessAdbOemGuide(
        id = "vivo",
        brandLabel = "vivo / iQOO (OriginOS / FuntouchOS)",
        criticalSwitchTitle = "必须开启「USB 模拟点击」",
        steps = listOf(
            "打开「设置 → 系统管理 → 开发者选项」，开启「无线调试」。",
            "务必同时开启「USB 模拟点击」（部分机型名为「允许模拟点击」），否则脚本点击将被系统拦截。",
            "在「后台耗电管理」中允许本应用高耗电运行，避免配对服务在切去开发者选项时被回收。",
        ),
    )

    val GENERIC_ANDROID = WirelessAdbOemGuide(
        id = "generic",
        brandLabel = "通用 Android 11+ 设备",
        criticalSwitchTitle = "开启「开发者选项 → 无线调试」",
        steps = listOf(
            "点击「开启通知栏配对监听」，然后前往「开发者选项 → 无线调试 → 使用配对码配对设备」。",
            "下拉通知栏，在 MoonClicker 配对通知中直接输入屏幕上的 6 位配对码即可完成免电脑配对。",
            "设备重启后无需再次配对：重新打开「无线调试」后回到本应用点击「一键免重配重连」即可。",
        ),
    )

    val ALL: List<WirelessAdbOemGuide> = listOf(
        XIAOMI_HYPEROS,
        OPPO_COLOROS,
        VIVO_ORIGINOS,
        GENERIC_ANDROID,
    )

    fun forDevice(
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty(),
    ): WirelessAdbOemGuide {
        val token = "${manufacturer.trim()} ${brand.trim()}".lowercase()
        return when {
            token.contains("xiaomi") || token.contains("redmi") || token.contains("poco") || token.contains("blackshark") ->
                XIAOMI_HYPEROS
            token.contains("oppo") || token.contains("oneplus") || token.contains("realme") ->
                OPPO_COLOROS
            token.contains("vivo") || token.contains("iqoo") ->
                VIVO_ORIGINOS
            else -> GENERIC_ANDROID
        }
    }
}

/**
 * 通知栏 `RemoteInput` 与手动输入配对码解析结果。
 */
data class ParsedPairingInput(
    val pairingCode: String,
    val explicitPort: Int? = null,
)

/**
 * 纯 JVM 配对输入解析器：
 * - 支持纯 6 位数字：`"123456"`（使用 mDNS 发现的配对端口）；
 * - 支持 `配对码:端口` 或 `配对码 端口`：`"123456:37123"` / `"123456 37123"`；
 * - 支持 `端口:配对码` 或 `端口 配对码`：`"37123:123456"` / `"37123 123456"`。
 */
object WirelessAdbPairingCodeParser {
    private val SIX_DIGITS = Regex("^\\d{6}$")

    fun parse(raw: String?): ParsedPairingInput? {
        if (raw == null || raw.any { it.code < 0x20 }) return null
        val text = raw.trim()
        if (text.isEmpty()) return null

        if (SIX_DIGITS.matches(text)) {
            return ParsedPairingInput(pairingCode = text, explicitPort = null)
        }

        val parts = text.split(Regex("[:：\\s]+")).filter { it.isNotEmpty() }
        if (parts.size != 2) return null

        val first = parts[0]
        val second = parts[1]
        return when {
            SIX_DIGITS.matches(first) -> {
                val port = second.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                ParsedPairingInput(pairingCode = first, explicitPort = port)
            }
            SIX_DIGITS.matches(second) -> {
                val port = first.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                ParsedPairingInput(pairingCode = second, explicitPort = port)
            }
            else -> null
        }
    }
}

enum class WirelessAdbPairingPhase {
    IDLE,
    SEARCHING,
    PAIRING_READY,
    PAIRING_IN_PROGRESS,
    CONNECTING,
    CONNECTED,
    FAILED,
}

data class WirelessAdbPairingUiState(
    val phase: WirelessAdbPairingPhase = WirelessAdbPairingPhase.IDLE,
    val isServiceActive: Boolean = false,
    val pairingHost: String? = null,
    val pairingPort: Int = 0,
    val connectHost: String? = null,
    val connectPort: Int = 0,
    val message: String = "",
)

/**
 * 纯 JVM 可测的无线 ADB 配对与免重配重连编排器：
 * - 负责将 mDNS 发现的配对/连接端口、通知栏 RemoteInput 6 位配对码、配对后自动自举连接与重启后一键重连收口为对称状态机；
 * - 全部关键状态转换与失败原因默认落盘至 [PersistentLogStore]。
 */
class WirelessAdbPairingCoordinator(
    private val endpointRegistry: AdbMdnsEndpointRegistry,
    private val pairAction: suspend (host: String, port: Int, code: String) -> AdbPairingResult,
    private val connectAction: suspend (host: String, port: Int) -> WirelessAdbBootstrapResult,
    private val lastEndpointProvider: () -> Pair<String?, Int> = { null to 0 },
    private val persistentLogStore: PersistentLogStore? = null,
) {
    private val operationMutex = Mutex()
    private val _uiState = MutableStateFlow(WirelessAdbPairingUiState())
    val uiState: StateFlow<WirelessAdbPairingUiState> = _uiState.asStateFlow()

    fun onServiceStarted() {
        refreshEndpoints(serviceActive = true)
        safeAppendLog("已启动无线 ADB 通知栏配对监听")
    }

    fun onServiceStopped() {
        endpointRegistry.clear()
        _uiState.value = WirelessAdbPairingUiState(
            phase = WirelessAdbPairingPhase.IDLE,
            isServiceActive = false,
            message = "已停止无线 ADB 配对监听",
        )
        safeAppendLog("已停止无线 ADB 通知栏配对监听")
    }

    fun refreshEndpoints(serviceActive: Boolean = _uiState.value.isServiceActive): WirelessAdbPairingUiState {
        val pairEp = endpointRegistry.pairingEndpoint.value
        val connEp = endpointRegistry.connectEndpoint.value
        val cur = _uiState.value
        val nextPhase = when {
            cur.phase == WirelessAdbPairingPhase.PAIRING_IN_PROGRESS ||
                cur.phase == WirelessAdbPairingPhase.CONNECTING ||
                cur.phase == WirelessAdbPairingPhase.CONNECTED -> cur.phase
            !serviceActive -> WirelessAdbPairingPhase.IDLE
            pairEp != null -> WirelessAdbPairingPhase.PAIRING_READY
            else -> WirelessAdbPairingPhase.SEARCHING
        }
        val nextMsg = when (nextPhase) {
            WirelessAdbPairingPhase.PAIRING_READY ->
                "已发现配对端口 ${pairEp?.host}:${pairEp?.port}，请下拉通知栏输入 6 位配对码"
            WirelessAdbPairingPhase.SEARCHING ->
                "正在监听无线调试配对服务，请前往「开发者选项 → 无线调试 → 使用配对码配对设备」"
            else -> cur.message
        }
        return cur.copy(
            phase = nextPhase,
            isServiceActive = serviceActive,
            pairingHost = pairEp?.host ?: cur.pairingHost,
            pairingPort = pairEp?.port ?: cur.pairingPort,
            connectHost = connEp?.host ?: cur.connectHost,
            connectPort = connEp?.port ?: cur.connectPort,
            message = nextMsg,
        ).also { _uiState.value = it }
    }

    /**
     * 提交 6 位配对码（支持通知栏 `RemoteInput` 或弹窗手动输入）；配对成功后若已发现连接端口则自动自举连接。
     */
    suspend fun submitPairingCode(
        rawInput: String,
        hostOverride: String? = null,
        portOverride: Int? = null,
    ): WirelessAdbPairingUiState = operationMutex.withLock {
        val parsed = WirelessAdbPairingCodeParser.parse(rawInput)
        if (parsed == null) {
            val msg = "配对码格式无效，请输入 6 位数字（或「配对码:端口」）"
            return@withLock updateFailed(msg)
        }

        val discoveredPair = endpointRegistry.pairingEndpoint.value
        val host = sanitizeHostOverride(hostOverride)
            ?: discoveredPair?.host
            ?: "127.0.0.1"
        val port = parsed.explicitPort
            ?: portOverride?.takeIf { it in 1..65535 }
            ?: discoveredPair?.port
            ?: 0
        if (port !in 1..65535) {
            val msg = "尚未发现无线配对端口，请先在「开发者选项 → 无线调试」点击「使用配对码配对设备」，或输入「配对码:端口」"
            return@withLock updateFailed(msg)
        }

        _uiState.value = _uiState.value.copy(
            phase = WirelessAdbPairingPhase.PAIRING_IN_PROGRESS,
            pairingHost = host,
            pairingPort = port,
            message = "正在配对 $host:$port ...",
        )
        safeAppendLog("开始无线 ADB 配对 ($host:$port)")

        val pairResult = try {
            pairAction(host, port, parsed.pairingCode)
        } catch (e: CancellationException) {
            revertAfterCancellation("已取消无线 ADB 配对")
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "WirelessAdbPairingCoordinator: pairAction threw")
            AdbPairingResult.Failed(t.message ?: t.javaClass.simpleName)
        }

        if (pairResult !is AdbPairingResult.Success) {
            val reason = (pairResult as AdbPairingResult.Failed).reason
            safeAppendLog("无线 ADB 配对失败 ($host:$port): $reason")
            return@withLock updateFailed("配对失败：$reason")
        }

        safeAppendLog("无线 ADB 配对成功 ($host:$port)")

        // 配对成功后若已发现 _adb-tls-connect._tcp 端口，立即自动拉起常驻服务
        val connEp = endpointRegistry.connectEndpoint.value
        if (connEp != null) {
            return@withLock reconnectLocked(hostOverride = connEp.host, portOverride = connEp.port)
        }

        _uiState.value.copy(
            phase = WirelessAdbPairingPhase.PAIRING_READY,
            message = "配对成功！请点击「一键免重配重连」连接无线调试服务",
        ).also { _uiState.value = it }
    }

    /**
     * 设备重启后免重配一键重连：优先使用 mDNS 发现的 `_adb-tls-connect._tcp` 端口，其次使用手动端口或上次记录端点。
     */
    suspend fun reconnect(
        hostOverride: String? = null,
        portOverride: Int? = null,
    ): WirelessAdbPairingUiState = operationMutex.withLock {
        reconnectLocked(hostOverride = hostOverride, portOverride = portOverride)
    }

    private suspend fun reconnectLocked(
        hostOverride: String? = null,
        portOverride: Int? = null,
    ): WirelessAdbPairingUiState {
        val discoveredConn = endpointRegistry.connectEndpoint.value
        val (lastHost, lastPort) = runCatching { lastEndpointProvider() }
            .onFailure { Timber.w(it, "WirelessAdbPairingCoordinator: lastEndpointProvider failed") }
            .getOrDefault(null to 0)
        val host = sanitizeHostOverride(hostOverride)
            ?: discoveredConn?.host
            ?: sanitizeHostOverride(lastHost)
            ?: "127.0.0.1"
        val port = portOverride?.takeIf { it in 1..65535 }
            ?: discoveredConn?.port
            ?: lastPort.takeIf { it in 1..65535 }
            ?: 0

        if (port !in 1..65535) {
            val msg = "未发现无线调试连接端口，请确认已开启「无线调试」或手动输入无线调试端口"
            return updateFailed(msg)
        }

        _uiState.value = _uiState.value.copy(
            phase = WirelessAdbPairingPhase.CONNECTING,
            connectHost = host,
            connectPort = port,
            message = "正在自举连接无线 ADB 服务 ($host:$port)...",
        )

        val connectResult = try {
            connectAction(host, port)
        } catch (e: CancellationException) {
            revertAfterCancellation("已取消无线 ADB 连接")
            throw e
        } catch (t: Throwable) {
            Timber.w(t, "WirelessAdbPairingCoordinator: connectAction threw")
            WirelessAdbBootstrapResult.Failed(t.message ?: t.javaClass.simpleName)
        }

        return when (connectResult) {
            is WirelessAdbBootstrapResult.Success -> {
                safeAppendLog("无线 ADB 免重配重连成功 ($host:$port)")
                _uiState.value.copy(
                    phase = WirelessAdbPairingPhase.CONNECTED,
                    connectHost = host,
                    connectPort = port,
                    message = "无线 ADB 已连接 ($host:$port)",
                ).also { _uiState.value = it }
            }
            is WirelessAdbBootstrapResult.Failed -> {
                safeAppendLog("无线 ADB 重连失败 ($host:$port): ${connectResult.reason}")
                updateFailed("连接失败：${connectResult.reason}")
            }
        }
    }

    private fun safeAppendLog(message: String) {
        val store = persistentLogStore ?: return
        runCatching {
            store.appendSystem(ChannelFailoverController.CHANNEL_LOG_ID, LOG_TAG, message)
        }.onFailure { err ->
            Timber.w(err, "WirelessAdbPairingCoordinator: failed to append log")
        }
    }

    private fun sanitizeHostOverride(raw: String?): String? {
        if (raw == null || raw.any { it.code < 0x20 }) return null
        val cleaned = raw.trim()
        if (cleaned.isEmpty() || cleaned.any { it.isWhitespace() }) return null
        return cleaned
    }

    private fun revertAfterCancellation(reason: String) {
        val cur = _uiState.value
        val pairEp = endpointRegistry.pairingEndpoint.value
        val nextPhase = when {
            !cur.isServiceActive -> WirelessAdbPairingPhase.IDLE
            pairEp != null -> WirelessAdbPairingPhase.PAIRING_READY
            else -> WirelessAdbPairingPhase.SEARCHING
        }
        _uiState.value = cur.copy(
            phase = nextPhase,
            message = reason,
        )
    }

    private fun updateFailed(message: String): WirelessAdbPairingUiState =
        _uiState.value.copy(
            phase = WirelessAdbPairingPhase.FAILED,
            message = message,
        ).also { _uiState.value = it }

    companion object {
        const val LOG_TAG = "WIRELESS_ADB_PAIR"
    }
}

/**
 * M9-4 通知栏 6 位配对码直填前台服务：
 * - 在后台运行 `AdbMdnsDiscovery` 监听 `_adb-tls-pairing._tcp` 与 `_adb-tls-connect._tcp`；
 * - 发布带 `RemoteInput` 的常驻配对通知，用户在系统开发者选项界面下拉通知栏即可直接输入 6 位配对码完成免电脑配对；
 * - 提供对称的「停止配对」通知动作与 `stop(context)` API，配对成功或停止后自动退出前台服务并清理通知。
 */
@AndroidEntryPoint
class WirelessAdbPairingService : Service() {

    @Inject
    lateinit var shizukuManager: ShizukuManager

    @Inject
    lateinit var persistentLogStore: PersistentLogStore

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var discovery: AdbMdnsDiscovery? = null
    private var coordinator: WirelessAdbPairingCoordinator? = null
    private var endpointObserveJob: Job? = null
    private var actionJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        val mdns = AdbMdnsDiscovery(applicationContext)
        discovery = mdns
        val coord = WirelessAdbPairingCoordinator(
            endpointRegistry = mdns.registry,
            pairAction = { host, port, code ->
                shizukuManager.wirelessAdbManager.pair(host = host, port = port, pairingCode = code)
            },
            connectAction = { host, port ->
                val apkPath = applicationInfo?.sourceDir.orEmpty()
                if (apkPath.isBlank()) {
                    WirelessAdbBootstrapResult.Failed("无法读取应用 APK 路径")
                } else {
                    shizukuManager.wirelessAdbManager.connect(
                        apkPath = apkPath,
                        appPackage = packageName,
                        host = host,
                        port = port,
                        useTls = true,
                    )
                }
            },
            lastEndpointProvider = {
                val snap = shizukuManager.wirelessAdbStatusFlow.value
                snap.lastHost to snap.lastPort
            },
            persistentLogStore = persistentLogStore,
        )
        coordinator = coord
        serviceScope.launch {
            coord.uiState.collect { state ->
                _liveState.value = state
                updateNotification(state)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_PAIRING -> {
                stopPairingAndSelf()
                return START_NOT_STICKY
            }
            ACTION_SUBMIT_CODE -> {
                ensureForeground()
                val remoteInput = runCatching { RemoteInput.getResultsFromIntent(intent) }
                    .onFailure { Timber.w(it, "WirelessAdbPairingService: RemoteInput parse failed") }
                    .getOrNull()
                val rawCode = remoteInput?.getCharSequence(KEY_PAIRING_CODE)?.toString()
                    ?: intent.getStringExtra(KEY_PAIRING_CODE)
                    ?: ""
                val hostOverride = intent.getStringExtra(EXTRA_HOST)
                val portOverride = intent.getIntExtra(EXTRA_PORT, 0).takeIf { it in 1..65535 }
                launchSubmitCode(rawCode, hostOverride, portOverride)
                return START_STICKY
            }
            ACTION_RECONNECT -> {
                ensureForeground()
                val hostOverride = intent.getStringExtra(EXTRA_HOST)
                val portOverride = intent.getIntExtra(EXTRA_PORT, 0).takeIf { it > 0 }
                launchReconnect(hostOverride, portOverride)
                return START_STICKY
            }
            else -> {
                ensureForeground()
                startDiscoveryIfNeeded()
                return START_STICKY
            }
        }
    }

    private fun ensureForeground() {
        val notification = buildNotification(_liveState.value)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { err ->
            Timber.w(err, "WirelessAdbPairingService: startForeground failed")
        }
    }

    private fun startDiscoveryIfNeeded() {
        val mdns = discovery ?: return
        val coord = coordinator ?: return
        mdns.start()
        coord.onServiceStarted()
        if (endpointObserveJob == null) {
            endpointObserveJob = serviceScope.launch {
                launch {
                    mdns.pairingEndpoint.collect { coord.refreshEndpoints(serviceActive = true) }
                }
                launch {
                    mdns.connectEndpoint.collect { coord.refreshEndpoints(serviceActive = true) }
                }
            }
        }
    }

    private fun launchSubmitCode(rawCode: String, hostOverride: String?, portOverride: Int?) {
        val coord = coordinator ?: return
        actionJob?.cancel()
        actionJob = serviceScope.launch {
            val state = withContext(Dispatchers.IO) {
                coord.submitPairingCode(rawCode, hostOverride, portOverride)
            }
            if (state.phase == WirelessAdbPairingPhase.CONNECTED) {
                runCatching { shizukuManager.refreshAccess() }
                    .onFailure { Timber.w(it, "WirelessAdbPairingService: refreshAccess failed after pair") }
                stopPairingAndSelf()
            }
        }
    }

    private fun launchReconnect(hostOverride: String?, portOverride: Int?) {
        val coord = coordinator ?: return
        startDiscoveryIfNeeded()
        actionJob?.cancel()
        actionJob = serviceScope.launch {
            val state = withContext(Dispatchers.IO) {
                coord.reconnect(hostOverride, portOverride)
            }
            if (state.phase == WirelessAdbPairingPhase.CONNECTED) {
                runCatching { shizukuManager.refreshAccess() }
                    .onFailure { Timber.w(it, "WirelessAdbPairingService: refreshAccess failed after reconnect") }
                stopPairingAndSelf()
            }
        }
    }

    private fun stopPairingAndSelf() {
        actionJob?.cancel()
        actionJob = null
        endpointObserveJob?.cancel()
        endpointObserveJob = null
        discovery?.stop()
        coordinator?.onServiceStopped()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { Timber.w(it, "WirelessAdbPairingService: stopForeground failed") }
        runCatching { stopSelf() }
            .onFailure { Timber.w(it, "WirelessAdbPairingService: stopSelf failed") }
    }

    override fun onDestroy() {
        actionJob?.cancel()
        endpointObserveJob?.cancel()
        discovery?.stop()
        if (_liveState.value.isServiceActive) {
            coordinator?.onServiceStopped()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "无线 ADB 配对引导",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "用于在开发者选项无线调试界面直接通过通知栏输入 6 位配对码"
                }
                nm.createNotificationChannel(channel)
            }
        }.onFailure { Timber.w(it, "WirelessAdbPairingService: ensureChannel failed") }
    }

    private fun updateNotification(state: WirelessAdbPairingUiState) {
        if (!state.isServiceActive) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        runCatching { nm.notify(NOTIFICATION_ID, buildNotification(state)) }
            .onFailure { Timber.w(it, "WirelessAdbPairingService: failed to update notification") }
    }

    private fun buildNotification(state: WirelessAdbPairingUiState): Notification {
        val openAppIntent = Intent(this, MoonClickerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val replyIntent = Intent(this, WirelessAdbPairingService::class.java).apply {
            action = ACTION_SUBMIT_CODE
        }
        val replyFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val replyPending = PendingIntent.getService(this, 1, replyIntent, replyFlags)
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("输入 6 位配对码（或 配对码:端口）")
            .build()
        val replyAction = NotificationCompat.Action.Builder(
            R.drawable.ic_launcher_foreground,
            "输入 6 位配对码",
            replyPending,
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()

        val stopIntent = Intent(this, WirelessAdbPairingService::class.java).apply {
            action = ACTION_STOP_PAIRING
        }
        val stopPending = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title = when (state.phase) {
            WirelessAdbPairingPhase.PAIRING_READY -> "已发现无线配对端口 (${state.pairingPort})"
            WirelessAdbPairingPhase.PAIRING_IN_PROGRESS -> "正在执行无线 ADB 配对..."
            WirelessAdbPairingPhase.CONNECTING -> "正在连接无线 ADB 服务..."
            WirelessAdbPairingPhase.CONNECTED -> "无线 ADB 已连接"
            WirelessAdbPairingPhase.FAILED -> "无线 ADB 配对/连接未完成"
            else -> "正在搜索无线调试配对服务..."
        }
        val body = state.message.ifBlank {
            "请前往「开发者选项 → 无线调试 → 使用配对码配对设备」，然后在此输入 6 位配对码"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(contentPending)
            .addAction(replyAction)
            .addAction(0, "停止配对", stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "wireless_adb_pairing"
        const val NOTIFICATION_ID = 3901
        const val KEY_PAIRING_CODE = "key_wireless_adb_pairing_code"
        const val EXTRA_HOST = "extra_wireless_adb_host"
        const val EXTRA_PORT = "extra_wireless_adb_port"
        const val ACTION_START_PAIRING = "com.xaxaxax.moonclicker.action.START_WIRELESS_ADB_PAIRING"
        const val ACTION_SUBMIT_CODE = "com.xaxaxax.moonclicker.action.SUBMIT_WIRELESS_ADB_CODE"
        const val ACTION_RECONNECT = "com.xaxaxax.moonclicker.action.RECONNECT_WIRELESS_ADB"
        const val ACTION_STOP_PAIRING = "com.xaxaxax.moonclicker.action.STOP_WIRELESS_ADB_PAIRING"

        private val _liveState = MutableStateFlow(WirelessAdbPairingUiState())
        val liveState: StateFlow<WirelessAdbPairingUiState> = _liveState.asStateFlow()

        fun startPairing(context: Context): Boolean = runCatching {
            val intent = Intent(context, WirelessAdbPairingService::class.java).apply {
                action = ACTION_START_PAIRING
            }
            ContextCompat.startForegroundService(context, intent)
            true
        }.onFailure { err ->
            Timber.w(err, "Failed to start WirelessAdbPairingService")
        }.getOrDefault(false)

        fun stopPairing(context: Context) {
            runCatching {
                val intent = Intent(context, WirelessAdbPairingService::class.java).apply {
                    action = ACTION_STOP_PAIRING
                }
                context.startService(intent)
            }.onFailure { err ->
                Timber.w(err, "Failed to stop WirelessAdbPairingService")
            }
        }
    }
}
