package com.xaxaxax.moonclicker.service

import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import timber.log.Timber

/**
 * 每個 displayId 背後的原生 GLES distributor：建立、附加/移除消費者 surface、追蹤 rotation、
 * 空閒低功耗休眠（M1-10）與銷毀。native 呼叫本體因為 JNI 是 name-based 綁定（`Java_..._MoonClickerService_nativeXxx`），
 * 只能留在 [com.xaxaxax.moonclicker.MoonClickerService] 上，這裡用函式參考接進來。
 *
 * `register`/`registerUntracked` 對應兩種呼叫端：[VirtualDisplayLifecycle] 建立的
 * `VirtualDisplay` 有自己的 `Display.rotation` 可以追蹤；[DisplayMirroring] 的 legacy
 * SurfaceControl 鏡像不是一個 `VirtualDisplay`，沒有 rotation 可追。
 */
internal class GlesDistributor(
    private val displayManager: DisplayManager,
    private val create: (Int, Int) -> Long,
    private val getSurface: (Long) -> Surface?,
    private val addSurface: (Long, Surface) -> Int,
    private val removeSurface: (Long, Int) -> Unit,
    private val setRotation: (Long, Int) -> Unit,
    private val destroyNative: (Long) -> Unit,
    idleGraceMs: Long = GlesIdleSleepController.DEFAULT_IDLE_GRACE_MS,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val distributorStore = mutableMapOf<Int, Long>() // displayId -> nativePtr
    private val rotationListeners = mutableMapOf<Int, DisplayManager.DisplayListener>()
    private val pendingRotations = mutableMapOf<Int, Int>()

    /** 無活躍消費者超時進入低功耗休眠回調（由 [VirtualDisplayLifecycle] 接入降幀）。 */
    var onEnterIdleSleep: (displayId: Int) -> Unit = {}

    /** 息屏掛機/靜止畫面節流回調。 */
    var onEnterAfkLowPower: (displayId: Int) -> Unit = {}

    /** 從低功耗休眠或節流態喚醒回調（立即恢復目標幀率）。 */
    var onWakeFromIdle: (displayId: Int) -> Unit = {}

    private val idleSleepController = GlesIdleSleepController(
        idleGraceMs = idleGraceMs,
        scheduleDelayed = { delayMs, task ->
            mainHandler.postDelayed(task, delayMs)
            val cancel: () -> Unit = { mainHandler.removeCallbacks(task) }
            cancel
        },
        onEnterIdleSleep = { displayId ->
            Timber.d("GlesDistributor: display=%d entering idle low-power sleep", displayId)
            onEnterIdleSleep(displayId)
        },
        onEnterAfkLowPower = { displayId ->
            Timber.d("GlesDistributor: display=%d entering AFK low-power throttle", displayId)
            onEnterAfkLowPower(displayId)
        },
        onWakeFromIdle = { displayId ->
            Timber.d("GlesDistributor: display=%d waking from idle sleep", displayId)
            flushPendingRotation(displayId)
            onWakeFromIdle(displayId)
        },
    )

    fun createDistributor(width: Int, height: Int): Long = create(width, height)

    fun getDistributorSurface(nativePtr: Long): Surface? = getSurface(nativePtr)

    fun destroyDistributor(nativePtr: Long) = destroyNative(nativePtr)

    /** 登記一個帶 rotation 追蹤的 distributor（來源是某個 [VirtualDisplayLifecycle] 管的 VD）。 */
    fun register(displayId: Int, nativePtr: Long) {
        distributorStore[displayId] = nativePtr
        idleSleepController.onDisplayRegistered(displayId)
        startRotationTracking(displayId, nativePtr)
    }

    /** 登記一個沒有 rotation 可追的 distributor（legacy SurfaceControl 鏡像）。 */
    fun registerUntracked(displayId: Int, nativePtr: Long) {
        distributorStore[displayId] = nativePtr
        idleSleepController.onDisplayRegistered(displayId)
    }

    /**
     * distributor 被移除登記時呼叫，帶它的 displayId——掛在上面的 surface 會跟著它一起消失。
     * 所有讓 distributor 消失的路徑（resize、destroy、legacy 鏡像）都經過 [unregister]。
     */
    var onUnregister: (displayId: Int) -> Unit = {}

    /** 移除登記，回傳被移除的 nativePtr（呼叫端負責 `destroyDistributor`）。 */
    fun unregister(displayId: Int): Long? {
        stopRotationTracking(displayId)
        pendingRotations.remove(displayId)
        idleSleepController.onDisplayUnregistered(displayId)
        val ptr = distributorStore.remove(displayId) ?: return null
        onUnregister(displayId)
        return ptr
    }

    fun ptrFor(displayId: Int): Long? = distributorStore[displayId]

    fun attachSurface(displayId: Int, surface: Surface): Int {
        val ptr = ptrFor(displayId) ?: return -1
        val handle = addSurface(ptr, surface)
        if (handle >= 0) {
            idleSleepController.onConsumerAttached(displayId, handle)
        }
        return handle
    }

    fun detachSurface(displayId: Int, handle: Int) {
        val ptr = ptrFor(displayId) ?: return
        removeSurface(ptr, handle)
        idleSleepController.onConsumerDetached(displayId, handle)
    }

    fun setAfkLowPower(displayId: Int, enabled: Boolean): Boolean =
        idleSleepController.setAfkLowPower(displayId, enabled)

    fun powerState(displayId: Int): GlesPowerState? = idleSleepController.stateOf(displayId)

    fun activeConsumerCount(displayId: Int): Int = idleSleepController.activeConsumerCount(displayId)

    fun powerMetrics(displayId: Int): GlesPowerMetrics? = idleSleepController.metricsOf(displayId)

    fun allPowerMetrics(): List<GlesPowerMetrics> = idleSleepController.allMetrics()

    private fun flushPendingRotation(displayId: Int) {
        val rotation = pendingRotations.remove(displayId) ?: return
        val ptr = ptrFor(displayId) ?: return
        setRotation(ptr, rotation)
    }

    private fun startRotationTracking(displayId: Int, nativePtr: Long) {
        setRotation(nativePtr, displayManager.getDisplay(displayId)?.rotation ?: 0)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(id: Int) = Unit
            override fun onDisplayRemoved(id: Int) = Unit
            override fun onDisplayChanged(id: Int) {
                if (id != displayId) return
                val rot = displayManager.getDisplay(displayId)?.rotation ?: 0
                if (idleSleepController.isSleeping(displayId)) {
                    pendingRotations[displayId] = rot
                } else {
                    pendingRotations.remove(displayId)
                    setRotation(nativePtr, rot)
                }
            }
        }
        displayManager.registerDisplayListener(listener, mainHandler)
        rotationListeners[displayId] = listener
    }

    private fun stopRotationTracking(displayId: Int) {
        val listener = rotationListeners.remove(displayId) ?: return
        displayManager.unregisterDisplayListener(listener)
    }
}
