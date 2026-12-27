package com.xaxaxax.moonclicker.shizuku

import androidx.lifecycle.LifecycleOwner
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.notification.ScriptNotificationReceiver
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.ui.displaydetail.FullscreenDisplayViewModel
import com.xaxaxax.moonclicker.vision.DisplayCoordinateGeometry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayLeaseTouchReceiverGeometryHardeningTest {

    @Test
    fun userServiceForegroundLeaseIsIdempotentAndSafeAgainstUnbalancedLifecycleEvents() {
        val leases = UserServiceLeases()
        val fg = UserServiceForegroundLease(leases)
        val owner = mockk<LifecycleOwner>(relaxed = true)

        // 1. 未 onStart 先 onStop 不抛异常，也不使租约计数变负
        fg.onStop(owner)
        assertFalse(fg.isHeld)
        assertEquals(0, leases.count.value)

        // 2. 连续两次 onStart 只获取 1 份租约（幂等防泄漏）
        fg.onStart(owner)
        fg.onStart(owner)
        assertTrue(fg.isHeld)
        assertEquals(1, leases.count.value)

        // 3. 一次 onStop 即完全释放租约，重复 onStop 安全无副作用
        fg.onStop(owner)
        assertFalse(fg.isHeld)
        assertEquals(0, leases.count.value)
        fg.onStop(owner)
        assertEquals(0, leases.count.value)
    }

    @Test
    fun displayRepositoryRejectsNegativeDisplayIdAndIsolatesBinderFailures() {
        val svc = mockk<IMoonClickerService>()
        every { svc.displayInfos } throws RuntimeException("binder dead")
        assertTrue(svc.displayInfoList().isEmpty())

        // 负数 displayId 不触发 AIDL 调用
        assertFalse(svc.toggleDisplayMirror(-1, true))
        verify(exactly = 0) { svc.acquireDisplayMirror(any()) }

        // 正常 displayId 抛异常安全回退 false
        every { svc.acquireDisplayMirror(2) } throws IllegalStateException("surface error")
        assertFalse(svc.toggleDisplayMirror(2, true))
    }

    @Test
    fun scriptNotificationReceiverSanitizesIdsAndIsolatesHandlerExceptions() {
        val stopped = mutableListOf<String>()
        val paused = mutableListOf<String?>()
        val resumed = mutableListOf<String?>()
        var stopAllCount = 0

        // 1. ACTION_STOP 拒绝空白与含控制字符的 scriptId
        assertFalse(
            ScriptNotificationReceiver.dispatchNotificationAction(
                action = ScriptNotificationReceiver.ACTION_STOP,
                rawScriptId = "   ",
                onStop = { stopped += it },
                onPause = { paused += it },
                onResume = { resumed += it },
                onStopAll = { stopAllCount++ },
            ),
        )
        assertFalse(
            ScriptNotificationReceiver.dispatchNotificationAction(
                action = ScriptNotificationReceiver.ACTION_STOP,
                rawScriptId = "bad\nid",
                onStop = { stopped += it },
                onPause = { paused += it },
                onResume = { resumed += it },
                onStopAll = { stopAllCount++ },
            ),
        )
        assertTrue(stopped.isEmpty())

        // 2. ACTION_PAUSE 空白 scriptId 归一化为 null（暂停全部）
        assertTrue(
            ScriptNotificationReceiver.dispatchNotificationAction(
                action = ScriptNotificationReceiver.ACTION_PAUSE,
                rawScriptId = "  ",
                onStop = { stopped += it },
                onPause = { paused += it },
                onResume = { resumed += it },
                onStopAll = { stopAllCount++ },
            ),
        )
        assertEquals(listOf<String?>(null), paused)

        // 3. 处理器异常被隔离不导致广播主线程崩溃
        assertFalse(
            ScriptNotificationReceiver.dispatchNotificationAction(
                action = ScriptNotificationReceiver.ACTION_STOP_ALL,
                rawScriptId = null,
                onStop = { stopped += it },
                onPause = { paused += it },
                onResume = { resumed += it },
                onStopAll = { throw IllegalStateException("session error") },
            ),
        )
        assertEquals(0, stopAllCount)
    }

    @Test
    fun displayCoordinateGeometryPreventsRoiIntOverflowAndRejectsNonFiniteScreenshotCoords() {
        // 1. x + w 整数溢出（Int.MAX_VALUE）不得绕过越界校验或导致裁剪异常
        val overflowRoi = TemplateRoi(x = 100, y = 100, w = Int.MAX_VALUE, h = 50)
        val validation = DisplayCoordinateGeometry.validateRoiForDisplay(overflowRoi, 1080, 1920)
        assertFalse(validation.valid)
        assertTrue(validation.outOfBounds)
        assertNotNull(validation.clippedRoi)
        assertEquals(TemplateRoi(100, 100, 980, 50), validation.clippedRoi)

        // 完全在画布外的超大坐标裁剪返回 null
        assertNull(DisplayCoordinateGeometry.clampRoi(TemplateRoi(2000, 100, Int.MAX_VALUE, 50), 1080, 1920))

        // 2. mapScreenshotPointToLogical 拒绝 NaN / Infinity
        var nanRejected = false
        try {
            DisplayCoordinateGeometry.mapScreenshotPointToLogical(Double.NaN, 10.0, 540, 960, 1080, 1920)
        } catch (_: IllegalArgumentException) {
            nanRejected = true
        }
        assertTrue(nanRejected)

        // 3. FullscreenDisplayViewModel.parseAppEntries 过滤空白包名并保留标签内 |
        val apps = FullscreenDisplayViewModel.parseAppEntries(
            listOf(
                "   |Ignored",
                "com.b.app|B | Pro",
                "com.a.app|",
                "com.c.app|Alpha",
            ),
        )
        assertEquals(3, apps.size)
        assertEquals("Alpha", apps[0].label)
        assertEquals("B | Pro", apps[1].label)
        assertEquals("com.a.app", apps[2].label)
    }
}
