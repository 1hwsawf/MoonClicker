package com.xaxaxax.moonclicker

import android.app.Application
import android.content.ComponentCallbacks2
import com.xaxaxax.moonclicker.vision.TemplateByteCache
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.bluetooth.BluetoothDevice
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import com.xaxaxax.moonclicker.script.ScheduleSystemEvent
import android.os.Build
import com.xaxaxax.moonclicker.notification.BatteryThermalGuard
import com.xaxaxax.moonclicker.notification.BatteryThermalSample
import com.xaxaxax.moonclicker.notification.GuardConfig
import com.xaxaxax.moonclicker.notification.GuardDecision
import com.xaxaxax.moonclicker.notification.ScriptStatusNotifier
import com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.overlay.VolumeKeyEmergencyStopper
import com.xaxaxax.moonclicker.overlay.VolumeKeyTriggerResult
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.permission.SystemHealthService
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptScheduler
import com.xaxaxax.moonclicker.script.UnicodeTextInputHelper
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.UserServiceAutoStopper
import com.xaxaxax.moonclicker.shizuku.UserServiceForegroundLease
import dagger.hilt.android.HiltAndroidApp
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

@HiltAndroidApp
class MoonClickerApplication : Application() {
    companion object {
        lateinit var instance: MoonClickerApplication
            private set
    }

    @Inject
    lateinit var shizukuManager: ShizukuManager

    @Inject
    lateinit var foregroundLease: UserServiceForegroundLease

    /** 注入即開始運作；放在這裡是為了讓它在每個 App 行程裡都存在，包括沒有 UI 的那種。 */
    @Inject
    lateinit var autoStopper: UserServiceAutoStopper

    /** 注入即啟動腳本定時排程器。 */
    @Inject
    lateinit var scriptScheduler: ScriptScheduler

    @Inject
    lateinit var scriptSession: ScriptSession

    @Inject
    lateinit var appSettings: AppSettings

    @Inject
    lateinit var scriptStatusNotifier: ScriptStatusNotifier

    @Inject
    lateinit var batteryThermalGuard: BatteryThermalGuard

    @Inject
    lateinit var persistentLogStore: PersistentLogStore

    private val volumeKeyStopper = VolumeKeyEmergencyStopper()

    private fun handleVolumeDownShortcut(): Boolean {
        val result = volumeKeyStopper.onVolumeDownTriggered(
            action = appSettings.volumeDownShortcutAction.value,
            isAnyScriptRunning = scriptSession.isAnyRunning.value,
            isAnyScriptPaused = scriptSession.isAnyPaused.value,
        )
        return when (result) {
            VolumeKeyTriggerResult.IGNORED -> false
            VolumeKeyTriggerResult.STOPPED -> {
                scriptSession.stopAll()
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this, "音量减快捷键：已急停脚本", Toast.LENGTH_SHORT).show()
                }
                true
            }
            VolumeKeyTriggerResult.PAUSED -> {
                scriptSession.pause()
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this, "音量减快捷键：已暂停脚本", Toast.LENGTH_SHORT).show()
                }
                true
            }
            VolumeKeyTriggerResult.RESUMED -> {
                scriptSession.resume()
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this, "音量减快捷键：已继续脚本", Toast.LENGTH_SHORT).show()
                }
                true
            }
        }
    }

    override fun onCreate() {
        instance = this
        super.onCreate()
        CrashLogManager.installGlobalHandler(this, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())
        MoonClickerAccessibilityService.onVolumeDownStop = { handleVolumeDownShortcut() }
        UnicodeTextInputHelper.accessibilityTextSetter = { text, clearFirst ->
            MoonClickerAccessibilityService.instance?.setFocusedInputText(text, clearFirst) == true
        }
        MoonClickerAccessibilityService.onServiceDisconnected = {
            if (appSettings.workMode.value == WorkMode.ACCESSIBILITY) {
                Timber.w("Accessibility service disconnected while in ACCESSIBILITY work mode")
                scriptStatusNotifier.showProtectionAlert(
                    "无障碍服务异常断连",
                    "检测到无障碍服务被系统关闭或回收，请前往系统无障碍设置重新开启开关以恢复运行。",
                )
            }
        }
        // 兼容 Shizuku / Root 模式：无需开启无障碍也能监听系统音量降低广播实现一键急停或暂停
        val volumeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != VolumeKeyEmergencyStopper.ACTION_VOLUME_CHANGED) return
                runCatching {
                    val prev = intent.getIntExtra(VolumeKeyEmergencyStopper.EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
                    val now = intent.getIntExtra(VolumeKeyEmergencyStopper.EXTRA_VOLUME_STREAM_VALUE, -1)
                    if (VolumeKeyEmergencyStopper.isVolumeDecreased(prev, now)) {
                        handleVolumeDownShortcut()
                    }
                }.onFailure { Timber.w(it, "Volume shortcut broadcast handling failed") }
            }
        }
        safeRegisterReceiver(volumeReceiver, IntentFilter(VolumeKeyEmergencyStopper.ACTION_VOLUME_CHANGED), "volume")
        // 低电量/过热保护监听：根据系统电池广播自动暂停并在恢复安全范围后自动继续
        val batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
                runCatching {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                    val config = GuardConfig(
                        enabled = appSettings.deviceProtectionEnabled.value,
                        lowBatteryPercent = appSettings.lowBatteryPausePercent.value,
                        overheatTempC = appSettings.overheatPauseTempC.value,
                    )
                    when (
                        val decision = batteryThermalGuard.evaluate(
                            config = config,
                            sample = BatteryThermalSample.fromRawExtras(level, scale, charging, tempTenths),
                            isAnyScriptRunning = scriptSession.isAnyRunning.value,
                            isAnyScriptPaused = scriptSession.isAnyPaused.value,
                        )
                    ) {
                        GuardDecision.None -> Unit
                        is GuardDecision.AutoPause -> {
                            Timber.w("Device protection auto-pause: %s", decision.summary)
                            persistentLogStore.appendSystem(SystemHealthService.HEALTH_LOG_ID, "THERMAL", decision.summary)
                            scriptSession.pause()
                            scriptStatusNotifier.showProtectionAlert("设备保护已自动暂停脚本", decision.summary)
                        }
                        is GuardDecision.AutoResume -> {
                            Timber.i("Device protection auto-resume: %s", decision.summary)
                            persistentLogStore.appendSystem(SystemHealthService.HEALTH_LOG_ID, "THERMAL", decision.summary)
                            scriptSession.resume()
                            scriptStatusNotifier.showProtectionAlert("设备状态恢复，脚本已继续", decision.summary)
                        }
                    }
                }.onFailure { Timber.w(it, "Battery thermal broadcast handling failed") }
            }
        }
        safeRegisterReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), "battery")

        ProcessLifecycleOwner.get().lifecycle.addObserver(foregroundLease)
        // 使用者去 Play 商店或瀏覽器裝完 Shizuku 回來時，Shizuku 不會送任何事件，只能在回到前景時重查。
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = shizukuManager.refreshAccess()
        })
        registerAutoStartEventListeners()
    }

    /** 注册事件触发自启动监听（连接 WiFi / 连接蓝牙 / 开始充电）。 */
    private fun safeRegisterReceiver(receiver: BroadcastReceiver, filter: IntentFilter, label: String) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        }.onFailure { Timber.w(it, "Failed to register %s receiver", label) }
    }

    private fun registerAutoStartEventListeners() {
        val eventReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                runCatching {
                    when (intent?.action) {
                        Intent.ACTION_POWER_CONNECTED ->
                            scriptScheduler.onSystemEvent(ScheduleSystemEvent.POWER_CONNECTED)
                        BluetoothDevice.ACTION_ACL_CONNECTED ->
                            scriptScheduler.onSystemEvent(ScheduleSystemEvent.BLUETOOTH_CONNECTED)
                    }
                }.onFailure { Timber.w(it, "Auto-start event broadcast handling failed") }
            }
        }
        val eventFilter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        safeRegisterReceiver(eventReceiver, eventFilter, "auto_start_event")

        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val initiallyHasWifi = runCatching {
            val active = cm.activeNetwork
            val caps = active?.let(cm::getNetworkCapabilities)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }.getOrDefault(false)
        val skipInitialWifiCallback = AtomicBoolean(initiallyHasWifi)
        val wifiRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching {
            cm.registerNetworkCallback(
                wifiRequest,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (skipInitialWifiCallback.compareAndSet(true, false)) {
                            return
                        }
                        runCatching {
                            scriptScheduler.onSystemEvent(ScheduleSystemEvent.WIFI_CONNECTED)
                        }.onFailure { Timber.w(it, "WiFi auto-start callback failed") }
                    }
                },
            )
        }.onFailure { Timber.w(it, "Failed to register WiFi auto-start callback") }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            val cleared = TemplateByteCache.clear()
            if (cleared > 0) {
                Timber.i("onTrimMemory(%d): cleared %d cached templates", level, cleared)
            }
        } else if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val evicted = TemplateByteCache.trimToHalf()
            if (evicted > 0) {
                Timber.i("onTrimMemory(%d): trimmed %d cached templates", level, evicted)
            }
        }
    }
}
