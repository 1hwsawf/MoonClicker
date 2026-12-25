package com.xaxaxax.moonclicker.shizuku

import com.xaxaxax.moonclicker.script.DisplayPreflightChecker
import com.xaxaxax.moonclicker.script.DisplayPreflightPort
import com.xaxaxax.moonclicker.script.PersistentLogStore
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-B24 端到端契约测试：覆盖 `DisplayPreflightChecker` 协程取消时对称释放镜像、
 * `VirtualDisplayReclaimer` 断连空列表防误删租约、活跃提供者对称注销、回调异常隔离
 * 以及 `FileDisplayLeaseStore` 孤儿临时清理与对称清空。
 */
class DisplayLifecycleHardeningTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun preflightReleasesNewlyAcquiredMirrorWhenCancelledMidPoll() = runBlocking {
        var released = 0
        val port = object : DisplayPreflightPort {
            override fun isDisplayKnown(displayId: Int): Boolean = displayId == 0
            override fun getSurfaceSize(displayId: Int): Pair<Int, Int> = 0 to 0
            override fun isMirrorActive(displayId: Int): Boolean = false
            override fun acquireMirror(displayId: Int): Boolean = true
            override fun releaseMirror(displayId: Int) {
                released++
            }
        }
        val checker = DisplayPreflightChecker(port = port, pollAttempts = 20, pollDelayMs = 200L)
        val job = launch {
            checker.checkAndPrepare(displayId = 0, requireVision = true)
        }
        delay(80L)
        job.cancel()
        job.join()

        assertEquals("Mirror acquired before cancellation must be released", 1, released)
    }

    @Test
    fun reclaimerPreservesPersistedLeasesOnTransientEmptyDisplayList() = runBlocking {
        val leaseFile = File(tempFolder.root, "display_leases.json")
        val leaseStore = FileDisplayLeaseStore(leaseFile)
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs"))

        val disconnectedPort = object : DisplayReclaimPort {
            override suspend fun listDisplays(): List<ManagedDisplayDescriptor> = emptyList()
            override suspend fun activeDisplayIds(): Set<Int> = emptySet()
            override suspend fun destroyVirtualDisplay(displayId: Int): Boolean = true
            override suspend fun releaseDisplayMirror(displayId: Int): Boolean = true
        }
        val reclaimer = VirtualDisplayReclaimer(disconnectedPort, leaseStore, logStore)
        reclaimer.recordVirtualDisplayLease(12, "script:demo")
        reclaimer.recordMirrorLease(0, "script:main")

        // 瞬时断连返回空列表时，绝不能把已持久化的租约记录清空
        val result = reclaimer.reclaimOrphans(trigger = "startup", includeAllIdleManaged = false)
        assertEquals(0, result.reclaimedCount)
        val remaining = leaseStore.read()
        assertTrue(12 in remaining.virtualDisplays)
        assertTrue(0 in remaining.mirrorDisplays)
    }

    @Test
    fun reclaimerSupportsSymmetricProviderUnregisterAndIsolatesCallbackFailures() = runBlocking {
        val leaseFile = File(tempFolder.root, "display_leases.json")
        val leaseStore = FileDisplayLeaseStore(leaseFile)
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs"))
        val orphanTmp = File(tempFolder.root, "${leaseFile.name}.tmp").apply { writeText("stale") }

        val destroyedIds = mutableListOf<Int>()
        val port = object : DisplayReclaimPort {
            override suspend fun listDisplays(): List<ManagedDisplayDescriptor> = listOf(
                ManagedDisplayDescriptor(0, "Built-in", isPhysical = true, isManaged = false, isMirrorActive = false),
                ManagedDisplayDescriptor(21, "VD-21", isPhysical = false, isManaged = true, isMirrorActive = false),
                ManagedDisplayDescriptor(22, "VD-22", isPhysical = false, isManaged = true, isMirrorActive = false),
            )
            override suspend fun activeDisplayIds(): Set<Int> = emptySet()
            override suspend fun destroyVirtualDisplay(displayId: Int): Boolean {
                destroyedIds += displayId
                return true
            }
            override suspend fun releaseDisplayMirror(displayId: Int): Boolean = true
        }

        val reclaimer = VirtualDisplayReclaimer(
            port = port,
            leaseStore = leaseStore,
            logStore = logStore,
            onDisplayCleaned = { id ->
                if (id == 21) throw IllegalStateException("simulated callback failure")
            },
        )
        val provider: () -> Set<Int> = { setOf(22) }
        reclaimer.registerActiveDisplayProvider(provider)
        reclaimer.registerActiveDisplayProvider(provider) // 重复注册幂等

        // 22 被保护，仅 21 被回收
        val first = reclaimer.inspectOrphans(includeAllIdleManaged = true)
        assertEquals(listOf(21), first.orphanVirtualDisplayIds)

        // 注销提供者后，21 和 22 均可回收，且 21 回调抛异常不会阻断 22 的回收
        assertTrue(reclaimer.unregisterActiveDisplayProvider(provider))
        assertFalse(reclaimer.unregisterActiveDisplayProvider(provider))

        val reclaimed = reclaimer.reclaimOrphans(trigger = "manual", includeAllIdleManaged = true)
        assertEquals(listOf(21, 22), reclaimed.destroyedVirtualDisplayIds)
        assertEquals(listOf(21, 22), destroyedIds)
        assertFalse("Orphan .tmp should be cleaned during reclaim", orphanTmp.exists())

        // 对称 clear() 清理租约文件
        leaseStore.update { it.copy(virtualDisplays = mapOf(99 to "test")) }
        assertTrue(leaseFile.isFile)
        assertTrue(leaseStore.clear())
        assertFalse(leaseFile.exists())
    }
}
