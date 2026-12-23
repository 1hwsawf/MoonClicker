package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

class ScriptAssetRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun samplePng(width: Int, height: Int): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test
    fun `lists root and nested images with templates json roi and resolves script uri`() {
        val scriptsRoot = temp.newFolder("scripts")
        val scriptDir = File(scriptsRoot, "daily-task").apply { mkdirs() }
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        val roi = TemplateRoi(10, 20, 100, 50)
        val writeRes = TemplateStore.write(scriptDir, "ok_btn.png", roi, pngBytes)
        assertTrue(writeRes is TemplateStore.WriteResult.Written)

        val nestedDir = File(scriptDir, "assets").apply { mkdirs() }
        val jpgBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        File(nestedDir, "banner.jpg").writeBytes(jpgBytes)
        File(scriptDir, "main.lua").writeText("log('hi')")

        val listed = ScriptAssetRepository.listAssets(scriptsRoot, "daily-task").getOrThrow()
        assertEquals(2, listed.size)
        assertEquals("assets/banner.jpg", listed[0].relativePath)
        assertEquals("script://daily-task/assets/banner.jpg", listed[0].uri)
        assertNull(listed[0].roi)

        assertEquals("ok_btn.png", listed[1].relativePath)
        assertEquals("script://daily-task/ok_btn.png", listed[1].uri)
        assertEquals(roi, listed[1].roi)

        val byUri = ScriptAssetRepository.readAssetByUri(scriptsRoot, "script://daily-task/ok_btn.png").getOrThrow()
        assertArrayEquals(pngBytes, byUri.bytes)
        assertEquals("image/png", byUri.info.mimeType)
        assertEquals(roi, byUri.info.roi)
    }

    @Test
    fun `blocks path traversal escaping script directory`() {
        val scriptsRoot = temp.newFolder("scripts_sec")
        File(scriptsRoot, "target").mkdirs()
        File(scriptsRoot, "secret.png").writeBytes(byteArrayOf(1, 2, 3))

        val escaped = ScriptAssetRepository.readAsset(scriptsRoot, "target", "../secret.png")
        assertTrue(escaped.isFailure)
        assertNotNull(escaped.exceptionOrNull())

        val escapedUri = ScriptAssetRepository.readAssetByUri(scriptsRoot, "script://target/../secret.png")
        assertTrue(escapedUri.isFailure)

        val escapedWrite = ScriptAssetRepository.writeTemplate(
            scriptsRoot,
            "target",
            "../evil.png",
            TemplateRoi(0, 0, 10, 10),
            samplePng(10, 10),
        )
        assertTrue(escapedWrite.isFailure)
    }

    @Test
    fun `writes overwrites and deletes templates symmetrically while validating roi`() {
        val scriptsRoot = temp.newFolder("scripts_crud")
        val scriptDir = File(scriptsRoot, "arena").apply { mkdirs() }
        val png1 = samplePng(20, 10)
        val png2 = samplePng(30, 15)
        val roi1 = TemplateRoi(5, 6, 20, 10)
        val roi2 = TemplateRoi(12, 14, 30, 15)

        val created = ScriptAssetRepository.writeTemplate(scriptsRoot, "arena", "fight.png", roi1, png1).getOrThrow()
        assertEquals("script://arena/fight.png", created.uri)
        assertEquals(roi1, created.roi)

        // 默认不覆盖同名模板
        val conflict = ScriptAssetRepository.writeTemplate(scriptsRoot, "arena", "fight.png", roi2, png2, overwrite = false)
        assertTrue(conflict.isFailure)

        // 显式 overwrite=true 可原子更新图片与 ROI
        val overwritten = ScriptAssetRepository.writeTemplate(scriptsRoot, "arena", "fight.png", roi2, png2, overwrite = true).getOrThrow()
        assertEquals(roi2, overwritten.roi)
        assertArrayEquals(png2, File(scriptDir, "fight.png").readBytes())

        // 删除对称清理图片与 templates.json
        val deletedUri = ScriptAssetRepository.deleteTemplate(scriptsRoot, "arena", "fight.png").getOrThrow()
        assertEquals("script://arena/fight.png", deletedUri)
        assertFalse(File(scriptDir, "fight.png").exists())
        assertTrue(TemplateStore.list(scriptDir).isEmpty())
        assertTrue(ScriptAssetRepository.deleteTemplate(scriptsRoot, "arena", "fight.png").isFailure)
    }

    @Test
    fun `png cropper maps logical roi to scaled screenshot pixels and rejects out-of-bounds roi`() {
        // 逻辑屏幕 400x200，实际截图缩放为 200x100（0.5x）
        val fullPng = samplePng(200, 100)
        val cropped = PngCropper.cropLogicalRoi(
            fullPng = fullPng,
            logicalWidth = 400,
            logicalHeight = 200,
            roi = TemplateRoi(40, 20, 80, 40),
        ).getOrThrow()

        val decoded = ImageIO.read(ByteArrayInputStream(cropped))
        assertNotNull(decoded)
        assertEquals(40, decoded.width)
        assertEquals(20, decoded.height)

        val oob = PngCropper.cropLogicalRoi(
            fullPng = fullPng,
            logicalWidth = 400,
            logicalHeight = 200,
            roi = TemplateRoi(380, 180, 40, 40),
        )
        assertTrue(oob.isFailure)
    }
}
