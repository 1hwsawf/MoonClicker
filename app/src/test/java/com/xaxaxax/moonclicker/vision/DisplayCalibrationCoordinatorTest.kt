package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.TemplateRoi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DisplayCalibrationCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun lifecycleSymmetryRegisterResetUnregister() {
        val dir = tempFolder.newFolder("calib_lifecycle")
        val coord = DisplayCalibrationCoordinator.forDirectory(dir)

        val base = DisplayGeometrySnapshot(surfaceWidth = 1080, surfaceHeight = 2400, rotation = 0)
        val registered = coord.registerDisplay(7, base)
        assertNotNull(registered)
        assertEquals(1080, registered!!.baseline.logicalWidth)
        assertEquals(2400, registered.baseline.logicalHeight)
        assertEquals(0, registered.calibrationCount)

        // 旋转 90° 后基线保持 1080x2400，当前更新为 2400x1080
        val event = coord.onDisplayChanged(
            displayId = 7,
            newSnapshot = DisplayGeometrySnapshot(surfaceWidth = 1080, surfaceHeight = 2400, rotation = 1),
        )
        assertNotNull(event)
        assertEquals(1, event!!.rotationDeltaQuarterTurns)
        assertTrue(event.orientationChanged)
        assertEquals(1, coord.stateFor(7)!!.calibrationCount)

        // 重置基线后旋转增量归零
        val reset = coord.resetBaseline(7)
        assertNotNull(reset)
        assertEquals(0, reset!!.rotationDeltaQuarterTurns)
        assertEquals(2400, reset.baseline.logicalWidth)

        // 对称注销后状态清空
        coord.unregisterDisplay(7)
        assertNull(coord.stateFor(7))
    }

    @Test
    fun rotationAndResolutionResizeRecalibratesPointsAndRoi() {
        val dir = tempFolder.newFolder("calib_geom")
        val coord = DisplayCalibrationCoordinator.forDirectory(dir)

        // 竖屏 540x1200 作为基线
        coord.registerDisplay(3, DisplayGeometrySnapshot(540, 1200, rotation = 0))

        // 1) 同尺寸顺时针旋转 90° -> 1200x540
        val rotEvent = coord.onDisplayChanged(
            displayId = 3,
            newSnapshot = DisplayGeometrySnapshot(540, 1200, rotation = 1),
        )
        assertNotNull(rotEvent)
        assertEquals(1200, rotEvent!!.currentLogicalWidth)
        assertEquals(540, rotEvent.currentLogicalHeight)
        // (x=100, y=200) 在 540x1200 顺时针 90° -> (x' = height - 1 - y = 999, y' = x = 100)
        val rotatedPt = coord.recalibratePoint(3, 100, 200)
        assertEquals(LogicalPoint(999, 100), rotatedPt)

        val rotatedRoi = coord.recalibrateRoi(3, TemplateRoi(100, 200, 50, 80))
        assertNotNull(rotatedRoi)
        assertEquals(80, rotatedRoi!!.w)
        assertEquals(50, rotatedRoi.h)

        // 2) 分辨率翻倍至 1080x2400 (竖屏 rot=0)
        val resizeEvent = coord.onDisplayChanged(
            displayId = 3,
            newSnapshot = DisplayGeometrySnapshot(1080, 2400, rotation = 0),
        )
        assertNotNull(resizeEvent)
        assertTrue(resizeEvent!!.resolutionChanged)
        val scaledPt = coord.recalibratePoint(3, 100, 200)
        assertEquals(LogicalPoint(200, 400), scaledPt)

        val scaledRoi = coord.recalibrateRoi(3, TemplateRoi(100, 200, 50, 80))
        assertNotNull(scaledRoi)
        assertEquals(TemplateRoi(200, 400, 100, 160), scaledRoi)
    }

    @Test
    fun idempotentNoOpSkipsDuplicateGeometryChanges() {
        val dir = tempFolder.newFolder("calib_noop")
        val coord = DisplayCalibrationCoordinator.forDirectory(dir)

        val snap = DisplayGeometrySnapshot(1080, 1920, rotation = 0, densityDpi = 420)
        coord.registerDisplay(1, snap)

        val duplicate = coord.onDisplayChanged(1, snap)
        assertNull(duplicate)
        assertEquals(0, coord.stateFor(1)!!.calibrationCount)
        assertTrue(coord.readHistory().isEmpty())
    }

    @Test
    fun notifiesRunningScriptsViaPersistentLogStoreAndPersistsAcrossRestart() {
        val dir = tempFolder.newFolder("calib_persist")
        val logStore = PersistentLogStore.forDirectory(File(dir, "logs"))
        var now = 1_700_000_000_000L
        val coord = DisplayCalibrationCoordinator.forDirectory(dir, logStore = logStore, clock = { now })

        coord.registerDisplay(9, DisplayGeometrySnapshot(540, 1200, rotation = 0))
        now += 1000L
        val event = coord.onDisplayChanged(
            displayId = 9,
            newSnapshot = DisplayGeometrySnapshot(540, 1200, rotation = 1),
            affectedScriptIds = listOf("script_a", "script_b", "script_a"),
        )
        assertNotNull(event)
        assertEquals(listOf("script_a", "script_b"), event!!.notifiedScriptIds)

        // 两个运行中脚本均收到 [CALIBRATION] 持久化日志通知
        val logsA = logStore.readLines("script_a")
        val logsB = logStore.readLines("script_b")
        assertTrue(logsA.any { it.contains("[CALIBRATION]") && it.contains("1200x540") })
        assertTrue(logsB.any { it.contains("[CALIBRATION]") && it.contains("Δ=90°") })

        // 模拟重启：重新创建协调器，JSONL 历史可完整恢复
        val reloaded = DisplayCalibrationCoordinator.forDirectory(dir)
        val history = reloaded.readHistory()
        assertEquals(1, history.size)
        assertEquals(9, history.first().displayId)
        assertEquals(1200, history.first().currentLogicalWidth)
        assertEquals(listOf("script_a", "script_b"), history.first().notifiedScriptIds)

        // 对称清空历史
        assertTrue(reloaded.clearHistory())
        assertTrue(reloaded.readHistory().isEmpty())
    }

    @Test
    fun historyCapBoundedAtMaxEntriesAndInvalidBoundsAreSafe() {
        val dir = tempFolder.newFolder("calib_bounds")
        val coord = DisplayCalibrationCoordinator.forDirectory(dir)

        // 非法尺寸输入不会崩溃也不会注册
        assertNull(coord.registerDisplay(5, DisplayGeometrySnapshot(0, 1080, 0)))
        assertNull(coord.onDisplayChanged(5, DisplayGeometrySnapshot(-10, 1080, 0)))
        assertEquals(LogicalPoint(42, 84), coord.recalibratePoint(999, 42, 84))

        coord.registerDisplay(5, DisplayGeometrySnapshot(540, 1200, 0))
        assertNull(coord.recalibrateRoi(5, TemplateRoi(10, 10, 0, 20)))

        // 连续触发超过 MAX_HISTORY_ENTRIES 次变更，落盘文件自动截断保留最新 100 条
        repeat(DisplayCalibrationCoordinator.MAX_HISTORY_ENTRIES + 15) { idx ->
            val rot = (idx + 1) % 4
            coord.onDisplayChanged(5, DisplayGeometrySnapshot(540, 1200, rot))
        }
        val history = coord.readHistory(limit = 200)
        assertEquals(DisplayCalibrationCoordinator.MAX_HISTORY_ENTRIES, history.size)
        assertFalse(history.isEmpty())
    }
}
