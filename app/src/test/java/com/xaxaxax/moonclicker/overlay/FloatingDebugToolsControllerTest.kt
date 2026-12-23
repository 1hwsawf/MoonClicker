package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.vision.ColorSyntaxHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FloatingDebugToolsControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun logConsole_readsFiltersPausesAndClearsSymmetrically() {
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("floating_logs"))
        val controller = FloatingLogConsoleController(logStore, maxLines = 50)
        val scriptId = "script_alpha"

        logStore.append(scriptId, "[INFO] 启动脚本")
        logStore.append(scriptId, "[SCHEDULER] WiFi 触发自动运行")
        logStore.append(scriptId, "[ERROR] 找图超时")

        val allLines = controller.loadVisibleLines(scriptId)
        assertEquals(3, allLines.size)

        // 仅错误过滤
        controller.setFilter(FloatingLogFilter.ERROR)
        val errorLines = controller.loadVisibleLines(scriptId)
        assertEquals(1, errorLines.size)
        assertTrue(errorLines.first().contains("找图超时"))

        // 调度过滤
        controller.setFilter(FloatingLogFilter.SCHEDULER)
        val schedLines = controller.loadVisibleLines(scriptId)
        assertEquals(1, schedLines.size)
        assertTrue(schedLines.first().contains("WiFi"))

        // 关键词叠加过滤 + 导出复制
        controller.setFilter(FloatingLogFilter.ALL)
        controller.setCustomKeyword("超时")
        val kwLines = controller.loadVisibleLines(scriptId)
        assertEquals(1, kwLines.size)
        val copyText = controller.formatCopyText("测试脚本", scriptId)
        assertTrue(copyText.contains("测试脚本"))
        assertTrue(copyText.contains("找图超时"))
        controller.setCustomKeyword("")

        // 暂停滚动冻结快照：新日志写入不影响冻结视图，恢复后立即出现
        assertEquals(3, controller.loadVisibleLines(scriptId).size)
        assertTrue(controller.toggleScrollPaused())
        logStore.append(scriptId, "[INFO] 冻结期间的新日志")
        assertEquals(3, controller.loadVisibleLines(scriptId).size)

        assertFalse(controller.toggleScrollPaused())
        assertEquals(4, controller.loadVisibleLines(scriptId).size)

        // 对称清空：同时清空底层持久化文件与控制器缓存
        controller.clear(scriptId)
        assertTrue(controller.loadVisibleLines(scriptId).isEmpty())
        assertTrue(logStore.readLines(scriptId, limit = 20).isEmpty())
    }

    @Test
    fun colorPicker_mapsFitCenterCoordinatesAndGeneratesNativeLuaSnippet() {
        val picker = FloatingColorPickerController(maxSamples = 4)
        assertNull(picker.buildLuaSnippet())

        // 视图 200x400，画面 100x100 (FIT_CENTER 居中绘制在 x=[0,200], y=[100,300])
        val center = FloatingColorPickerController.mapFitCenterTouchToPixel(
            touchX = 100f,
            touchY = 200f,
            viewWidth = 200,
            viewHeight = 400,
            bitmapWidth = 100,
            bitmapHeight = 100,
            logicalFrameWidth = 1080,
            logicalFrameHeight = 1080,
        )
        assertNotNull(center)
        val (bmpPt, framePt) = center!!
        assertEquals(50, bmpPt.first)
        assertEquals(50, bmpPt.second)
        assertEquals(540, framePt.first)
        assertEquals(540, framePt.second)

        // 越界触摸（点击在顶部黑边留白处）自动钳位到 y=0
        val clamped = FloatingColorPickerController.mapFitCenterTouchToPixel(
            touchX = -20f,
            touchY = 10f,
            viewWidth = 200,
            viewHeight = 400,
            bitmapWidth = 100,
            bitmapHeight = 100,
            logicalFrameWidth = 1080,
            logicalFrameHeight = 2400,
        )!!
        assertEquals(0 to 0, clamped.first)
        assertEquals(0 to 0, clamped.second)

        // 多点采色 -> 生成标准 color.find Lua 代码
        val p1 = picker.addSample(100, 200, 0xFFFF0000.toInt())
        val p2 = picker.addSample(120, 215, 0xFF00FF00.toInt())
        assertEquals("#FF0000", p1.rgb.hex)
        assertEquals("#00FF00", p2.rgb.hex)
        assertEquals(2, picker.samples.size)

        val snippet = picker.buildLuaSnippet(tolerance = 16)
        assertNotNull(snippet)
        assertTrue(snippet!!.contains("color.find("))
        assertTrue(snippet.contains("0xFF0000"))
        assertTrue(snippet.contains("20|15|0x00FF00"))

        // 验证生成偏移字符串与 ColorSyntaxHelper 反向解析 100% 对齐
        val parsed = ColorSyntaxHelper.parseOffsetString("20|15|0x00FF00")!!
        assertEquals(1, parsed.size)
        assertEquals(20, parsed.first().x)
        assertEquals(15, parsed.first().y)
        assertEquals("#00FF00", parsed.first().spec.color.hex)

        // 撤销与清空对称
        assertTrue(picker.undoLast())
        assertEquals(1, picker.samples.size)
        assertEquals(p1, picker.lastSample)

        picker.clear()
        assertTrue(picker.samples.isEmpty())
        assertNull(picker.lastSample)
        assertNull(picker.buildLuaSnippet())
    }
}
