package com.xaxaxax.moonclicker.backend

import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ChannelFailoverControllerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeProbePort(
        var preferred: WorkMode = WorkMode.SHIZUKU,
    ) : ChannelProbePort {
        val healthy = mutableMapOf(
            WorkMode.SHIZUKU to true,
            WorkMode.ROOT to false,
            WorkMode.ACCESSIBILITY to false,
        )
        val reconnectSucceeds = mutableMapOf(
            WorkMode.SHIZUKU to false,
            WorkMode.ROOT to false,
            WorkMode.ACCESSIBILITY to false,
        )
        val activatedHistory = mutableListOf<WorkMode>()

        override fun currentPreferredMode(): WorkMode = preferred

        override suspend fun isChannelHealthy(mode: WorkMode): Boolean = healthy[mode] == true

        override suspend fun reconnectChannel(mode: WorkMode): Boolean {
            val ok = reconnectSucceeds[mode] == true
            if (ok) healthy[mode] = true
            return ok
        }

        override suspend fun activateChannel(mode: WorkMode) {
            activatedHistory += mode
        }
    }

    @Test
    fun `in-place reconnect recovers preferred channel without degrading`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs"))
        val port = FakeProbePort(WorkMode.SHIZUKU).apply {
            healthy[WorkMode.SHIZUKU] = false
            reconnectSucceeds[WorkMode.SHIZUKU] = true
        }
        val controller = ChannelFailoverController(this, port, logStore = logs)

        val result = controller.probeAndRecover("binder_dead", allowFailover = true)

        assertEquals(ChannelRecoveryAction.RECONNECTED, result.action)
        assertEquals(WorkMode.SHIZUKU, result.activeMode)
        assertFalse(result.snapshot.isDegraded)
        assertEquals(1, result.snapshot.recoveryCount)
        assertEquals(0, result.snapshot.failoverCount)
        val persisted = logs.readLines(ChannelFailoverController.CHANNEL_LOG_ID)
        assertTrue(persisted.any { it.contains("原地重连成功") })
    }

    @Test
    fun `shizuku outage degrades to root then fails back automatically when shizuku recovers`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs"))
        val port = FakeProbePort(WorkMode.SHIZUKU).apply {
            healthy[WorkMode.SHIZUKU] = false
            healthy[WorkMode.ROOT] = true
            healthy[WorkMode.ACCESSIBILITY] = true
        }
        val controller = ChannelFailoverController(this, port, logStore = logs)

        val degraded = controller.probeAndRecover("binder_dead", allowFailover = true)
        assertEquals(ChannelRecoveryAction.DEGRADED_FAILOVER, degraded.action)
        assertEquals(WorkMode.SHIZUKU, degraded.previousMode)
        assertEquals(WorkMode.ROOT, degraded.activeMode)
        assertTrue(degraded.snapshot.isDegraded)
        assertEquals(1, degraded.snapshot.failoverCount)

        // Shizuku comes back online -> automatic failback
        port.healthy[WorkMode.SHIZUKU] = true
        val restored = controller.probeAndRecover("heartbeat", allowFailover = false)
        assertEquals(ChannelRecoveryAction.FAILBACK_RESTORED, restored.action)
        assertEquals(WorkMode.ROOT, restored.previousMode)
        assertEquals(WorkMode.SHIZUKU, restored.activeMode)
        assertFalse(restored.snapshot.isDegraded)
        assertEquals(1, restored.snapshot.recoveryCount)
        assertEquals(listOf(WorkMode.ROOT, WorkMode.SHIZUKU), port.activatedHistory)

        val persisted = logs.readLines(ChannelFailoverController.CHANNEL_LOG_ID)
        assertTrue(persisted.any { it.contains("自动降级切换至 ROOT") })
        assertTrue(persisted.any { it.contains("无感回切") })
    }

    @Test
    fun `falls back to accessibility when both shizuku and root are unavailable`() = runTest {
        val port = FakeProbePort(WorkMode.SHIZUKU).apply {
            healthy[WorkMode.SHIZUKU] = false
            healthy[WorkMode.ROOT] = false
            healthy[WorkMode.ACCESSIBILITY] = true
        }
        val controller = ChannelFailoverController(this, port)

        val degraded = controller.probeAndRecover("service_call_failure", allowFailover = true)
        assertEquals(ChannelRecoveryAction.DEGRADED_FAILOVER, degraded.action)
        assertEquals(WorkMode.ACCESSIBILITY, degraded.activeMode)
        assertTrue(degraded.snapshot.isDegraded)
    }

    @Test
    fun `all channels unavailable records consecutive failures and logs warning safely`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs"))
        val port = FakeProbePort(WorkMode.SHIZUKU).apply {
            healthy[WorkMode.SHIZUKU] = false
            healthy[WorkMode.ROOT] = false
            healthy[WorkMode.ACCESSIBILITY] = false
        }
        val controller = ChannelFailoverController(this, port, logStore = logs)

        val r1 = controller.probeAndRecover("heartbeat", allowFailover = false)
        assertEquals(ChannelRecoveryAction.ALL_UNAVAILABLE, r1.action)
        assertEquals(1, r1.snapshot.consecutiveFailures)

        val r2 = controller.probeAndRecover("heartbeat", allowFailover = false)
        assertEquals(ChannelRecoveryAction.ALL_UNAVAILABLE, r2.action)
        assertEquals(2, r2.snapshot.consecutiveFailures)

        val persisted = logs.readLines(ChannelFailoverController.CHANNEL_LOG_ID)
        assertTrue(persisted.any { it.contains("暂无可用降级通道") })
    }

    @Test
    fun `heartbeat starts and stops symmetrically and triggers failover after failure threshold`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val heartbeatScope = TestScope(dispatcher)
        val port = FakeProbePort(WorkMode.SHIZUKU).apply {
            healthy[WorkMode.SHIZUKU] = false
            healthy[WorkMode.ROOT] = true
        }
        val controller = ChannelFailoverController(heartbeatScope, port, failureThreshold = 2)

        controller.startHeartbeat(intervalMs = 1_000L)
        assertTrue(controller.currentSnapshot.heartbeatRunning)

        heartbeatScope.advanceTimeBy(1_050L)
        heartbeatScope.runCurrent()
        // 1st failure < threshold(2) -> still SHIZUKU
        assertEquals(WorkMode.SHIZUKU, controller.currentSnapshot.activeMode)
        assertEquals(1, controller.currentSnapshot.consecutiveFailures)

        heartbeatScope.advanceTimeBy(1_050L)
        heartbeatScope.runCurrent()
        // 2nd failure reaches threshold(2) -> degrades to ROOT
        assertEquals(WorkMode.ROOT, controller.currentSnapshot.activeMode)
        assertTrue(controller.currentSnapshot.isDegraded)

        controller.stopHeartbeat()
        assertFalse(controller.currentSnapshot.heartbeatRunning)
    }
}
