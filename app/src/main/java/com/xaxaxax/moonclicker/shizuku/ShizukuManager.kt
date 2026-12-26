package com.xaxaxax.moonclicker.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import androidx.core.net.toUri
import com.xaxaxax.moonclicker.BuildConfig
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.MoonClickerService
import com.xaxaxax.moonclicker.backend.AccessibilityMoonClickerService
import com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService
import com.xaxaxax.moonclicker.backend.RootMoonClickerService
import com.xaxaxax.moonclicker.backend.ChannelFailoverController
import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.backend.ChannelProbePort
import com.xaxaxax.moonclicker.backend.ChannelRecoveryAction
import com.xaxaxax.moonclicker.backend.ChannelRecoveryResult
import com.xaxaxax.moonclicker.adb.AdbKeyStore
import com.xaxaxax.moonclicker.adb.WirelessAdbChannelManager
import com.xaxaxax.moonclicker.adb.WirelessAdbConnectionStatus
import com.xaxaxax.moonclicker.adb.WirelessAdbStatusSnapshot
import com.xaxaxax.moonclicker.backend.WorkMode
import java.io.File
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.core.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import timber.log.Timber
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** 放棄等待 bind 的時限，逾時後狀態退回 [ShizukuConnectionStatus.DISCONNECTED]。 */
val BIND_TIMEOUT = 10.seconds

/** 重啟時等舊行程退場的時限。 */
private val STOP_TIMEOUT = 5.seconds

private enum class ShizukuAccess { NOT_INSTALLED, NOT_RUNNING, NEED_PERMISSION, GRANTED }

/**
 * 統一管理三種執行模式的後端服務：
 * - [WorkMode.SHIZUKU]：原本的 Shizuku UserService
 * - [WorkMode.ROOT]：透過 `su` 的 [RootMoonClickerService]
 * - [WorkMode.ACCESSIBILITY]：透過系統無障礙的 [AccessibilityMoonClickerService]
 */
class ShizukuManager(
    private val context: Context,
    private val appSettings: AppSettings? = null,
    private val persistentLogStore: PersistentLogStore? = null,
) {
    private val myUid: Int get() = Process.myUid()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val _access = MutableStateFlow(ShizukuAccess.NOT_RUNNING)
    private val _rootGranted = MutableStateFlow(false)

    private val _shizukuServiceFlow = MutableStateFlow<IMoonClickerService?>(null)
    private val rootService: RootMoonClickerService by lazy { RootMoonClickerService(context, persistentLogStore) }
    private val accessibilityService: AccessibilityMoonClickerService by lazy { AccessibilityMoonClickerService(context) }

    val wirelessAdbManager: WirelessAdbChannelManager = WirelessAdbChannelManager(
        keyStore = AdbKeyStore(File(File(context.filesDir, "wireless_adb"), "adb_key.p12")),
        persistentLogStore = persistentLogStore,
        onBinderDied = {
            if (leases.count.value > 0) {
                scope.launch { channelFailover.probeAndRecover("wireless_adb_binder_dead", allowFailover = true) }
            }
        },
    )

    val wirelessAdbStatusFlow: StateFlow<WirelessAdbStatusSnapshot>
        get() = wirelessAdbManager.statusFlow

    val preferredWorkModeFlow: StateFlow<WorkMode> =
        appSettings?.workMode ?: MutableStateFlow(WorkMode.SHIZUKU).asStateFlow()

    /** 故障降級期間覆寫的實際運行通道（null 表示與使用者偏好一致）。 */
    private val _activeModeOverride = MutableStateFlow<WorkMode?>(null)

    val workModeFlow: StateFlow<WorkMode> = combine(
        preferredWorkModeFlow,
        _activeModeOverride,
    ) { preferred, overrideMode ->
        overrideMode ?: preferred
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = preferredWorkModeFlow.value,
    )

    val currentWorkMode: WorkMode
        get() = workModeFlow.value

    val serviceFlow: StateFlow<IMoonClickerService?> = combine(
        workModeFlow,
        _shizukuServiceFlow,
        wirelessAdbManager.serviceFlow,
        _rootGranted,
        MoonClickerAccessibilityService.instanceFlow,
    ) { mode, shizukuSvc, wirelessSvc, rootOk, a11yInstance ->
        when (mode) {
            WorkMode.SHIZUKU -> shizukuSvc
            WorkMode.WIRELESS_ADB -> wirelessSvc
            WorkMode.ROOT -> if (rootOk) rootService else null
            WorkMode.ACCESSIBILITY -> if (a11yInstance != null) accessibilityService else null
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = null,
    )

    val service: IMoonClickerService?
        get() = serviceFlow.value

    /** 持有租約時服務會被啟動、不會被自動停止，見 [UserServiceLeases]。 */
    val leases = UserServiceLeases()

    /** bind 已送出但服務還沒接上，也就是 UI 的「連線中」。 */
    private val _isBinding = MutableStateFlow(false)

    /** 唯一對外的後端連線狀態，Displays/Scripts/Settings 共用同一份判斷。 */
    val statusFlow: StateFlow<ShizukuConnectionStatus> = combine(
        workModeFlow,
        _access,
        serviceFlow,
        _isBinding,
        combine(MoonClickerAccessibilityService.instanceFlow, wirelessAdbManager.statusFlow) { a11y, wireless -> a11y to wireless },
    ) { mode, access, svc, binding, (a11yInstance, wirelessSnap) ->
        when (mode) {
            WorkMode.SHIZUKU -> when {
                access == ShizukuAccess.NOT_INSTALLED -> ShizukuConnectionStatus.NOT_INSTALLED
                access == ShizukuAccess.NOT_RUNNING -> ShizukuConnectionStatus.NOT_RUNNING
                access == ShizukuAccess.NEED_PERMISSION -> ShizukuConnectionStatus.NEED_PERMISSION
                svc != null -> ShizukuConnectionStatus.CONNECTED
                binding -> ShizukuConnectionStatus.CONNECTING
                else -> ShizukuConnectionStatus.DISCONNECTED
            }
            WorkMode.WIRELESS_ADB -> when (wirelessSnap.status) {
                WirelessAdbConnectionStatus.CONNECTED -> ShizukuConnectionStatus.CONNECTED
                WirelessAdbConnectionStatus.CONNECTING -> ShizukuConnectionStatus.CONNECTING
                WirelessAdbConnectionStatus.PAIRED_DISCONNECTED -> ShizukuConnectionStatus.DISCONNECTED
                WirelessAdbConnectionStatus.UNPAIRED -> ShizukuConnectionStatus.NEED_PERMISSION
            }
            WorkMode.ROOT -> when {
                svc != null -> ShizukuConnectionStatus.CONNECTED
                binding -> ShizukuConnectionStatus.CONNECTING
                else -> ShizukuConnectionStatus.NEED_PERMISSION
            }
            WorkMode.ACCESSIBILITY -> when {
                a11yInstance != null -> ShizukuConnectionStatus.CONNECTED
                else -> ShizukuConnectionStatus.NEED_PERMISSION
            }
        }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = ShizukuConnectionStatus.NOT_RUNNING,
    )

    val status: ShizukuConnectionStatus
        get() = statusFlow.value

    // -------------------------------------------------------------
    // 單例 UserService: IMoonClickerService (Shizuku 模式)
    // -------------------------------------------------------------
    private val serviceArgs = Shizuku.UserServiceArgs(
        ComponentName(BuildConfig.APPLICATION_ID, MoonClickerService::class.java.name)
    )
        .processNameSuffix("MoonClickerService")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            _shizukuServiceFlow.value = if (binder.isBinderAlive) {
                IMoonClickerService.Stub.asInterface(binder)
            } else {
                null
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            Timber.d("MoonClickerService disconnected")
            _shizukuServiceFlow.value = null
            if (leases.count.value > 0) {
                scope.launch { channelFailover.probeAndRecover("service_disconnected", allowFailover = true) }
            }
        }
    }

    private var bindJob: Job? = null
    private var bindJobStarts = false
    private var connectGeneration = 0

    val channelFailover: ChannelFailoverController = ChannelFailoverController(
        scope = scope,
        logStore = persistentLogStore,
        port = object : ChannelProbePort {
            override fun currentPreferredMode(): WorkMode = preferredWorkModeFlow.value

            override suspend fun isChannelHealthy(mode: WorkMode): Boolean = when (mode) {
                WorkMode.SHIZUKU -> runCatching {
                    Shizuku.pingBinder() && _shizukuServiceFlow.value?.asBinder()?.isBinderAlive == true
                }.getOrDefault(false)
                WorkMode.WIRELESS_ADB -> wirelessAdbManager.isHealthy()
                WorkMode.ROOT -> _rootGranted.value && RootMoonClickerService.isRootAvailable()
                WorkMode.ACCESSIBILITY -> MoonClickerAccessibilityService.instance != null
            }

            override fun channelDetail(mode: WorkMode): String? = when (mode) {
                WorkMode.WIRELESS_ADB -> wirelessAdbManager.probeDetail()
                else -> null
            }

            override suspend fun reconnectChannel(mode: WorkMode): Boolean = when (mode) {
                WorkMode.SHIZUKU -> {
                    val granted = runCatching {
                        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                    }.getOrDefault(false)
                    if (!granted) {
                        false
                    } else {
                        _access.value = ShizukuAccess.GRANTED
                        connectForRecovery()
                        withTimeoutOrNull(3.seconds) { _shizukuServiceFlow.filterNotNull().first() } != null
                    }
                }
                WorkMode.WIRELESS_ADB -> {
                    val apkPath = context.applicationInfo?.sourceDir.orEmpty()
                    if (apkPath.isBlank()) false
                    else wirelessAdbManager.reconnectLastEndpoint(apkPath = apkPath, appPackage = context.packageName)
                }
                WorkMode.ROOT -> {
                    val ok = RootMoonClickerService.isRootAvailable()
                    _rootGranted.value = ok
                    ok
                }
                WorkMode.ACCESSIBILITY -> MoonClickerAccessibilityService.instance != null
            }

            override suspend fun activateChannel(mode: WorkMode) {
                _activeModeOverride.value = if (mode == preferredWorkModeFlow.value) null else mode
                if (mode == WorkMode.ROOT && !_rootGranted.value) {
                    _rootGranted.value = RootMoonClickerService.isRootAvailable()
                }
            }
        },
    )

    val channelHealthFlow: StateFlow<ChannelHealthSnapshot> get() = channelFailover.stateFlow

    suspend fun triggerChannelRecovery(
        trigger: String = "manual",
        allowFailover: Boolean = true,
    ): ChannelRecoveryResult = channelFailover.probeAndRecover(trigger = trigger, allowFailover = allowFailover)

    init {
        Shizuku.addBinderReceivedListenerSticky { refreshAccess() }
        Shizuku.addBinderDeadListener {
            _access.value = ShizukuAccess.NOT_RUNNING
            _shizukuServiceFlow.value = null
            scope.launch { channelFailover.probeAndRecover("binder_dead", allowFailover = true) }
        }
        Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == myUid) {
                _access.value = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    ShizukuAccess.GRANTED
                } else {
                    ShizukuAccess.NEED_PERMISSION
                }
            }
        }

        // 使用者主動切換偏好模式時清除降級覆寫並通知控制器
        scope.launch {
            preferredWorkModeFlow.collect { preferred ->
                _activeModeOverride.value = null
                channelFailover.onPreferredModeChanged(preferred)
                if (preferred == WorkMode.ROOT) {
                    checkRootAccessAsync()
                }
            }
        }

        // 有活躍租約時自動開啟通道心跳，空閒時自動停止不耗電
        scope.launch {
            leases.count.collect { count ->
                if (count > 0) channelFailover.startHeartbeat() else channelFailover.stopHeartbeat()
            }
        }

        scope.launch {
            combine(workModeFlow, _access, _shizukuServiceFlow) { mode, access, svc ->
                mode == WorkMode.SHIZUKU && access == ShizukuAccess.GRANTED && svc == null
            }.distinctUntilChanged().collect { canAttach ->
                if (canAttach) connect(startIfNotRunning = false)
            }
        }

        scope.launch {
            combine(workModeFlow, _access, leases.count) { mode, access, count ->
                mode == WorkMode.SHIZUKU && access == ShizukuAccess.GRANTED && count > 0
            }.distinctUntilChanged().collect { wanted ->
                if (wanted) startUserService()
            }
        }
    }

    fun checkRootAccessAsync() {
        scope.launch(Dispatchers.IO) {
            _isBinding.value = true
            try {
                _rootGranted.value = RootMoonClickerService.isRootAvailable()
            } finally {
                _isBinding.value = false
            }
        }
    }

    fun refreshAccess() {
        when (currentWorkMode) {
            WorkMode.SHIZUKU -> {
                _access.value = when {
                    !Shizuku.pingBinder() ->
                        if (shizukuPackageName() == null) ShizukuAccess.NOT_INSTALLED else ShizukuAccess.NOT_RUNNING

                    runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                        .getOrDefault(false) -> ShizukuAccess.GRANTED

                    else -> ShizukuAccess.NEED_PERMISSION
                }
            }
            WorkMode.WIRELESS_ADB -> {
                wirelessAdbManager.refreshPairingStatus()
            }
            WorkMode.ROOT -> checkRootAccessAsync()
            WorkMode.ACCESSIBILITY -> {
                // Accessibility state is reactive via MoonClickerAccessibilityService.instanceFlow
            }
        }
    }

    /** 啟動目前模式的服務。 */
    fun startUserService() {
        when (currentWorkMode) {
            WorkMode.SHIZUKU -> connect(startIfNotRunning = true)
            WorkMode.WIRELESS_ADB -> {
                if (!wirelessAdbManager.isHealthy()) {
                    scope.launch {
                        val apkPath = context.applicationInfo?.sourceDir.orEmpty()
                        if (apkPath.isNotBlank()) {
                            wirelessAdbManager.reconnectLastEndpoint(apkPath = apkPath, appPackage = context.packageName)
                        }
                    }
                }
            }
            WorkMode.ROOT -> if (!_rootGranted.value) checkRootAccessAsync()
            WorkMode.ACCESSIBILITY -> Unit
        }
    }

    @Synchronized
    fun stopUserService() {
        when (currentWorkMode) {
            WorkMode.SHIZUKU -> {
                connectGeneration++
                bindJob?.cancel()
                _isBinding.value = false
                try {
                    Shizuku.unbindUserService(serviceArgs, serviceConnection, true)
                } catch (e: Exception) {
                    Timber.e(e, "Failed to stop UserService")
                }
            }
            WorkMode.WIRELESS_ADB -> {
                scope.launch { wirelessAdbManager.disconnect(stopRemote = true) }
            }
            WorkMode.ROOT -> rootService.destroy()
            WorkMode.ACCESSIBILITY -> accessibilityService.destroy()
        }
    }

    fun restartUserService() {
        if (currentWorkMode != WorkMode.SHIZUKU) {
            refreshAccess()
            return
        }
        scope.launch {
            stopUserService()
            withTimeoutOrNull(STOP_TIMEOUT) { _shizukuServiceFlow.first { it == null }; Unit }
                ?: Timber.w("Timed out waiting for MoonClickerService to stop")
            startUserService()
        }
    }

    private fun connectForRecovery() {
        if (_shizukuServiceFlow.value != null) return
        if (_access.value != ShizukuAccess.GRANTED) return
        runCatching { Shizuku.bindUserService(serviceArgs, serviceConnection) }
            .onFailure { Timber.w(it, "Failed to bind UserService during recovery") }
    }

    @Synchronized
    private fun connect(startIfNotRunning: Boolean) {
        if (currentWorkMode != WorkMode.SHIZUKU) return
        if (_shizukuServiceFlow.value != null) return
        if (bindJob?.isActive == true) {
            if (bindJobStarts || !startIfNotRunning) return
            bindJob?.cancel()
        }
        if (_access.value != ShizukuAccess.GRANTED) {
            Timber.w("Shizuku permission not available, skip connecting")
            return
        }

        val generation = ++connectGeneration
        bindJobStarts = startIfNotRunning
        _isBinding.value = true
        bindJob = scope.launch {
            try {
                if (startIfNotRunning) {
                    Shizuku.bindUserService(serviceArgs, serviceConnection)
                } else if (Shizuku.peekUserService(serviceArgs, serviceConnection) < 0) {
                    Timber.d("MoonClickerService is not running, staying disconnected")
                    return@launch
                }
                withTimeoutOrNull(BIND_TIMEOUT) { _shizukuServiceFlow.filterNotNull().first() }
                    ?: Timber.w("Timed out waiting for MoonClickerService to connect")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to connect to UserService")
                _shizukuServiceFlow.value = null
            } finally {
                synchronized(this@ShizukuManager) {
                    if (generation == connectGeneration) _isBinding.value = false
                }
            }
        }
    }

    suspend inline fun <R> withService(
        timeout: Duration = BIND_TIMEOUT,
        block: suspend (IMoonClickerService) -> R
    ): Result<R> = leases.hold {
        var connected = false
        val firstAttempt = runCatching {
            if (service == null) startUserService()
            val svc = withTimeout(timeout) {
                serviceFlow.filterNotNull().first()
            }
            connected = true
            block(svc)
        }
        if (firstAttempt.isSuccess) return@hold firstAttempt
        val firstErr = firstAttempt.exceptionOrNull()
        if (firstErr is CancellationException && firstErr !is TimeoutCancellationException) {
            throw firstErr
        }
        if (connected) Timber.w(firstErr, "MoonClickerService call failed, attempting channel recovery")
        else Timber.w(firstErr, "Could not connect to MoonClickerService (mode=$currentWorkMode), attempting failover")
        val recovery = runCatching { triggerChannelRecovery("service_call_failure", allowFailover = true) }
            .onFailure { err ->
                if (err is CancellationException) throw err
                Timber.w(err, "Channel recovery probe failed during withService")
            }
            .getOrNull()
        if (recovery != null && (
                recovery.action == ChannelRecoveryAction.RECONNECTED ||
                recovery.action == ChannelRecoveryAction.DEGRADED_FAILOVER ||
                recovery.action == ChannelRecoveryAction.FAILBACK_RESTORED
            )
        ) {
            return@hold runCatching {
                val svc = withTimeout(timeout) { serviceFlow.filterNotNull().first() }
                block(svc)
            }.onFailure { err ->
                if (err is CancellationException && err !is TimeoutCancellationException) throw err
                Timber.e(err, "Retry after channel recovery also failed (mode=$currentWorkMode)")
            }
        }
        firstAttempt
    }

    // -------------------------------------------------------------
    // Actions
    // -------------------------------------------------------------

    fun requestPermission() {
        when (currentWorkMode) {
            WorkMode.SHIZUKU -> when (_access.value) {
                ShizukuAccess.NOT_INSTALLED, ShizukuAccess.NOT_RUNNING -> Timber.w("Shizuku binder is not available")
                ShizukuAccess.NEED_PERMISSION -> Shizuku.requestPermission(myUid)
                ShizukuAccess.GRANTED -> Timber.d("Already has permission")
            }
            WorkMode.WIRELESS_ADB -> startUserService()
            WorkMode.ROOT -> checkRootAccessAsync()
            WorkMode.ACCESSIBILITY -> {
                runCatching { context.startActivity(getAccessibilitySettingsIntent()) }
                    .onFailure { Timber.w(it, "Failed to open accessibility settings") }
            }
        }
    }

    fun getAccessibilitySettingsIntent(): Intent =
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    suspend fun grantRuntimePermission(permissionName: String): Boolean =
        withService { it.grantRuntimePermission(context.packageName, permissionName) }
            .getOrDefault(false)

    fun currentUid(): Int? {
        if (currentWorkMode != WorkMode.SHIZUKU) return null
        if (!Shizuku.pingBinder()) return null
        return runCatching { Shizuku.getUid() }
            .onFailure { Timber.w(it, "Failed to query Shizuku uid") }
            .getOrNull()
            ?.takeIf { it >= 0 }
    }

    private fun shizukuPackageName(): String? =
        runCatching { context.packageManager.getPermissionInfo(ShizukuProvider.PERMISSION, 0) }
            .getOrNull()?.packageName

    fun getInstallShizukuIntent(): Intent =
        Intent(Intent.ACTION_VIEW, "market://details?id=moe.shizuku.privileged.api".toUri())
            .takeIf { it.resolveActivity(context.packageManager) != null }
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(Intent.ACTION_VIEW, "https://shizuku.rikka.app/download/".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun getLaunchShizukuIntent(): Intent? =
        shizukuPackageName()
            ?.let { context.packageManager.getLaunchIntentForPackage(it) }
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

/** 宣告順序即階梯順序，[isAuthorized] 靠它比較。 */
enum class ShizukuConnectionStatus {
    NOT_INSTALLED,
    NOT_RUNNING,
    NEED_PERMISSION,
    DISCONNECTED,
    CONNECTING,
    CONNECTED;

    /** 已授權，不論 UserService 連上沒。 */
    val isAuthorized: Boolean get() = this >= DISCONNECTED

    val isConnected: Boolean get() = this == CONNECTED
}
