package com.xaxaxax.moonclicker

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.script.ScriptScheduler
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.UserServiceAutoStopper
import com.xaxaxax.moonclicker.shizuku.UserServiceForegroundLease
import dagger.hilt.android.HiltAndroidApp
import timber.log.Timber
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

    override fun onCreate() {
        instance = this
        super.onCreate()
        CrashLogManager.installGlobalHandler(this, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())
        MoonClickerAccessibilityService.onVolumeDownStop = {
            if (scriptSession.isAnyRunning.value) {
                scriptSession.stopAll()
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this, "音量减快捷键：已停止脚本", Toast.LENGTH_SHORT).show()
                }
                true
            } else {
                false
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(foregroundLease)
        // 使用者去 Play 商店或瀏覽器裝完 Shizuku 回來時，Shizuku 不會送任何事件，只能在回到前景時重查。
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = shizukuManager.refreshAccess()
        })
    }
}
