package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OverlayMirrorCoordinatorTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `entering fullscreen mirror dismisses active black overlay and temporarily hides floating window`() {
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("overlay_logs_1"))
        val coordinator = OverlayMirrorCoordinator(logStore)
        val dismissReasons = mutableListOf<String>()
        coordinator.registerScreenOffDismisser { dismissReasons += it }

        coordinator.onFloatingServiceStateChanged(running = true, expanded = true)
        assertTrue(coordinator.requestScreenOffAfkStart("user_toggle"))
        assertTrue(coordinator.state.value.screenOffAfkActive)
        assertFalse(coordinator.state.value.floatingExpanded)

        // 进入全屏镜像：自动撤销黑屏遮罩并隐藏悬浮窗
        coordinator.onFullscreenMirrorEntered(displayId = 7)
        val duringMirror = coordinator.state.value
        assertEquals(7, duringMirror.fullscreenDisplayId)
        assertFalse(duringMirror.screenOffAfkActive)
        assertTrue(duringMirror.floatingHiddenForFullscreen)
        assertEquals(listOf("fullscreen_mirror_entered"), dismissReasons)

        // 退出全屏镜像：恢复悬浮窗可见性且不误开启黑屏
        coordinator.onFullscreenMirrorExited(displayId = 7)
        val afterMirror = coordinator.state.value
        assertNull(afterMirror.fullscreenDisplayId)
        assertFalse(afterMirror.floatingHiddenForFullscreen)
        assertFalse(afterMirror.screenOffAfkActive)

        val logs = logStore.readLines(OverlayMirrorCoordinator.OVERLAY_LOG_ID)
        assertTrue(logs.any { it.contains("FULLSCREEN_ENTER") })
        assertTrue(logs.any { it.contains("FULLSCREEN_EXIT") })
    }

    @Test
    fun `requesting screen-off black overlay while fullscreen mirror is active is blocked`() {
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("overlay_logs_2"))
        val coordinator = OverlayMirrorCoordinator(logStore)

        coordinator.onFullscreenMirrorEntered(displayId = 3)
        val allowed = coordinator.requestScreenOffAfkStart("settings_button")

        assertFalse(allowed)
        assertFalse(coordinator.state.value.screenOffAfkActive)
        assertEquals("afk_blocked_by_fullscreen", coordinator.state.value.lastTransitionReason)
        assertTrue(logStore.readLines(OverlayMirrorCoordinator.OVERLAY_LOG_ID).any { it.contains("AFK_BLOCKED") })
    }

    @Test
    fun `pausing or stopping script from floating control automatically dismisses black overlay`() {
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("overlay_logs_3"))
        val coordinator = OverlayMirrorCoordinator(logStore)
        val dismissReasons = mutableListOf<String>()
        coordinator.registerScreenOffDismisser { dismissReasons += it }

        coordinator.onFloatingServiceStateChanged(running = true, expanded = false)
        assertTrue(coordinator.requestScreenOffAfkStart("user"))
        coordinator.onScriptPausedOrStopped("floating_pause")

        assertFalse(coordinator.state.value.screenOffAfkActive)
        assertEquals(listOf("script_floating_pause"), dismissReasons)
        assertTrue(logStore.readLines(OverlayMirrorCoordinator.OVERLAY_LOG_ID).any { it.contains("SCRIPT_SYNC") })
    }

    @Test
    fun `stopping floating service or expanding panel dismisses black overlay to prevent stuck mask`() {
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("overlay_logs_4"))
        val coordinator = OverlayMirrorCoordinator(logStore)
        val dismissReasons = mutableListOf<String>()
        coordinator.registerScreenOffDismisser { dismissReasons += it }

        coordinator.onFloatingServiceStateChanged(running = true, expanded = false)
        assertTrue(coordinator.requestScreenOffAfkStart("user"))
        coordinator.onFloatingServiceStateChanged(running = true, expanded = true)
        assertFalse(coordinator.state.value.screenOffAfkActive)
        assertEquals(listOf("floating_panel_expanded"), dismissReasons)

        assertTrue(coordinator.requestScreenOffAfkStart("user_2"))
        coordinator.onFloatingServiceStateChanged(running = false, expanded = false)
        assertFalse(coordinator.state.value.screenOffAfkActive)
        assertEquals(listOf("floating_panel_expanded", "floating_service_stopped"), dismissReasons)
    }

    @Test
    fun `stale fullscreen exit does not clobber newer display and forceClear always invokes dismisser`() {
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("overlay_logs_5"))
        val coordinator = OverlayMirrorCoordinator(logStore)
        val dismissReasons = mutableListOf<String>()
        coordinator.registerScreenOffDismisser { dismissReasons += it }

        coordinator.onFullscreenMirrorEntered(displayId = 10)
        coordinator.onFullscreenMirrorEntered(displayId = 11)
        // 旧 Activity (display 10) 延迟触发 onPause/onDispose，不应覆盖 display 11
        coordinator.onFullscreenMirrorExited(displayId = 10)
        assertEquals(11, coordinator.state.value.fullscreenDisplayId)

        val cleared = coordinator.forceClearBlackOverlay("emergency_test")
        assertFalse(cleared.screenOffAfkActive)
        assertEquals(listOf("emergency_test"), dismissReasons)
        assertTrue(logStore.readLines(OverlayMirrorCoordinator.OVERLAY_LOG_ID).any { it.contains("FORCE_CLEAR") })
    }
}
