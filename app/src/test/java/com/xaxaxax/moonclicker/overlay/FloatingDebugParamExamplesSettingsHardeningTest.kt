package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.script.BundledExamples
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FloatingDebugParamExamplesSettingsHardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun floatingDebugToolsRejectNonFiniteCoordsEscapeLuaStringsAndSurviveDeepViewTrees() {
        // 1. maxSamples <= 0 不再触发 IndexOutOfBoundsException
        val picker = FloatingColorPickerController(maxSamples = 0)
        picker.addSample(10, 20, 0xFF112233.toInt())
        picker.addSample(30, 40, 0xFF445566.toInt())
        assertEquals(1, picker.samples.size)

        // 2. 非有限触摸坐标返回 null 不抛异常
        assertNull(FloatingColorPickerController.mapFitCenterTouchToPixel(Float.NaN, 10f, 100, 200, 100, 200))
        assertNull(FloatingColorPickerController.mapFitCenterTouchToPixel(10f, Float.POSITIVE_INFINITY, 100, 200, 100, 200))

        // 3. 框选非有限坐标拦截、模板名防 Lua 注入与非有限 threshold 回退 0.85
        val cropper = FloatingRegionCropController(minEdgePx = 0)
        assertNull(cropper.updateDragSelection(Float.NaN, 0f, 50f, 50f, 100, 100, 100, 100))
        assertNotNull(cropper.updateDragSelection(10f, 10f, 50f, 50f, 100, 100, 100, 100))
        val snippet = cropper.formatFindTemplateLuaSnippet(
            templateName = "a\"..os.execute(\"id\")\n.png",
            threshold = Float.NaN,
        )!!
        assertTrue(snippet.contains("threshold = 0.85"))
        assertFalse(snippet.contains("\n"))
        assertTrue(snippet.contains("\\\""))

        // 4. 节点拾取器迭代式 DFS 防深树 StackOverflowError，并截断超深层级与转义控制字符
        val deepTree = buildString {
            val depth = 250
            repeat(depth) {
                append("""{"x":0,"y":0,"w":100,"h":100,"id":"n$it","children":[""")
            }
            append("""{"x":10,"y":10,"w":20,"h":20,"id":"leaf"}""")
            repeat(depth) { append("]}") }
        }
        val nodePicker = FloatingNodePickerController()
        val count = nodePicker.loadFromViewTreeJson(deepTree)
        assertEquals(FloatingNodePickerController.MAX_DEPTH + 1, count)

        val escaped = FloatingNodePickerController.escapeLuaString("a\tb\u0000c\n\"d\\")
        assertEquals("a\\tb\\000c\\n\\\"d\\\\", escaped)

        // 5. 超大 JSON 视图树安全拒绝防 OOM
        val oversized = " ".repeat(FloatingNodePickerController.MAX_TREE_JSON_CHARS + 1)
        assertEquals(0, nodePicker.loadFromViewTreeJson(oversized))
        assertNull(nodePicker.selectedNode)

        // 6. FloatingLogConsoleController 钳制非正 maxLines
        val logStore = PersistentLogStore.forDirectory(tmp.newFolder("logs"))
        logStore.append("s1", "hello")
        val console = FloatingLogConsoleController(logStore, maxLines = 0)
        assertEquals(1, console.loadVisibleLines("s1").size)
    }

    @Test
    fun floatingParamFormRejectsNonFiniteNumbersAndHandlesOversizedOrCorruptedKv() {
        val scriptsRoot = tmp.newFolder("scripts")
        val scriptDir = File(scriptsRoot, "demo").apply { mkdirs() }
        File(scriptDir, "main.lua").writeText(
            """
            -- @var number label="延迟" min=1 max=100 step=5
            local delay = 10
            """.trimIndent(),
            Charsets.UTF_8,
        )
        // 写入损坏的既有 KV 文件以及孤儿 .tmp 文件
        File(scriptDir, FloatingParamFormController.KV_FILE_NAME).writeText("{corrupted", Charsets.UTF_8)
        val orphanTmp = File(scriptDir, "${FloatingParamFormController.KV_FILE_NAME}.tmp")
        orphanTmp.writeText("stale", Charsets.UTF_8)
        assertTrue(FloatingParamFormController.cleanupOrphanTemps(scriptDir))
        assertFalse(orphanTmp.exists())

        val form = FloatingParamFormController(scriptsRoot)
        assertTrue(form.load("demo").isSuccess)

        // 非有限数值被安全拒绝，不破坏当前草稿
        assertNull(form.setNumber("delay", Double.NaN))
        assertNull(form.setNumber("delay", Double.POSITIVE_INFINITY))
        assertEquals("10", form.items.single().value)

        // 正常修改并保存：即使旧 KV 损坏，仍安全落盘且不残留 .tmp
        assertNotNull(form.setNumber("delay", 25.0))
        val saveRes = form.saveAll()
        assertTrue(saveRes.isSuccess)
        assertEquals(1, saveRes.getOrNull())
        assertFalse(orphanTmp.exists())
        val kvText = File(scriptDir, FloatingParamFormController.KV_FILE_NAME).readText(Charsets.UTF_8)
        assertTrue(kvText.contains("\"ui_param.delay\":25"))
    }

    @Test
    fun bundledExamplesValidatesAssetNamesAndEnforcesBoundedMetadataRead() {
        assertFalse(BundledExamples.isValidAssetName(""))
        assertFalse(BundledExamples.isValidAssetName(".."))
        assertFalse(BundledExamples.isValidAssetName("../escape"))
        assertFalse(BundledExamples.isValidAssetName("a/b"))
        assertFalse(BundledExamples.isValidAssetName("a\\b"))
        assertFalse(BundledExamples.isValidAssetName("bad\nname"))
        assertTrue(BundledExamples.isValidAssetName("daily_check_in"))

        // 超大 script.json 超过 MAX_META_BYTES 时安全回退 assetName，不 OOM
        val oversizedZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry(Script.META_FILE))
                val huge = """{"name":"${"a".repeat(BundledExamples.MAX_META_BYTES + 16)}"}"""
                zos.write(huge.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        val fallback = BundledExamples.read("safe_example", ByteArrayInputStream(oversizedZip))
        assertEquals("safe_example", fallback.name)
        assertNull(fallback.description)

        // 正常 script.json 完整解析
        val normalZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry(Script.META_FILE))
                zos.write("""{"name":"演示脚本","description":"自动签到"}""".toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()
        val parsed = BundledExamples.read("demo", ByteArrayInputStream(normalZip))
        assertEquals("演示脚本", parsed.name)
        assertEquals("自动签到", parsed.description)
    }

    @Test
    fun appSettingsSanitizersClampThreadsAndRejectUnsafeInputs() {
        assertEquals(0, AppSettings.normalizeOcrThreads(-3))
        assertEquals(0, AppSettings.normalizeOcrThreads(0))
        assertEquals(16, AppSettings.normalizeOcrThreads(64))
        assertEquals(4, AppSettings.normalizeOcrThreads(4))

        assertEquals("https://example.test/a.zip", AppSettings.sanitizeSingleLineSetting("  https://example.test/a.zip\r\n "))
        assertNull(AppSettings.sanitizePackageName("   "))
        assertNull(AppSettings.sanitizePackageName("com.bad pkg"))
        assertEquals("com.example.app", AppSettings.sanitizePackageName(" com.example.app\n"))

        assertEquals("", AppSettings.sanitizeBootScriptId("../evil"))
        assertEquals("", AppSettings.sanitizeBootScriptId("a/b"))
        assertEquals("", AppSettings.sanitizeBootScriptId("a\\b"))
        assertEquals("my_script", AppSettings.sanitizeBootScriptId(" my_script\r\n "))
    }
}
