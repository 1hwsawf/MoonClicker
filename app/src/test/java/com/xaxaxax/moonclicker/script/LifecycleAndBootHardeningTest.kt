package com.xaxaxax.moonclicker.script

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-B26 端到端契约测试：覆盖 `ScriptLifecycleHookDispatcher` 并发 KV 互斥、损坏 KV 自愈
 * 与孤儿 `.tmp` 清理，以及 `BootAutoStartCoordinator` 异常收敛至 FAILED 与取消对称重触发。
 */
class LifecycleAndBootHardeningTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun lifecycleDispatcherRecoversFromCorruptedKvCleansTempAndHandlesConcurrency() {
        val scriptDir = tempFolder.newFolder("hook_script")
        File(scriptDir, "main.lua").writeText(
            """
            -- @on_stop kv_set key="last_run" value="{{reason}}"
            log("hi")
            """.trimIndent(),
            Charsets.UTF_8,
        )
        // 写入损坏的 KV 文件与孤儿 .tmp
        File(scriptDir, ScriptLifecycleHookDispatcher.KV_FILE_NAME).writeText("{corrupted-json", Charsets.UTF_8)
        val orphanTmp = File(scriptDir, "${ScriptLifecycleHookDispatcher.KV_FILE_NAME}.tmp").apply {
            writeText("stale", Charsets.UTF_8)
        }

        assertEquals(1, ScriptLifecycleHookDispatcher.cleanupOrphanTemps(scriptDir))
        assertFalse(orphanTmp.exists())

        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("hook_logs"))
        val dispatcher = ScriptLifecycleHookDispatcher(logStore = logStore)

        // 多线程并发触发 dispatch 不得损坏 JSON 或残留 .tmp
        val threads = (1..6).map { idx ->
            thread {
                val report = dispatcher.dispatch(
                    LifecycleHookContext(
                        scriptId = "hook_script",
                        scriptName = "Hook Script",
                        scriptDir = scriptDir,
                        event = LifecycleHookEvent.ON_STOP,
                        reason = "stop_$idx",
                    ),
                )
                assertTrue(report.kvSynced)
                assertEquals(1, report.succeeded)
            }
        }
        threads.forEach { it.join(3_000) }

        val parsed = Json.parseToJsonElement(
            File(scriptDir, ScriptLifecycleHookDispatcher.KV_FILE_NAME).readText(Charsets.UTF_8),
        ).jsonObject
        assertEquals("stopped", parsed["_lifecycle.state"]?.jsonPrimitive?.content)
        assertTrue(parsed["last_run"]?.jsonPrimitive?.content?.startsWith("stop_") == true)
        assertFalse(orphanTmp.exists())
    }

    @Test
    fun bootCoordinatorTransitionsToFailedWhenStartScriptThrows() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val recorded = java.util.concurrent.CopyOnWriteArrayList<String>()
            val gate = object : BootNetworkGate {
                override fun isNetworkConnected(): Boolean = true
                override suspend fun awaitNetworkConnected(pollIntervalMs: Long): Boolean = true
            }
            val executor = object : BootAutoStartExecutor {
                override fun launchApp(): Boolean = true
                override fun ensureFloatingOverlayIfEnabled() = Unit
                override fun resolveTargetScript(preferredScriptId: String): Pair<String, String> = "s1" to "Script 1"
                override suspend fun awaitBackendReady(maxWaitMs: Long) = Unit
                override suspend fun startScript(scriptId: String): Result<String> {
                    throw IllegalStateException("unexpected engine crash")
                }
                override fun recordLog(scriptId: String?, tag: String, message: String) {
                    recorded += "$tag:$message"
                }
            }

            val coordinator = BootAutoStartCoordinator.createForTest(
                isEnabled = { true },
                requireNetwork = { true },
                targetScriptId = { "s1" },
                networkGate = gate,
                executor = executor,
                scope = scope,
            )

            assertTrue(coordinator.trigger("boot"))
            val deadline = System.currentTimeMillis() + 3_000
            while (
                (coordinator.status.value.phase != BootAutoStartPhase.FAILED ||
                    recorded.none { it.contains("unexpected engine crash") }) &&
                System.currentTimeMillis() < deadline
            ) {
                delay(20)
            }
            assertEquals(BootAutoStartPhase.FAILED, coordinator.status.value.phase)
            assertTrue(coordinator.status.value.detail.contains("unexpected engine crash"))
            assertTrue(recorded.any { it.contains("unexpected engine crash") })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bootCoordinatorCancelInterruptsNetworkWaitAndAllowsRetrigger() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var online = false
            val waitingLatch = CountDownLatch(1)
            val gate = object : BootNetworkGate {
                override fun isNetworkConnected(): Boolean = online
                override suspend fun awaitNetworkConnected(pollIntervalMs: Long): Boolean {
                    waitingLatch.countDown()
                    while (!online) {
                        delay(30)
                    }
                    return true
                }
            }
            val executor = object : BootAutoStartExecutor {
                override fun launchApp(): Boolean = true
                override fun ensureFloatingOverlayIfEnabled() = Unit
                override fun resolveTargetScript(preferredScriptId: String): Pair<String, String> = "s2" to "Script 2"
                override suspend fun awaitBackendReady(maxWaitMs: Long) = Unit
                override suspend fun startScript(scriptId: String): Result<String> = Result.success("started $scriptId")
                override fun recordLog(scriptId: String?, tag: String, message: String) = Unit
            }

            val coordinator = BootAutoStartCoordinator.createForTest(
                isEnabled = { true },
                requireNetwork = { true },
                targetScriptId = { "s2" },
                networkGate = gate,
                executor = executor,
                scope = scope,
            )

            assertTrue(coordinator.trigger("boot"))
            assertTrue(waitingLatch.await(2, TimeUnit.SECONDS))
            coordinator.cancel("test_abort")
            assertEquals(BootAutoStartPhase.CANCELLED, coordinator.status.value.phase)
            assertFalse(coordinator.isWaitingOrActive())

            // 联网后重新触发应顺利进入 RUNNING
            online = true
            assertTrue(coordinator.trigger("manual", forceManualTest = true))
            val deadline = System.currentTimeMillis() + 3_000
            while (coordinator.status.value.phase != BootAutoStartPhase.RUNNING && System.currentTimeMillis() < deadline) {
                delay(20)
            }
            assertEquals(BootAutoStartPhase.RUNNING, coordinator.status.value.phase)
        } finally {
            scope.cancel()
        }
    }
}
