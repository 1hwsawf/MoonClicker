package com.xaxaxax.moonclicker.shizuku

import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VirtualDisplayReclaimerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeDisplayPort(
        val displays: MutableList<ManagedDisplayDescriptor>,
        var active: Set<Int> = emptySet(),
        val failDestroyIds: Set<Int> = emptySet(),
    ) : DisplayReclaimPort {
        override suspend fun listDisplays(): List<ManagedDisplayDescriptor> = displays.toList()
        override suspend fun activeDisplayIds(): Set<Int> = active
        override suspend fun destroyVirtualDisplay(displayId: Int): Boolean {
            if (displayId in failDestroyIds) return false
            return displays.removeIf { it.displayId == displayId && it.isManaged }
        }
        override suspend fun releaseDisplayMirror(displayId: Int): Boolean {
            val idx = displays.indexOfFirst { it.displayId == displayId }
            if (idx < 0) return false
            displays[idx] = displays[idx].copy(isMirrorActive = false)
            return true
        }
    }

    @Test
    fun `persisted leases survive restart and auto-reclaim only leaked script displays on startup`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs_startup"))
        val leaseFile = File(tmp.newFolder("leases"), "display_leases.json")
        val port = FakeDisplayPort(
            displays = mutableListOf(
                ManagedDisplayDescriptor(0, "Physical", isPhysical = true, isManaged = false, isMirrorActive = true),
                ManagedDisplayDescriptor(5, "ScriptVD", isPhysical = false, isManaged = true, isMirrorActive = true),
                ManagedDisplayDescriptor(6, "UserManualVD", isPhysical = false, isManaged = true, isMirrorActive = true),
            )
        )

        // 模拟强杀前进程登记租约
        val beforeCrash = VirtualDisplayReclaimer(port, FileDisplayLeaseStore(leaseFile), logs)
        beforeCrash.recordVirtualDisplayLease(5, "farm_script")
        beforeCrash.recordMirrorLease(0, "farm_script")

        // 模拟重启后的新实例执行启动自愈 (includeAllIdleManaged = false)
        val cleaned = mutableListOf<Int>()
        val afterRestart = VirtualDisplayReclaimer(port, FileDisplayLeaseStore(leaseFile), logs) { cleaned += it }
        val result = afterRestart.reclaimOrphans(trigger = "app_startup", includeAllIdleManaged = false)

        assertEquals(listOf(5), result.destroyedVirtualDisplayIds)
        assertEquals(listOf(0), result.releasedMirrorDisplayIds)
        assertTrue(result.failedDisplayIds.isEmpty())
        assertEquals(listOf(5, 0), cleaned)
        // 用户手动创建的 6 号屏不应在启动自愈中被误删
        assertTrue(port.displays.any { it.displayId == 6 })
        assertFalse(port.displays.any { it.displayId == 5 })
        assertFalse(port.displays.first { it.displayId == 0 }.isMirrorActive)

        val persistedLogs = logs.readLines(VirtualDisplayReclaimer.DISPLAY_LOG_ID, limit = 20).joinToString("\n")
        assertTrue(persistedLogs.contains("已回收孤儿虚拟屏 display=5"))
        assertTrue(persistedLogs.contains("已释放残留镜像 display=0"))
    }

    @Test
    fun `active display provider protects running scripts even when includeAllIdleManaged is true`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs_protect"))
        val leaseFile = File(tmp.newFolder("leases_protect"), "display_leases.json")
        val port = FakeDisplayPort(
            displays = mutableListOf(
                ManagedDisplayDescriptor(7, "RunningVD", isPhysical = false, isManaged = true, isMirrorActive = true),
                ManagedDisplayDescriptor(8, "IdleVD", isPhysical = false, isManaged = true, isMirrorActive = true),
            )
        )
        val reclaimer = VirtualDisplayReclaimer(port, FileDisplayLeaseStore(leaseFile), logs)
        reclaimer.registerActiveDisplayProvider { setOf(7) }

        val res = reclaimer.reclaimOrphans(trigger = "ui_manual", includeAllIdleManaged = true)
        assertEquals(listOf(8), res.destroyedVirtualDisplayIds)
        assertTrue(port.displays.any { it.displayId == 7 })
        assertFalse(port.displays.any { it.displayId == 8 })
    }

    @Test
    fun `failed destroy is tracked in failedDisplayIds and logged without losing lease`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs_fail"))
        val leaseFile = File(tmp.newFolder("leases_fail"), "display_leases.json")
        val port = FakeDisplayPort(
            displays = mutableListOf(
                ManagedDisplayDescriptor(9, "StuckVD", isPhysical = false, isManaged = true, isMirrorActive = true),
            ),
            failDestroyIds = setOf(9),
        )
        val store = FileDisplayLeaseStore(leaseFile)
        val reclaimer = VirtualDisplayReclaimer(port, store, logs)
        reclaimer.recordVirtualDisplayLease(9, "stuck_script")

        val res = reclaimer.reclaimOrphans(trigger = "mcp", includeAllIdleManaged = true)
        assertTrue(res.destroyedVirtualDisplayIds.isEmpty())
        assertEquals(listOf(9), res.failedDisplayIds)
        assertTrue(9 in store.read().virtualDisplays)
        assertTrue(logs.readLines(VirtualDisplayReclaimer.DISPLAY_LOG_ID, limit = 10).any { it.contains("WARN 回收孤儿虚拟屏失败 display=9") })
    }
}
