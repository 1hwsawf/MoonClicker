package com.xaxaxax.moonclicker.ui.permission

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService
import com.xaxaxax.moonclicker.backend.RootMoonClickerService
import com.xaxaxax.moonclicker.adb.WirelessAdbStatusSnapshot
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.permission.HealthFixAction
import com.xaxaxax.moonclicker.permission.HealthReport
import com.xaxaxax.moonclicker.permission.KeepAliveHealthChecker
import com.xaxaxax.moonclicker.permission.PermissionManager
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@HiltViewModel
class HealthCheckViewModel @Inject constructor(
    @param:ApplicationContext
    private val context: Context,
    private val appSettings: AppSettings,
    private val shizukuManager: ShizukuManager,
    private val permissionManager: PermissionManager,
) : ViewModel() {

    private val refreshTick = MutableStateFlow(0L)
    private val rootAvailable = MutableStateFlow(false)

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val baseStatus = combine(
        appSettings.workMode,
        shizukuManager.statusFlow,
        shizukuManager.wirelessAdbStatusFlow,
        permissionManager.hasNotificationPermission,
        MoonClickerAccessibilityService.instanceFlow,
    ) { mode, shizuku, wirelessAdb, notif, acc ->
        BaseStatus(mode, shizuku, wirelessAdb, notif, acc != null)
    }

    val report: StateFlow<HealthReport> = combine(
        baseStatus,
        rootAvailable,
        refreshTick,
    ) { base, rootOk, _ ->
        val snapshot = KeepAliveHealthChecker.collectSnapshot(
            context = context,
            workMode = base.workMode,
            shizukuStatus = base.shizukuStatus,
            wirelessAdbStatus = base.wirelessAdbStatus,
            rootAvailable = rootOk,
            accessibilityConnected = base.accessibilityConnected,
            hasNotificationPermission = base.hasNotificationPermission,
        )
        KeepAliveHealthChecker.evaluate(snapshot)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = KeepAliveHealthChecker.evaluate(
            KeepAliveHealthChecker.collectSnapshot(
                context = context,
                workMode = appSettings.workMode.value,
                shizukuStatus = shizukuManager.statusFlow.value,
                wirelessAdbStatus = shizukuManager.wirelessAdbStatusFlow.value,
                rootAvailable = false,
                accessibilityConnected = MoonClickerAccessibilityService.instance != null,
                hasNotificationPermission = permissionManager.hasNotificationPermission.value,
            ),
        ),
    )

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _isChecking.value = true
            try {
                permissionManager.refreshPermissions()
                shizukuManager.refreshAccess()
                val hasRoot = withContext(Dispatchers.IO) {
                    runCatching { RootMoonClickerService.isRootAvailable() }.getOrElse { err ->
                        if (err is CancellationException) throw err
                        Timber.w(err, "Failed to probe root availability in HealthCheckViewModel")
                        false
                    }
                }
                rootAvailable.value = hasRoot
                refreshTick.value = System.currentTimeMillis()
            } finally {
                _isChecking.value = false
            }
        }
    }

    fun executeFix(action: HealthFixAction) {
        when (action) {
            HealthFixAction.REQUEST_ROOT -> {
                refresh()
                _message.value = "已重新检测 Root 权限状态"
                return
            }
            HealthFixAction.CONNECT_SHIZUKU -> {
                shizukuManager.refreshAccess()
                shizukuManager.startUserService()
                _message.value = "正在拉起 Shizuku 后台服务..."
                return
            }
            HealthFixAction.CONNECT_WIRELESS_ADB -> {
                shizukuManager.refreshAccess()
                shizukuManager.startUserService()
                _message.value = "正在通过内置无线 ADB 重连后台引擎..."
                return
            }
            else -> Unit
        }
        val launched = KeepAliveHealthChecker.launchFixAction(context, action)
        if (!launched) {
            _message.value = "未能直接打开该系统页面，请在系统设置中手动配置"
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    private data class BaseStatus(
        val workMode: WorkMode,
        val shizukuStatus: com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus,
        val wirelessAdbStatus: WirelessAdbStatusSnapshot,
        val hasNotificationPermission: Boolean,
        val accessibilityConnected: Boolean,
    )
}
