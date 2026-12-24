package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptAssetRepository
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.script.TemplateStore
import com.xaxaxax.moonclicker.vision.ColorSyntaxHelper
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FloatingDebugToolsControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun panelModes_onlyExposeMinimalScreenLogsAndParams() {
        assertEquals(
            listOf(FloatingPanelMode.PREVIEW, FloatingPanelMode.LOGS, FloatingPanelMode.PARAMS),
            FloatingPanelMode.entries,
        )
        assertEquals(listOf("画面", "日志", "调参"), FloatingPanelMode.entries.map { it.label })
    }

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

    @Test
    fun regionCrop_mapsReversedDragSavesTemplateAndSyncsTriSurface() {
        val cropper = FloatingRegionCropController(minEdgePx = 4)
        assertNull(cropper.formatRoiLuaTable())
        assertNull(cropper.formatFindTemplateLuaSnippet())

        // 未框选前保存应明确失败
        val scriptsRoot = tempFolder.newFolder("scripts_root")
        val scriptId = "chess_bot"
        val scriptDir = File(scriptsRoot, scriptId).apply { mkdirs() }
        val dummyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        assertTrue(cropper.saveCroppedTemplate(scriptsRoot, scriptId, "bad.png", dummyPng).isFailure)

        // 退化极小拖动应被忽略
        assertNull(
            cropper.updateDragSelection(
                startX = 100f,
                startY = 150f,
                endX = 100.1f,
                endY = 150.1f,
                viewWidth = 200,
                viewHeight = 400,
                bitmapWidth = 100,
                bitmapHeight = 100,
                logicalFrameWidth = 1000,
                logicalFrameHeight = 1000,
            ),
        )

        // 视图 200x400，画面 100x100 (FIT_CENTER 居中绘制在 x=[0,200], y=[100,300])
        // 反向拖动（从右下拖到左上）并带顶部黑边越界：x=[150 -> 50], y=[250 -> 50(钳位至100)]
        val sel = cropper.updateDragSelection(
            startX = 150f,
            startY = 250f,
            endX = 50f,
            endY = 50f,
            viewWidth = 200,
            viewHeight = 400,
            bitmapWidth = 100,
            bitmapHeight = 100,
            logicalFrameWidth = 1000,
            logicalFrameHeight = 1000,
        )
        assertNotNull(sel)
        sel!!
        assertEquals(50f, sel.viewLeft, 0.01f)
        assertEquals(100f, sel.viewTop, 0.01f)
        assertEquals(150f, sel.viewRight, 0.01f)
        assertEquals(250f, sel.viewBottom, 0.01f)
        assertEquals(250, sel.roi.x)
        assertEquals(0, sel.roi.y)
        assertTrue(sel.roi.w in 495..505)
        assertTrue(sel.roi.h in 745..755)

        // 高清图映射不越界
        val scaledCrop = FloatingRegionCropController.computeBitmapCropForLogicalRoi(
            roi = TemplateRoi(x = 250, y = 0, w = 500, h = 750),
            logicalFrameWidth = 1000,
            logicalFrameHeight = 1000,
            sourceBitmapWidth = 2000,
            sourceBitmapHeight = 2000,
        )!!
        assertEquals(FloatingCropRect(500, 0, 1000, 1500), scaledCrop)

        // 保存模板 -> 同步落盘 PNG + templates.json -> 可通过 script:// URI 跨端读取
        val fileName = FloatingRegionCropController.nextTemplateFileName(1_700_000_000_000L)
        assertTrue(fileName.startsWith("crop_") && fileName.endsWith(".png"))
        val saved = cropper.saveCroppedTemplate(scriptsRoot, scriptId, fileName, dummyPng).getOrThrow()
        assertEquals(fileName, saved.relativePath)
        assertEquals("script://$scriptId/$fileName", saved.uri)
        assertEquals(sel.roi, saved.roi)
        assertEquals(fileName, cropper.lastSavedTemplateName)

        // 生成标准 Lua ROI 表与 vision.find 代码片段
        val roiLua = cropper.formatRoiLuaTable()!!
        assertEquals("{ x = ${sel.roi.x}, y = ${sel.roi.y}, w = ${sel.roi.w}, h = ${sel.roi.h} }", roiLua)
        val findLua = cropper.formatFindTemplateLuaSnippet()!!
        assertEquals(
            "vision.find({ image = \"$fileName\", threshold = 0.85, roi = $roiLua })",
            findLua,
        )

        // 验证三端一致：TemplateStore 与 ScriptAssetRepository.readAssetByUri 均可立即读回
        val meta = TemplateStore.list(scriptDir)[fileName]
        assertNotNull(meta)
        assertEquals(sel.roi, meta!!.roi)
        val readBack = ScriptAssetRepository.readAssetByUri(scriptsRoot, saved.uri).getOrThrow()
        assertArrayEquals(dummyPng, readBack.bytes)

        // 对称清空与删除
        cropper.clear()
        assertNull(cropper.selection)
        assertNull(cropper.lastSavedTemplateName)
        assertTrue(ScriptAssetRepository.deleteTemplate(scriptsRoot, scriptId, fileName).isSuccess)
    }

    @Test
    fun nodePicker_parsesTreePicksInnermostStepsToParentAndGeneratesLua() {
        val sampleTree = """
            [
              {
                "type": "application",
                "package": "com.example.game",
                "root": {
                  "class": "android.widget.FrameLayout",
                  "x": 0, "y": 0, "w": 1080, "h": 1920,
                  "clickable": false, "visible": true,
                  "children": [
                    {
                      "class": "android.widget.LinearLayout",
                      "id": "com.example.game:id/action_bar",
                      "x": 100, "y": 400, "w": 400, "h": 160,
                      "clickable": true, "visible": true,
                      "children": [
                        {
                          "class": "android.widget.TextView",
                          "id": "com.example.game:id/btn_ok",
                          "text": "确定",
                          "x": 120, "y": 420, "w": 160, "h": 80,
                          "clickable": true, "visible": true,
                          "children": []
                        },
                        {
                          "class": "android.widget.ImageButton",
                          "desc": "关闭\"弹窗\"",
                          "x": 320, "y": 420, "w": 80, "h": 80,
                          "clickable": true, "visible": true,
                          "children": []
                        }
                      ]
                    },
                    {
                      "class": "android.view.View",
                      "x": 600, "y": 800, "w": 200, "h": 100,
                      "clickable": false, "visible": true,
                      "children": []
                    }
                  ]
                }
              }
            ]
        """.trimIndent()

        val picker = FloatingNodePickerController()
        assertEquals(5, picker.loadFromViewTreeJson(sampleTree))

        // 点中按钮内部坐标 (150, 450) -> 命中面积最小的叶节点 btn_ok
        val hit = picker.pickAt(150, 450)
        assertNotNull(hit)
        assertEquals("com.example.game:id/btn_ok", hit!!.id)
        assertEquals("确定", hit.text)
        assertTrue(picker.formatInspectSummary().contains("id=btn_ok"))
        assertTrue(picker.formatInspectSummary().contains("bounds=[120,420][280,500]"))

        val luaClick = picker.buildNodeLuaSnippet(withClick = true, timeoutMs = 5000)!!
        assertEquals(
            "local n = node.id(\"com.example.game:id/btn_ok\"):text(\"确定\"):clickable(true):waitFor(5000)\nif n then n:click() end",
            luaClick,
        )

        // 向上步进选中父容器 action_bar
        val parent = picker.selectParent()!!
        assertEquals("com.example.game:id/action_bar", parent.id)

        // 命中仅含 desc 且包含引号的节点 -> 正确转义 Lua 字符串
        val descHit = picker.pickAt(350, 450)!!
        assertEquals("关闭\"弹窗\"", descHit.desc)
        val descLua = picker.buildNodeLuaSnippet(withClick = false)!!
        assertEquals("node.desc(\"关闭\\\"弹窗\\\"\"):clickable(true):find()", descLua)

        // 命中无 id/text/desc 的纯 View -> 回退到 className + boundsInside
        val anonHit = picker.pickAt(650, 850)!!
        assertEquals("android.view.View", anonHit.className)
        val anonLua = picker.buildNodeLuaSnippet(withClick = false)!!
        assertEquals("node.className(\"android.view.View\"):boundsInside(600, 800, 800, 900):find()", anonLua)

        // 验证节点反向投影到 FIT_CENTER 预览视图坐标
        val viewRect = FloatingNodePickerController.mapNodeToViewRect(
            node = hit,
            viewWidth = 200,
            viewHeight = 400,
            bitmapWidth = 100,
            bitmapHeight = 100,
            logicalFrameWidth = 1000,
            logicalFrameHeight = 1000,
        )!!
        assertEquals(24f, viewRect[0], 0.5f)
        assertEquals(184f, viewRect[1], 0.5f)
        assertEquals(56f, viewRect[2], 0.5f)
        assertEquals(200f, viewRect[3], 0.5f)

        // 对称清空
        picker.clear()
        assertNull(picker.selectedNode)
        assertNull(picker.buildNodeLuaSnippet())
    }
}
