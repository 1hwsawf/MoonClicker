package com.xaxaxax.moonclicker.service

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.DisplayManagerHidden
import android.os.Build
import android.os.IBinder
import android.view.Display
import android.view.DisplayHidden
import android.view.Surface
import android.view.SurfaceControlHidden
import androidx.annotation.RequiresApi
import dev.rikka.tools.refine.Refine
import timber.log.Timber

/**
 * 鏡像引用計數與雙模式（API 34+ VD / API < 34 SurfaceControl）映射狀態表（純 JVM 可測）。
 *
 * 確保：
 * - 無論 VD 鏡像還是 Legacy SurfaceControl 鏡像，重複 acquire 都正確遞增引用計數而不重複建鏡像；
 * - 全部讀寫經同步鎖保護，避免併發 `ConcurrentModificationException`；
 * - 提供對稱 [releaseAll] 供服務退出時全量回收。
 */
class DisplayMirrorRegistry<T> {
    private val mirrorRefCounts = mutableMapOf<Int, Int>() // sourceDisplayId -> refCount
    private val mirrorDisplayMap = mutableMapOf<Int, Int>() // sourceDisplayId -> mirrorVirtualDisplayId
    private val legacyMirrorStore = mutableMapOf<Int, T>() // sourceDisplayId -> legacyToken

    sealed interface ReleaseAction<out T> {
        data object None : ReleaseAction<Nothing>
        data class Decremented(val remainingRefCount: Int) : ReleaseAction<Nothing>
        data class DestroyVirtualDisplay(val mirrorVdId: Int) : ReleaseAction<Nothing>
        data class DestroyLegacy<T>(val displayId: Int, val token: T) : ReleaseAction<T>
    }

    @Synchronized
    fun internalMirrorDisplayIds(): Set<Int> = mirrorDisplayMap.values.toSet()

    @Synchronized
    fun resolveDistributorId(displayId: Int): Int = mirrorDisplayMap[displayId] ?: displayId

    @Synchronized
    fun isDisplayMirrorActive(displayId: Int): Boolean {
        if ((mirrorRefCounts[displayId] ?: 0) <= 0) return false
        return mirrorDisplayMap.containsKey(displayId) || legacyMirrorStore.containsKey(displayId)
    }

    @Synchronized
    fun refCount(displayId: Int): Int = mirrorRefCounts[displayId] ?: 0

    /**
     * 若已有活躍鏡像（VD 或 Legacy 任一），原子遞增計數並回傳 `true`；否則回傳 `false` 由呼叫端建立。
     */
    @Synchronized
    fun tryIncrementExisting(displayId: Int): Boolean {
        val current = mirrorRefCounts[displayId] ?: 0
        if (current > 0 && (mirrorDisplayMap.containsKey(displayId) || legacyMirrorStore.containsKey(displayId))) {
            mirrorRefCounts[displayId] = current + 1
            return true
        }
        return false
    }

    @Synchronized
    fun registerVirtualMirror(sourceDisplayId: Int, mirrorVdId: Int) {
        mirrorDisplayMap[sourceDisplayId] = mirrorVdId
        mirrorRefCounts[sourceDisplayId] = 1
    }

    @Synchronized
    fun registerLegacyMirror(sourceDisplayId: Int, token: T) {
        legacyMirrorStore[sourceDisplayId] = token
        mirrorRefCounts[sourceDisplayId] = 1
    }

    @Synchronized
    fun release(displayId: Int): ReleaseAction<T> {
        val current = mirrorRefCounts[displayId] ?: 0
        if (current <= 0) return ReleaseAction.None
        val newRef = current - 1
        if (newRef > 0) {
            mirrorRefCounts[displayId] = newRef
            return ReleaseAction.Decremented(newRef)
        }
        mirrorRefCounts.remove(displayId)
        val mirrorVdId = mirrorDisplayMap.remove(displayId)
        if (mirrorVdId != null) {
            return ReleaseAction.DestroyVirtualDisplay(mirrorVdId)
        }
        val legacyToken = legacyMirrorStore.remove(displayId)
        if (legacyToken != null) {
            return ReleaseAction.DestroyLegacy(displayId, legacyToken)
        }
        return ReleaseAction.None
    }

    /** 對稱清空全部鏡像登記並回傳需銷毀的動作清單（服務銷毀時呼叫）。 */
    @Synchronized
    fun drainAll(): List<ReleaseAction<T>> {
        val actions = mutableListOf<ReleaseAction<T>>()
        mirrorDisplayMap.values.forEach { vdId ->
            actions += ReleaseAction.DestroyVirtualDisplay(vdId)
        }
        legacyMirrorStore.forEach { (displayId, token) ->
            actions += ReleaseAction.DestroyLegacy(displayId, token)
        }
        mirrorRefCounts.clear()
        mirrorDisplayMap.clear()
        legacyMirrorStore.clear()
        return actions
    }
}

/**
 * 顯示鏡像：把來源螢幕（實體或虛擬）的畫面接到一個新的消費端。兩條路徑對外是同一組
 * `acquire`/`release` API，呼叫端不需要知道走哪條：
 * - API 34+：`createVirtualDisplay(..., displayId, surface)`，產生一個新的 `Display`/`displayId`，
 *   登記進 [VirtualDisplayLifecycle] 的 vdStore（透過 [VirtualDisplayLifecycle.registerManaged]），
 *   讓 resize/destroy/wake 能統一處理。
 * - API < 34：沒有上面那個建構子重載，改用 `SurfaceControl#createDisplay` 直接把 layer stack
 *   接到來源螢幕（比照 scrcpy）。不會產生新的 `Display`/`displayId`，因此不進 vdStore，
 *   另外記在 [registry] 的 legacy 分支，key 是來源 physicalDisplayId 本身。
 */
internal class DisplayMirroring(
    private val virtualDisplayLifecycle: VirtualDisplayLifecycle,
    private val glesDistributor: GlesDistributor,
    private val displayManager: DisplayManager,
) {
    private val registry = DisplayMirrorRegistry<IBinder>()

    fun internalMirrorDisplayIds(): Set<Int> = registry.internalMirrorDisplayIds()

    /** displayId 若是某個鏡像的來源，回傳它實際的 distributor 落在哪個 id 上；否則原樣回傳。 */
    fun resolveDistributorId(displayId: Int): Int = registry.resolveDistributorId(displayId)

    @Synchronized
    fun acquireDisplayMirror(displayId: Int): Boolean {
        if (registry.tryIncrementExisting(displayId)) {
            Timber.d("acquireDisplayMirror: display $displayId refCount incremented to ${registry.refCount(displayId)}")
            return true
        }

        val ok = createMirrorInternal(displayId)
        if (ok) {
            Timber.d("acquireDisplayMirror: display $displayId mirror created, refCount=1")
        }
        return ok
    }

    @Synchronized
    fun releaseDisplayMirror(displayId: Int): Boolean {
        return when (val action = registry.release(displayId)) {
            DisplayMirrorRegistry.ReleaseAction.None -> {
                Timber.w("releaseDisplayMirror: display $displayId has refCount <= 0")
                false
            }
            is DisplayMirrorRegistry.ReleaseAction.Decremented -> {
                Timber.d("releaseDisplayMirror: display $displayId refCount decremented to ${action.remainingRefCount}")
                true
            }
            is DisplayMirrorRegistry.ReleaseAction.DestroyVirtualDisplay -> {
                virtualDisplayLifecycle.destroyVirtualDisplay(action.mirrorVdId)
                Timber.d("releaseDisplayMirror: destroyed mirror VD ${action.mirrorVdId} for display $displayId")
                true
            }
            is DisplayMirrorRegistry.ReleaseAction.DestroyLegacy -> {
                destroyLegacyMirror(action.displayId, action.token)
                Timber.d("releaseDisplayMirror: destroyed legacy (SurfaceControl) mirror for display $displayId")
                true
            }
        }
    }

    /** 對稱釋放所有活躍鏡像（服務退出時呼叫）。 */
    @Synchronized
    fun releaseAll() {
        registry.drainAll().forEach { action ->
            when (action) {
                is DisplayMirrorRegistry.ReleaseAction.DestroyVirtualDisplay -> {
                    runCatching { virtualDisplayLifecycle.destroyVirtualDisplay(action.mirrorVdId) }
                        .onFailure { Timber.w(it, "releaseAll: destroy mirror VD %d failed", action.mirrorVdId) }
                }
                is DisplayMirrorRegistry.ReleaseAction.DestroyLegacy -> {
                    destroyLegacyMirror(action.displayId, action.token)
                }
                else -> Unit
            }
        }
    }

    fun isDisplayMirrorActive(displayId: Int): Boolean = registry.isDisplayMirrorActive(displayId)

    private fun createMirrorInternal(displayId: Int): Boolean {
        val sourceDisplay = displayManager.getDisplay(displayId) ?: run {
            Timber.e("createMirrorInternal: source display $displayId not found")
            return false
        }
        // 跟 DisplayControl.getDisplaySurfaceSize 對未開鏡像的顯示器回報的尺寸一致。
        val (width, height) = sourceDisplay.logicalSize()
        if (width <= 0 || height <= 0) {
            Timber.w("createMirrorInternal: invalid source display size ${width}x${height} for display $displayId")
            return false
        }

        val nativePtr = glesDistributor.createDistributor(width, height)
        if (nativePtr == 0L) return false
        val sourceSurface = glesDistributor.getDistributorSurface(nativePtr) ?: run {
            glesDistributor.destroyDistributor(nativePtr)
            return false
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            createMirrorViaVirtualDisplay(displayId, width, height, sourceSurface, nativePtr)
        } else {
            createMirrorViaSurfaceControl(displayId, sourceDisplay, width, height, sourceSurface, nativePtr)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun createMirrorViaVirtualDisplay(
        displayId: Int,
        width: Int,
        height: Int,
        sourceSurface: Surface,
        nativePtr: Long,
    ): Boolean {
        val vd = try {
            DisplayManagerHidden.createVirtualDisplay("moonclicker-mirror-$displayId", width, height, displayId, sourceSurface)
        } catch (e: Throwable) {
            Timber.e(e, "createMirrorViaVirtualDisplay: reflection on createVirtualDisplay failed")
            null
        }
        if (vd == null) {
            glesDistributor.destroyDistributor(nativePtr)
            return false
        }

        val mirrorVdId = vd.display?.displayId ?: run {
            runCatching { vd.release() }
                .onFailure { Timber.w(it, "createMirrorViaVirtualDisplay: vd.release rollback failed") }
            glesDistributor.destroyDistributor(nativePtr)
            return false
        }

        // 這支走 AUTO_MIRROR 的舊式 reflection 建構子，沒有帶 OWN_DISPLAY_GROUP，跟主螢幕共用預設 group。
        virtualDisplayLifecycle.registerManaged(mirrorVdId, vd, surfaceWidth = width, surfaceHeight = height, ownsDisplayGroup = false)
        glesDistributor.register(mirrorVdId, nativePtr)
        registry.registerVirtualMirror(displayId, mirrorVdId)
        Timber.d("createMirrorViaVirtualDisplay: created mirror VD $mirrorVdId for source display $displayId (${width}x${height})")
        return true
    }

    /**
     * API < 34 沒有帶 displayId 的 mirror 建構子重載（見 [createMirrorInternal]），比照
     * scrcpy 改用 `SurfaceControl#createDisplay` 開一個裸顯示層，把它的 layer stack 設成
     * 跟來源螢幕相同——這樣 SurfaceFlinger 端合成的畫面就等同來源螢幕的鏡像。這條路徑不會
     * 產生新的 `Display`/`displayId`，因此不進 [VirtualDisplayLifecycle] 的 vdStore，
     * 另外記在 [registry] 的 legacy 分支。
     */
    private fun createMirrorViaSurfaceControl(
        displayId: Int,
        sourceDisplay: Display,
        width: Int,
        height: Int,
        sourceSurface: Surface,
        nativePtr: Long,
    ): Boolean {
        val token = try {
            SurfaceControlHidden.createDisplay("moonclicker-mirror-$displayId", false)
        } catch (t: Throwable) {
            Timber.e(t, "createMirrorViaSurfaceControl: createDisplay failed")
            null
        }
        if (token == null) {
            glesDistributor.destroyDistributor(nativePtr)
            return false
        }

        try {
            val layerStack = Refine.unsafeCast<DisplayHidden>(sourceDisplay).layerStack
            SurfaceControlHidden.openTransaction()
            try {
                SurfaceControlHidden.setDisplaySurface(token, sourceSurface)
                SurfaceControlHidden.setDisplayLayerStack(token, layerStack)
                val rect = Rect(0, 0, width, height)
                SurfaceControlHidden.setDisplayProjection(token, Surface.ROTATION_0, rect, rect)
            } finally {
                SurfaceControlHidden.closeTransaction()
            }
        } catch (t: Throwable) {
            Timber.e(t, "createMirrorViaSurfaceControl: transaction failed for display $displayId")
            runCatching { SurfaceControlHidden.destroyDisplay(token) }
                .onFailure { Timber.w(it, "createMirrorViaSurfaceControl: destroyDisplay rollback failed") }
            runCatching { glesDistributor.destroyDistributor(nativePtr) }
                .onFailure { Timber.w(it, "createMirrorViaSurfaceControl: destroyDistributor rollback failed") }
            return false
        }

        registry.registerLegacyMirror(displayId, token)
        glesDistributor.registerUntracked(displayId, nativePtr)
        Timber.d("createMirrorViaSurfaceControl: created mirror for source display $displayId (${width}x${height})")
        return true
    }

    private fun destroyLegacyMirror(displayId: Int, token: IBinder) {
        try {
            SurfaceControlHidden.destroyDisplay(token)
        } catch (t: Throwable) {
            Timber.e(t, "destroyLegacyMirror: destroyDisplay failed for display $displayId")
        }
        glesDistributor.unregister(displayId)?.let { ptr -> glesDistributor.destroyDistributor(ptr) }
    }
}
