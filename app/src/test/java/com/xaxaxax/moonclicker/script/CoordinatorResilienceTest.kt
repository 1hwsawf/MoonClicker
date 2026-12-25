package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.overlay.OverlayMirrorCoordinator
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-B25 端到端契约测试：覆盖 `ScheduleConflictCoordinator` 通知/环境/端口异常容错与重试闭环，
 * 以及 `OverlayMirrorCoordinator` 回调对称注销（身份校验）与残留全屏状态应急重置。
 */
class CoordinatorResilienceTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun scheduleCoordinatorIsolatesNotifierAndPortExceptionsAndSchedulesRetry() = runBlocking {
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs"))
        var startCalls = 0
        val port = object : ScheduleExecutionPort {
            override fun isRunning(scriptId: String): Boolean = false
            override suspend fun start(scriptId: String): ScriptStartOutcome {
                startCalls++
                if (startCalls == 1) throw IllegalStateException("transient binder crash")
                return ScriptStartOutcome.Started
            }
            override suspend fun stopAndAwait(scriptId: String) = Unit
        }
        val throwingNotifier = ScheduleResultNotifier { _, _, _, _ ->
            throw SecurityException("POST_NOTIFICATIONS denied")
        }
        val coordinator = ScheduleConflictCoordinator(
            port = port,
            logStore = logStore,
            resultNotifier = throwingNotifier,
        )
        val schedule = ScriptSchedule(
            scriptId = "demo",
            enabled = true,
            maxDurationMinutes = 10,
            maxRetryCount = 2,
            retryDelaySeconds = 30,
            notifyOnResult = true,
        )

        // 首次启动 port.start 抛异常时应走失败重试路径而非崩溃
        val first = coordinator.dispatchScheduledStart(schedule, nowMs = 1_000L)
        assertEquals(ScheduleDispatchStatus.FAILED, first.status)
        assertEquals(1, first.pendingRetryCount)
        assertEquals(31_000L, first.nextRetryAtMs)

        // 重试成功且通知回调抛 SecurityException 时，仍必须返回 STARTED 与正确的 autoStopAtMs
        val second = coordinator.processFailureRetry(schedule.copy(pendingRetryCount = 1), nowMs = 31_000L)
        assertEquals(ScheduleDispatchStatus.STARTED, second.status)
        assertEquals(31_000L + 10 * 60_000L, second.autoStopAtMs)
        val logs = logStore.readLines("demo", limit = 50).joinToString("\n")
        assertTrue(logs.contains("发送定时任务结果通知失败"))
    }

    @Test
    fun scheduleCoordinatorFailsClosedWhenEnvironmentProviderThrows() = runBlocking {
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs2"))
        var startCalled = false
        val port = object : ScheduleExecutionPort {
            override fun isRunning(scriptId: String): Boolean = false
            override suspend fun start(scriptId: String): ScriptStartOutcome {
                startCalled = true
                return ScriptStartOutcome.Started
            }
            override suspend fun stopAndAwait(scriptId: String) = Unit
        }
        val coordinator = ScheduleConflictCoordinator(
            port = port,
            logStore = logStore,
            environmentProvider = ScheduleEnvironmentProvider {
                throw SecurityException("network state restricted")
            },
        )
        val schedule = ScriptSchedule(
            scriptId = "wifi_only",
            enabled = true,
            requireWifi = true,
        )

        val result = coordinator.dispatchScheduledStart(schedule, nowMs = 5_000L)
        assertEquals(ScheduleDispatchStatus.SKIPPED_CONDITION_UNMET, result.status)
        assertFalse(startCalled)
    }

    @Test
    fun overlayCoordinatorSupportsIdentityCheckedUnregisterAndFullscreenReset() {
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("overlay_logs"))
        val coordinator = OverlayMirrorCoordinator(logStore = logStore, clockMs = { 10_000L })

        val dismissed = mutableListOf<String>()
        val cb1: (String) -> Unit = { dismissed += "cb1:$it" }
        val cb2: (String) -> Unit = { dismissed += "cb2:$it" }

        coordinator.registerScreenOffDismisser(cb1)
        coordinator.registerScreenOffDismisser(cb2)
        // 旧回调 cb1 注销不得误清当前生效的 cb2
        assertFalse(coordinator.unregisterScreenOffDismisser(cb1))
        coordinator.forceClearBlackOverlay("check")
        assertEquals(listOf("cb2:check"), dismissed)

        assertTrue(coordinator.unregisterScreenOffDismisser(cb2))
        assertFalse(coordinator.unregisterScreenOffDismisser(cb2))

        // 进入全屏后若模拟 Activity 被强杀未调用 exit，forceResetFullscreenState 应解除阻塞
        coordinator.onFloatingServiceStateChanged(running = true, expanded = false)
        coordinator.onFullscreenMirrorEntered(displayId = 7)
        assertFalse(coordinator.requestScreenOffAfkStart("blocked"))
        assertTrue(coordinator.state.value.floatingHiddenForFullscreen)

        val reset = coordinator.forceResetFullscreenState("activity_killed")
        assertNull(reset.fullscreenDisplayId)
        assertFalse(reset.floatingHiddenForFullscreen)
        assertTrue(coordinator.requestScreenOffAfkStart("after_reset"))
    }
}
