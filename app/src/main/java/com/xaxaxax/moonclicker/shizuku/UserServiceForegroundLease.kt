package com.xaxaxax.moonclicker.shizuku

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * App 在前景時持有一個租約：使用者在 App 內操作時服務已經在跑，第一個動作不必等 bind，
 * 頁面切換也不會觸發停止。已授權時由 [ShizukuManager] 看到租約後啟動服務。
 *
 * 掛在 `ProcessLifecycleOwner` 上：它的 ON_START/ON_STOP 是「任何一個 Activity 可見」的開關，
 * 不會因為 Activity 之間切換（例如進出全螢幕）而抖動。
 * 以 [AtomicBoolean] 保證 `onStart`/`onStop` 嚴格冪等對稱，避免重複獲取洩漏租約或未獲取即釋放崩潰。
 */
class UserServiceForegroundLease(private val leases: UserServiceLeases) : DefaultLifecycleObserver {
    private val held = AtomicBoolean(false)

    val isHeld: Boolean
        get() = held.get()

    override fun onStart(owner: LifecycleOwner) {
        if (held.compareAndSet(false, true)) {
            runCatching { leases.acquire() }.onFailure {
                held.set(false)
                Timber.w(it, "UserServiceForegroundLease failed to acquire lease")
            }
        }
    }

    override fun onStop(owner: LifecycleOwner) {
        if (held.compareAndSet(true, false)) {
            if (!leases.tryRelease()) {
                Timber.w("UserServiceForegroundLease release skipped because lease count was already 0")
            }
        }
    }
}
