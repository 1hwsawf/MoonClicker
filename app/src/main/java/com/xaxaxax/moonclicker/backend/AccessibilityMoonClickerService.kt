package com.xaxaxax.moonclicker.backend

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.MoonClickerAppTask
import com.xaxaxax.moonclicker.MoonClickerDisplayInfo
import timber.log.Timber

/**
 * 以無障礙服務（[MoonClickerAccessibilityService]）實作 [IMoonClickerService]，
 * 讓現有 Lua 引擎、圖色辨識、MCP Server、浮動截圖在免 Root 免 Shizuku 情況下直接驅動本機螢幕（display 0）。
 */
class AccessibilityMoonClickerService(
    private val context: Context,
) : IMoonClickerService.Stub() {

    private val displayManager: DisplayManager? =
        runCatching { context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager }
            .onFailure { Timber.w(it, "AccessibilityMoonClickerService failed to acquire DisplayManager") }
            .getOrNull()
    private val framePump = LocalDisplayFramePump(
        intervalMs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) 250L else 1050L,
        captureFrame = { MoonClickerAccessibilityService.instance?.captureScreenBitmap() },
    )

    private fun physicalDisplay(): Display? =
        runCatching { displayManager?.getDisplay(Display.DEFAULT_DISPLAY) }
            .onFailure { Timber.w(it, "AccessibilityMoonClickerService getDisplay(0) failed") }
            .getOrNull()

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val display = physicalDisplay() ?: return Triple(1080, 1920, 420)
        val size = Point()
        val metrics = DisplayMetrics()
        runCatching {
            @Suppress("DEPRECATION")
            display.getRealSize(size)
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        }.onFailure { Timber.w(it, "AccessibilityMoonClickerService readDisplayMetrics failed") }
        val w = if (size.x > 0) size.x else 1080
        val h = if (size.y > 0) size.y else 1920
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else 420
        return Triple(w, h, dpi)
    }

    override fun setOverlayAllowed(packageName: String?): Boolean = false
    override fun grantRuntimePermission(packageName: String?, permissionName: String?): Boolean = false

    override fun createVirtualDisplay(name: String?, width: Int, height: Int, densityDpi: Int, flags: Int): Int = -1
    override fun ensureVirtualDeviceAssociation(): Boolean = false
    override fun removeVirtualDeviceAssociations() {}

    override fun attachDisplaySink(displayId: Int, surface: Surface, token: IBinder): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        if (MoonClickerAccessibilityService.instance == null) return false
        return framePump.attach(surface, token)
    }

    override fun detachDisplaySink(token: IBinder): Boolean = framePump.detach(token)

    override fun destroyVirtualDisplay(displayId: Int): Boolean = false
    override fun getVirtualDisplays(): IntArray = IntArray(0)

    override fun acquireDisplayMirror(displayId: Int): Boolean =
        displayId == Display.DEFAULT_DISPLAY &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            MoonClickerAccessibilityService.instance != null

    override fun releaseDisplayMirror(displayId: Int): Boolean = displayId == Display.DEFAULT_DISPLAY

    override fun isDisplayMirrorActive(displayId: Int): Boolean =
        displayId == Display.DEFAULT_DISPLAY &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            MoonClickerAccessibilityService.instance != null

    override fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, densityDpi: Int): Boolean = false
    override fun sleepVirtualDisplay(displayId: Int): Boolean = false
    override fun setDisplayKeyboardEnabled(displayId: Int, enabled: Boolean): Boolean = false
    override fun setVirtualDisplayFrameRate(displayId: Int, fps: Float): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY) return false
        framePump.setTargetFps(fps)
        return true
    }
    override fun getVirtualDisplayFrameRate(displayId: Int): Float =
        if (displayId == Display.DEFAULT_DISPLAY) framePump.currentTargetFps() else 0f
    override fun setDisplayRotation(displayId: Int, rotation: Int): Boolean = false

    override fun launchInDisplay(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty() || packageName.any { it.code < 0x20 }) return false
        return runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (excludeFromRecents) intent.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            context.startActivity(intent)
            true
        }.onFailure { Timber.w(it, "Accessibility launchInDisplay($packageName) failed") }.getOrDefault(false)
    }

    override fun getLauncherApps(): MutableList<String> = queryLauncherApps()
    override fun refreshLauncherApps(): MutableList<String> = queryLauncherApps()

    private fun queryLauncherApps(): MutableList<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val flags = PackageManager.MATCH_ALL
        return runCatching {
            context.packageManager.queryIntentActivities(intent, flags)
                .mapNotNull { it.activityInfo?.packageName }
                .distinct()
                .sorted()
                .toMutableList()
        }.onFailure { Timber.w(it, "Accessibility queryLauncherApps failed") }
            .getOrDefault(mutableListOf())
    }

    override fun getAppTasks(): Array<MoonClickerAppTask> {
        val pkg = runCatching {
            MoonClickerAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
        }.onFailure { Timber.w(it, "Accessibility getAppTasks failed to read rootInActiveWindow") }
            .getOrNull()
            ?: return emptyArray()
        return arrayOf(MoonClickerAppTask().apply {
            packageName = pkg
            displayId = Display.DEFAULT_DISPLAY
        })
    }

    override fun setAppMuted(packageName: String?, muted: Boolean): Boolean = false

    override fun getViewTree(displayId: Int): String {
        if (displayId != Display.DEFAULT_DISPLAY) return "[]"
        val svc = MoonClickerAccessibilityService.instance
            ?: throw IllegalStateException("Accessibility service is not enabled")
        return svc.dumpViewTreeJson()
    }

    override fun multiTouchSwipe(pointerId: Int, displayId: Int, points: IntArray?, duration: Long, keep: Boolean) {
        if (displayId != Display.DEFAULT_DISPLAY || points == null || points.size < 2) return
        MoonClickerAccessibilityService.instance?.performGesturePath(points, duration)
    }

    override fun injectMotionEvent(event: MotionEvent?, displayId: Int): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY || event == null) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val rawX = event.x
            val rawY = event.y
            if (!rawX.isFinite() || !rawY.isFinite()) return false
            val x = rawX.toInt()
            val y = rawY.toInt()
            return MoonClickerAccessibilityService.instance?.performGesturePath(intArrayOf(x, y, x, y), 50L) ?: false
        }
        return true
    }

    override fun injectKeyEvent(event: KeyEvent?, displayId: Int): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY || event == null) return false
        if (event.action != KeyEvent.ACTION_DOWN) return true
        return MoonClickerAccessibilityService.instance?.performKeyAction(event.keyCode) ?: false
    }

    override fun getDisplaySize(displayId: Int): IntArray {
        if (displayId != Display.DEFAULT_DISPLAY) return intArrayOf(0, 0)
        val (w, h, _) = readDisplayMetrics()
        return intArrayOf(w, h)
    }

    override fun getDisplaySurfaceSize(displayId: Int): IntArray = getDisplaySize(displayId)

    override fun getDisplayInfo(displayId: Int): MoonClickerDisplayInfo? {
        if (displayId != Display.DEFAULT_DISPLAY) return null
        val (w, h, dpi) = readDisplayMetrics()
        return MoonClickerDisplayInfo().apply {
            this.displayId = Display.DEFAULT_DISPLAY
            this.name = "Physical Display (Accessibility)"
            this.width = w
            this.height = h
            this.densityDpi = dpi
            this.isPhysical = true
            this.isMirrorActive = isDisplayMirrorActive(Display.DEFAULT_DISPLAY)
            this.isManaged = false
            this.canSleep = false
            this.surfaceWidth = w
            this.surfaceHeight = h
        }
    }

    override fun getDisplayInfos(): Array<MoonClickerDisplayInfo> =
        listOfNotNull(getDisplayInfo(Display.DEFAULT_DISPLAY)).toTypedArray()

    override fun debug(input: String?): String = "accessibility-mode"

    override fun destroy() {
        framePump.shutdown()
    }
}
