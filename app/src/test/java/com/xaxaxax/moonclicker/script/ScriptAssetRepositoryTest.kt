package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptAssetRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()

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
    }
}
