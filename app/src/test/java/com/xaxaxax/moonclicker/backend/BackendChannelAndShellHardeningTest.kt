package com.xaxaxax.moonclicker.backend

import com.xaxaxax.moonclicker.script.PersistentLogStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class BackendChannelAndShellHardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun persistentShellCapsOutputDrainsPipeCleanlyRejectsNulAndSupportsRespawnAfterClose() {
        val shell = PersistentShellSession(
            shellCommand = listOf("/bin/sh"),
            maxOutputChars = 128,
        )
        try {
            // 1. 含 NUL 字符的命令直接拒绝
            val (badCode, badMsg) = shell.exec("echo hi\u0000bad", timeoutMs = 2_000L)
            assertEquals(-1, badCode)
            assertTrue(badMsg.contains("NUL"))

            // 2. 获取初始 PID
            val (c0, pid0) = shell.exec("echo $$", timeoutMs = 3_000L)
            assertEquals(0, c0)

            // 3. 大输出触发截断上限，但必须排空管道直至哨兵帧，不污染后续命令
            val (cFlood, floodOut) = shell.exec(
                "i=0; while [ \$i -lt 40 ]; do echo 0123456789abcdef; i=\$((i+1)); done",
                timeoutMs = 3_000L,
            )
            assertEquals(0, cFlood)
            assertTrue("expected truncation marker in: $floodOut", floodOut.contains("[output truncated]"))
            assertTrue("output should stay bounded", floodOut.length < 220)

            // 4. 下一条命令仍复用同一常驻进程且无残留管道输出
            val (cNext, nextOut) = shell.exec("printf 'CLEAN:%s' \"$$\"", timeoutMs = 3_000L)
            assertEquals(0, cNext)
            assertEquals("CLEAN:${pid0.trim()}", nextOut)

            // 5. close() 后再调用 exec() 可平滑重建（兼容 RootMoonClickerService 单例契约）
            shell.close()
            assertFalse(shell.isAlive())
            val (cRespawn, okOut) = shell.exec("echo OK", timeoutMs = 3_000L)
            assertEquals(0, cRespawn)
            assertEquals("OK", okOut.trim())
        } finally {
            shell.close()
        }
    }

    @Test
    fun failoverSkipsCandidateWhoseActivationThrowsAndFailbackPreservesDegradedStateOnActivationError() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("channel_logs"))
        val healthy = mutableMapOf(
            WorkMode.SHIZUKU to false,
            WorkMode.ROOT to true,
            WorkMode.ACCESSIBILITY to true,
        )
        val failActivate = mutableSetOf(WorkMode.ROOT)
        val activated = mutableListOf<WorkMode>()

        val port = object : ChannelProbePort {
            override fun currentPreferredMode(): WorkMode = WorkMode.SHIZUKU
            override suspend fun isChannelHealthy(mode: WorkMode): Boolean = healthy[mode] == true
            override suspend fun reconnectChannel(mode: WorkMode): Boolean = false
            override suspend fun activateChannel(mode: WorkMode) {
                if (mode in failActivate) throw IllegalStateException("activate ${mode.name} denied")
                activated += mode
            }
        }

        val controller = ChannelFailoverController(this, port, logStore = logs)

        // ROOT 激活失败时应跳过并自动降级至 ACCESSIBILITY，而不是错误上报 ROOT 已激活
        val failover = controller.probeAndRecover("binder_dead", allowFailover = true)
        assertEquals(ChannelRecoveryAction.DEGRADED_FAILOVER, failover.action)
        assertEquals(WorkMode.ACCESSIBILITY, failover.activeMode)
        assertTrue(failover.snapshot.isDegraded)
        assertEquals(listOf(WorkMode.ACCESSIBILITY), activated)
        assertTrue(
            logs.readLines(ChannelFailoverController.CHANNEL_LOG_ID)
                .any { it.contains("切换通道 ROOT 失败") },
        )

        // 首选通道 SHIZUKU 探测健康但 activateChannel 失败：不得误报 FAILBACK_RESTORED 或清除降级态
        healthy[WorkMode.SHIZUKU] = true
        failActivate += WorkMode.SHIZUKU
        val stillDegraded = controller.probeAndRecover("heartbeat", allowFailover = false)
        assertEquals(ChannelRecoveryAction.HEALTHY, stillDegraded.action)
        assertEquals(WorkMode.ACCESSIBILITY, stillDegraded.activeMode)
        assertTrue(stillDegraded.snapshot.isDegraded)
        assertEquals(0, stillDegraded.snapshot.recoveryCount)
    }

    @Test
    fun channelControllerPropagatesCancellationAndGuardsHeartbeatRestartRace() = runTest {
        val port = object : ChannelProbePort {
            override fun currentPreferredMode(): WorkMode = WorkMode.SHIZUKU
            override suspend fun isChannelHealthy(mode: WorkMode): Boolean {
                throw CancellationException("caller cancelled")
            }
            override suspend fun reconnectChannel(mode: WorkMode): Boolean = false
            override suspend fun activateChannel(mode: WorkMode) {}
        }

        val controller = ChannelFailoverController(this, port)
        var caughtCancel = false
        try {
            controller.probeAndRecover("manual", allowFailover = true)
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must not be swallowed", caughtCancel)

        // 快速 stop + start 心跳：旧协程 finally 不得将新心跳的 heartbeatRunning 覆写为 false
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hbScope = TestScope(dispatcher)
        val hbController = ChannelFailoverController(
            hbScope,
            object : ChannelProbePort {
                override fun currentPreferredMode(): WorkMode = WorkMode.SHIZUKU
                override suspend fun isChannelHealthy(mode: WorkMode): Boolean = true
                override suspend fun reconnectChannel(mode: WorkMode): Boolean = true
                override suspend fun activateChannel(mode: WorkMode) {}
            },
        )
        hbController.startHeartbeat(1_000L)
        hbController.stopHeartbeat()
        hbController.startHeartbeat(1_000L)
        hbScope.runCurrent()
        assertTrue(hbController.currentSnapshot.heartbeatRunning)
        hbController.stopHeartbeat()
        hbScope.runCurrent()
        assertFalse(hbController.currentSnapshot.heartbeatRunning)
    }

    @Test
    fun channelFailover_isolatesFailingLogStore_andThrowingPreferredMode_andClampsThreshold() = runTest {
        val failingLogs = mockk<PersistentLogStore>()
        every { failingLogs.appendSystem(any(), any(), any(), any()) } throws RuntimeException("disk full")

        var throwPreferred = true
        val port = object : ChannelProbePort {
            override fun currentPreferredMode(): WorkMode {
                if (throwPreferred) throw IllegalStateException("prefs io error")
                return WorkMode.SHIZUKU
            }
            override suspend fun isChannelHealthy(mode: WorkMode): Boolean = mode == WorkMode.ROOT
            override suspend fun reconnectChannel(mode: WorkMode): Boolean = false
            override suspend fun activateChannel(mode: WorkMode) {}
        }

        // Constructor & probe must survive throwing currentPreferredMode() + throwing logStore + non-positive threshold
        val controller = ChannelFailoverController(
            scope = this,
            port = port,
            logStore = failingLogs,
            failureThreshold = 0,
        )
        assertEquals(WorkMode.SHIZUKU, controller.currentSnapshot.preferredMode)

        controller.onPreferredModeChanged(WorkMode.WIRELESS_ADB)
        assertEquals(WorkMode.WIRELESS_ADB, controller.currentSnapshot.preferredMode)

        throwPreferred = false
        val res = controller.probeAndRecover("heartbeat", allowFailover = false)
        assertEquals(ChannelRecoveryAction.DEGRADED_FAILOVER, res.action)
        assertEquals(WorkMode.ROOT, res.activeMode)
    }

    @Test
    fun accessibilityHealthMonitor_rejectsBlankPackageOrServiceName() {
        assertFalse(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                enabledServicesSetting = "/:com.example/.Svc",
                packageName = "",
                serviceClassName = "",
            ),
        )
        assertFalse(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                enabledServicesSetting = "com.example/com.example.Svc",
                packageName = "   ",
                serviceClassName = "com.example.Svc",
            ),
        )
        assertTrue(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                enabledServicesSetting = "com.example/.Svc",
                packageName = "com.example",
                serviceClassName = "com.example.Svc",
            ),
        )
    }

    @Test
    fun rootService_rejectsNulAndUnsafeShellArgs_andParsesNegativeOrExtremeBoundsSafely() {
        val (nulCode, nulMsg) = RootMoonClickerService.runSu("echo hi\u0000evil", timeoutSeconds = 1)
        assertEquals(-1, nulCode)
        assertTrue(nulMsg.contains("NUL"))

        assertFalse(RootMoonClickerService.isSafeShellArg(""))
        assertFalse(RootMoonClickerService.isSafeShellArg("   "))
        assertFalse(RootMoonClickerService.isSafeShellArg("com.bad\n.pkg"))
        assertFalse(RootMoonClickerService.isSafeShellArg("com.bad\u0000.pkg"))
        assertTrue(RootMoonClickerService.isSafeShellArg("com.xaxaxax.moonclicker"))

        // Blank or oversized XML returns empty array cleanly
        assertEquals("[]", RootMoonClickerService.parseUiAutomatorXmlToJson("   "))
        val oversized = "<hierarchy>" + "a".repeat(RootMoonClickerService.MAX_XML_CHARS + 16) + "</hierarchy>"
        assertEquals("[]", RootMoonClickerService.parseUiAutomatorXmlToJson(oversized))
    }

    @Test
    fun boundedFramePool_isolatesThrowingPredicateCallbacksInBorrowAndRelease() {
        var disposed = 0
        var shouldThrowReusable = false
        val pool = BoundedFramePool<String>(
            maxEntries = 2,
            maxBytes = 1024L,
            byteSizeOf = { 64L },
            canReuseFor = { item, _, _ ->
                if (item == "bad-match") throw IllegalStateException("corrupt item")
                item == "good"
            },
            isReusable = { item ->
                if (shouldThrowReusable && item == "bad-reuse") throw IllegalStateException("recycled crash")
                true
            },
            disposeItem = { disposed++ },
        )

        pool.release("bad-reuse")
        pool.release("good")
        assertEquals(2, pool.stats().pooledCount)

        // Throwing isReusable during borrow evicts the corrupt entry and still returns the healthy one
        shouldThrowReusable = true
        val borrowed = pool.borrow(100, 100)
        assertEquals("good", borrowed)
        assertEquals(0, pool.stats().pooledCount)

        // Throwing isReusable during release disposes the item instead of crashing
        pool.release("bad-reuse")
        assertEquals(1, disposed)

        // Throwing canReuseFor during borrow does not crash
        shouldThrowReusable = false
        pool.release("bad-match")
        assertEquals(null, pool.borrow(100, 100))
    }
}
