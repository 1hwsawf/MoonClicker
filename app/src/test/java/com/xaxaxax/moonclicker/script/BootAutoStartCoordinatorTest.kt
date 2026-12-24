package com.xaxaxax.moonclicker.script

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootAutoStartCoordinatorTest {

    private class FakeNetworkGate(initiallyConnected: Boolean) : BootNetworkGate {
        @Volatile
        var connected: Boolean = initiallyConnected
        val waitSignal = CompletableDeferred<Boolean>()
        var waitCalled = false

        override fun isNetworkConnected(): Boolean = connected

        override suspend fun awaitNetworkConnected(pollIntervalMs: Long): Boolean {
            waitCalled = true
            if (connected) return true
            val res = waitSignal.await()
            connected = res
            return res
        }
    }

    private class FakeBootExecutor(
        private val scripts: List<Pair<String, String>> = listOf("s1" to "三国杀日常", "s2" to "象棋助手"),
    ) : BootAutoStartExecutor {
        val events = mutableListOf<String>()
        var appLaunched = false
        var startedScriptId: String? = null
        val logs = mutableListOf<String>()

        override fun launchApp(): Boolean {
            appLaunched = true
            events += "launch_app"
            return true
        }

        override fun ensureFloatingOverlayIfEnabled() {
            events += "ensure_floating"
        }

        override fun resolveTargetScript(preferredScriptId: String): Pair<String, String>? {
            if (preferredScriptId.isNotBlank()) {
                return scripts.firstOrNull { it.first == preferredScriptId } ?: scripts.firstOrNull()
            }
            return scripts.firstOrNull()
        }

        override suspend fun awaitBackendReady(maxWaitMs: Long) {
            events += "await_backend"
        }

        override suspend fun startScript(scriptId: String): Result<String> {
            startedScriptId = scriptId
            events += "start_script:$scriptId"
            return Result.success("已启动 $scriptId")
        }

        override fun recordLog(scriptId: String?, tag: String, message: String) {
            logs += "$tag:$message"
        }
    }

    @Test
    fun launchesAppFirst_waitsForNetwork_thenStartsScriptOnlyAfterOnline() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val net = FakeNetworkGate(initiallyConnected = false)
            val exec = FakeBootExecutor()
            val coordinator = BootAutoStartCoordinator.createForTest(
                isEnabled = { true },
                requireNetwork = { true },
                targetScriptId = { "s2" },
                networkGate = net,
                executor = exec,
                scope = scope,
            )

            assertTrue(coordinator.trigger("boot_completed"))
            // 等待进入等待网络阶段
            repeat(30) {
                if (coordinator.status.value.phase == BootAutoStartPhase.WAITING_FOR_NETWORK) return@repeat
                delay(20)
            }

            // 关键断言：未联网时软件已先启动，但脚本绝不提前运行
            assertTrue(exec.appLaunched)
            assertTrue(net.waitCalled)
            assertEquals(BootAutoStartPhase.WAITING_FOR_NETWORK, coordinator.status.value.phase)
            assertEquals(null, exec.startedScriptId)

            // 模拟网络恢复连通 -> 自动启动指定脚本 s2
            net.waitSignal.complete(true)
            repeat(30) {
                if (coordinator.status.value.phase == BootAutoStartPhase.RUNNING) return@repeat
                delay(20)
            }

            assertEquals(BootAutoStartPhase.RUNNING, coordinator.status.value.phase)
            assertEquals("s2", exec.startedScriptId)
            assertEquals("launch_app", exec.events.first())
            assertTrue(exec.events.indexOf("launch_app") < exec.events.indexOf("start_script:s2"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelWhileWaitingForNetwork_stopsCleanlyWithoutRunningScript() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val net = FakeNetworkGate(initiallyConnected = false)
            val exec = FakeBootExecutor()
            val coordinator = BootAutoStartCoordinator.createForTest(
                isEnabled = { true },
                requireNetwork = { true },
                targetScriptId = { "" },
                networkGate = net,
                executor = exec,
                scope = scope,
            )

            assertTrue(coordinator.trigger("boot_completed"))
            repeat(30) {
                if (coordinator.status.value.phase == BootAutoStartPhase.WAITING_FOR_NETWORK) return@repeat
                delay(20)
            }

            coordinator.cancel("user_cancel")
            assertEquals(BootAutoStartPhase.CANCELLED, coordinator.status.value.phase)
            assertFalse(coordinator.isWaitingOrActive())

            // 即使后续网络连上，也绝不启动脚本
            net.waitSignal.complete(true)
            delay(60)
            assertEquals(null, exec.startedScriptId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun disabledBootAutoStart_doesNothing() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val net = FakeNetworkGate(initiallyConnected = true)
            val exec = FakeBootExecutor()
            val coordinator = BootAutoStartCoordinator.createForTest(
                isEnabled = { false },
                requireNetwork = { true },
                targetScriptId = { "" },
                networkGate = net,
                executor = exec,
                scope = scope,
            )

            assertFalse(coordinator.trigger("boot_completed"))
            assertFalse(exec.appLaunched)
            assertEquals(BootAutoStartPhase.IDLE, coordinator.status.value.phase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun networkCheckDisabled_runsScriptImmediatelyEvenWhenOffline() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val net = FakeNetworkGate(initiallyConnected = false)
            val exec = FakeBootExecutor()
            val coordinator = BootAutoStartCoordinator.createForTest(
                isEnabled = { true },
                requireNetwork = { false },
                targetScriptId = { "" },
                networkGate = net,
                executor = exec,
                scope = scope,
            )

            assertTrue(coordinator.trigger("boot_completed"))
            repeat(30) {
                if (coordinator.status.value.phase == BootAutoStartPhase.RUNNING) return@repeat
                delay(20)
            }

            assertTrue(exec.appLaunched)
            assertFalse(net.waitCalled)
            assertEquals("s1", exec.startedScriptId)
            assertEquals(BootAutoStartPhase.RUNNING, coordinator.status.value.phase)
        } finally {
            scope.cancel()
        }
    }
}
