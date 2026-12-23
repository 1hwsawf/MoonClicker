package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.ui.displaydetail.viewportOf
import com.xaxaxax.moonclicker.workbench.DisplaySource
import com.xaxaxax.moonclicker.workbench.ScriptRunner
import com.xaxaxax.moonclicker.workbench.ScriptStream
import com.xaxaxax.moonclicker.workbench.WorkbenchDisplaySummary
import com.xaxaxax.moonclicker.workbench.workbenchModule
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-D3 端到端契约测试：
 * 校验 VirtualDisplays 旋转（0/90/180/270）与多分辨率切换下，
 * `vision.*`（模板匹配 / ROI / 多尺度）与 `input.*` 逻辑坐标及 MCP 诊断工具的一致性。
 */
class DisplayCoordinateConsistencyContractTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `point and ROI rotations are strictly reversible across all 4 orientations`() {
        val w = 540
        val h = 1200
        val samplePoints = listOf(
            LogicalPoint(0, 0),
            LogicalPoint(w - 1, 0),
            LogicalPoint(0, h - 1),
            LogicalPoint(w - 1, h - 1),
            LogicalPoint(123, 789),
        )
        val sampleRoi = TemplateRoi(x = 80, y = 900, w = 160, h = 120)

        for (turns in 0..3) {
            for (pt in samplePoints) {
                val rotated = DisplayCoordinateGeometry.rotatePoint(pt.x, pt.y, w, h, turns)
                val restored = DisplayCoordinateGeometry.inverseRotatePoint(rotated.x, rotated.y, w, h, turns)
                assertEquals("Point round-trip failed for turns=$turns pt=$pt", pt, restored)
            }

            val rotatedRoi = DisplayCoordinateGeometry.rotateRoi(sampleRoi, w, h, turns)
            val rotW = if (turns == 1 || turns == 3) h else w
            val rotH = if (turns == 1 || turns == 3) w else h
            val restoredRoi = DisplayCoordinateGeometry.rotateRoi(rotatedRoi, rotW, rotH, 4 - turns)
            assertEquals("ROI round-trip failed for turns=$turns", sampleRoi, restoredRoi)
        }

        // 连续 4 次顺时针 90° 旋转必须精确还原
        var curRoi = sampleRoi
        var curW = w
        var curH = h
        repeat(4) {
            curRoi = DisplayCoordinateGeometry.rotateRoi(curRoi, curW, curH, 1)
            val nextW = curH
            curH = curW
            curW = nextW
        }
        assertEquals(sampleRoi, curRoi)
    }

    @Test
    fun `viewport touch mapping stays consistent with VirtualDisplay upright logical geometry across rotations`() {
        val resolutions = listOf(540 to 1200, 720 to 1280, 1080 to 2400, 1440 to 3200)
        for ((surfW, surfH) in resolutions) {
            for (rot in 0..3) {
                val geom = DisplayGeometrySnapshot(surfW, surfH, rot)
                // VirtualDisplayMirror 按转正后的逻辑尺寸构造 Viewport（d=0，view 未旋转）
                val viewport = viewportOf(
                    surfaceWidth = geom.logicalWidth,
                    surfaceHeight = geom.logicalHeight,
                    d = 0,
                    viewWidth = 1080,
                    viewHeight = 1920,
                )
                val logicalCenter = LogicalPoint(geom.logicalWidth / 2, geom.logicalHeight / 2)
                val viewPt = viewport.toView(logicalCenter.x.toFloat(), logicalCenter.y.toFloat())
                assertTrue(viewport.isInside(viewPt.x, viewPt.y))

                val mappedBack = viewport.toDisplay(viewPt.x, viewPt.y)
                assertTrue(abs(mappedBack.x - logicalCenter.x) <= 0.5f)
                assertTrue(abs(mappedBack.y - logicalCenter.y) <= 0.5f)
            }
        }
    }

    @Test
    fun `screenshot downscale to logical coordinate mapping keeps round-trip error within 1px`() {
        val logicalW = 1200
        val logicalH = 540
        val maxEdge = 800
        val scale = minOf(1.0, maxEdge.toDouble() / maxOf(logicalW, logicalH))
        val shotW = (logicalW * scale).toInt()
        val shotH = (logicalH * scale).toInt()

        val targets = listOf(LogicalPoint(0, 0), LogicalPoint(600, 270), LogicalPoint(1199, 539))
        for (target in targets) {
            val sx = target.x * scale
            val sy = target.y * scale
            val mapped = DisplayCoordinateGeometry.mapScreenshotPointToLogical(
                screenshotX = sx,
                screenshotY = sy,
                screenshotWidth = shotW,
                screenshotHeight = shotH,
                logicalWidth = logicalW,
                logicalHeight = logicalH,
            )
            assertTrue("X drift > 1px: expected=${target.x}, actual=${mapped.x}", abs(mapped.x - target.x) <= 1)
            assertTrue("Y drift > 1px: expected=${target.y}, actual=${mapped.y}", abs(mapped.y - target.y) <= 1)
        }
    }

    @Test
    fun `multi-resolution and 90-degree rotation plan detects portrait ROI mismatch and projects accurately`() {
        // 模板在 540x1200 竖屏 (rotation=0) 底部采集
        val portraitRoi = TemplateRoi(x = 100, y = 900, w = 200, h = 150)

        // 1. 场景 A：同方向高分屏 (1080x2400, rotation=0) -> 2.0x 精确缩放锚点
        val hiDpiPlan = MultiScalePlanHelper.buildRotationAwarePlan(
            baseWidth = 540,
            baseHeight = 1200,
            baseRotation = 0,
            target = DisplayGeometrySnapshot(1080, 2400, rotation = 0),
            templateRoi = portraitRoi,
            templateWidth = 40,
            templateHeight = 30,
        )
        assertFalse(hiDpiPlan.orientationFlipped)
        assertEquals(TemplateRoi(200, 1800, 400, 300), hiDpiPlan.projectedRoi)
        assertEquals(2.0, hiDpiPlan.candidateScales.first(), 0.001)
        assertTrue(hiDpiPlan.scaledTemplateSizes.any { (s, wh) -> abs(s - 2.0) < 0.01 && wh == (80 to 60) })

        // 2. 场景 B：同一 540x1200 虚拟屏旋转 90° 后变为 1200x540 横屏
        val rotatedTarget = DisplayGeometrySnapshot(540, 1200, rotation = 1)
        assertEquals(1200, rotatedTarget.logicalWidth)
        assertEquals(540, rotatedTarget.logicalHeight)

        val rotatedPlan = MultiScalePlanHelper.buildRotationAwarePlan(
            baseWidth = 540,
            baseHeight = 1200,
            baseRotation = 0,
            target = rotatedTarget,
            templateRoi = portraitRoi,
            templateWidth = 40,
            templateHeight = 30,
        )
        assertTrue(rotatedPlan.orientationFlipped)
        assertEquals(1, rotatedPlan.deltaQuarterTurns)
        // 原始竖屏 ROI (y=900) 在 1200x540 横屏上越界，且被准确标记为 orientationMismatchLikely
        val rawValidation = requireNotNull(rotatedPlan.rawRoiValidation)
        assertFalse(rawValidation.valid)
        assertTrue(rawValidation.outOfBounds)
        assertTrue(rawValidation.orientationMismatchLikely)

        // 投影后的横屏 ROI 合法落在 1200x540 内，且映射出的 input 点击中心零漂移
        val proj = requireNotNull(rotatedPlan.projectedRoi)
        assertTrue(DisplayCoordinateGeometry.validateRoiForDisplay(proj, 1200, 540).valid)
        val alignment = DisplayCoordinateGeometry.mapVisionMatchToInputPoint(
            matchX = proj.x,
            matchY = proj.y,
            matchW = proj.w,
            matchH = proj.h,
            logicalWidth = 1200,
            logicalHeight = 540,
        )
        assertTrue(alignment.inBounds)
        assertFalse(alignment.clamped)
        assertEquals(proj.x + proj.w / 2, alignment.inputX)
        assertEquals(proj.y + proj.h / 2, alignment.inputY)
    }

    @Test
    fun `MCP verify_display_coordinates reports alignment and logs rotation mismatch warnings`() = testApplication {
        val scriptsRoot = tmp.newFolder("scripts_coord")
        val logStore = PersistentLogStore.forDirectory(tmp.newFolder("logs_coord"))
        val displays = listOf(
            WorkbenchDisplaySummary(id = 7, name = "GameVD", width = 1200, height = 540, isVirtual = true),
        )

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = object : ScriptRunner {
                    override suspend fun start(script: Script) = ScriptStartOutcome.Started
                    override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
                    override suspend fun stop(scriptId: String?) = Unit
                    override fun isRunning(scriptId: String) = false
                },
                scriptStream = object : ScriptStream {
                    override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
                    override val logLines: Flow<ScriptLogLine> = emptyFlow()
                    override val runningScriptIds: Flow<List<String>> = flowOf(emptyList())
                },
                displaySource = object : DisplaySource {
                    override suspend fun getDisplays() = displays
                },
                logStore = logStore,
            )
        }

        // 1. 合法横屏 ROI 校验
        val okResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"verify_display_coordinates","arguments":{"displayId":7,"x":100,"y":100,"w":200,"h":120}}}"""
            )
        }
        assertEquals(HttpStatusCode.OK, okResp.status)
        val okBody = okResp.bodyAsText()
        assertTrue(okBody.contains("roiValid=true"))
        assertTrue(okBody.contains("inputCenter=200,160"))

        // 2. 旋转错配的竖屏 ROI 校验 -> 提示 orientationMismatchLikely=true、给出 projectedRoi 并落盘告警日志
        val mismatchResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"verify_display_coordinates","arguments":{"displayId":7,"x":100,"y":900,"w":200,"h":150,"baseWidth":540,"baseHeight":1200,"baseRotation":0,"targetRotation":1}}}"""
            )
        }
        assertEquals(HttpStatusCode.OK, mismatchResp.status)
        val mismatchBody = mismatchResp.bodyAsText()
        assertTrue(mismatchBody.contains("roiValid=false"))
        assertTrue(mismatchBody.contains("orientationMismatchLikely=true"))
        assertTrue(mismatchBody.contains("projectedRoi=150,100,150,200"))

        val visionLogs = logStore.readLines("_system_vision", 10)
        assertTrue(visionLogs.any { it.contains("[COORD] ROI mismatch on display#7") })

        // 3. 不存在的 displayId 优雅返回 MCP 工具错误
        val missingResp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"verify_display_coordinates","arguments":{"displayId":999}}}"""
            )
        }
        assertEquals(HttpStatusCode.OK, missingResp.status)
        assertTrue(missingResp.bodyAsText().contains("Display not found: 999"))
    }
}
