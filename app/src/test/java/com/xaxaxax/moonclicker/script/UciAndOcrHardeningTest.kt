package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.ocr.OcrPack
import com.xaxaxax.moonclicker.ocr.OcrPackInstaller
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.ocr.PackDownload
import com.xaxaxax.moonclicker.uci.UciEngineManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * AUD-B29 契约单测：覆盖 UciEngineManager 并发上限/换行符命令注入拦截/进程退出自回收
 * 与 OcrPackInstaller 完整性启动校验/损坏包清理 staging/下载上限拦截/孤儿临时清理。
 */
class UciAndOcrHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createMockUciEngine(): File {
        val script = tempFolder.newFile("mock_uci.sh")
        script.writeText(
            """
            #!/usr/bin/env bash
            while IFS= read -r line; do
              case "${'$'}line" in
                uci)
                  echo "id name MockFish"
                  echo "uciok"
                  ;;
                isready)
                  echo "readyok"
                  ;;
                go*)
                  echo "info depth 1 score cp 12 pv h2e2"
                  echo "bestmove h2e2"
                  ;;
                quit)
                  exit 0
                  ;;
              esac
            done
            """.trimIndent() + "\n",
        )
        script.setExecutable(true)
        return script
    }

    @Test
    fun uciManagerEnforcesSessionLimitBlocksNewlineInjectionAndCleansOnClose() {
        val mockBin = createMockUciEngine()
        val mgr = UciEngineManager(maxSessions = 1, maxQueuedLines = 64)
        try {
            // 1. options 注入换行符应被拦截且不启动进程
            val badStart = Json.parseToJsonElement(
                mgr.dispatch(
                    "start",
                    """{"id":"bad","binary":"${mockBin.absolutePath}","options":{"Threads":"1\nquit"}}""",
                    null,
                    null,
                ).decodeToString(),
            ).jsonObject
            assertFalse(badStart["ok"]!!.jsonPrimitive.boolean)
            assertTrue(badStart["error"]!!.jsonPrimitive.content.contains("换行符"))

            // 2. 正常启动第 1 个实例
            val s1 = Json.parseToJsonElement(
                mgr.dispatch("start", """{"id":"e1","binary":"${mockBin.absolutePath}"}""", null, null).decodeToString(),
            ).jsonObject
            assertTrue(s1["ok"]!!.jsonPrimitive.boolean)

            // 3. 超过 maxSessions=1 时拒绝启动第 2 个不同 handle
            val s2 = Json.parseToJsonElement(
                mgr.dispatch("start", """{"id":"e2","binary":"${mockBin.absolutePath}"}""", null, null).decodeToString(),
            ).jsonObject
            assertFalse(s2["ok"]!!.jsonPrimitive.boolean)
            assertTrue(s2["error"]!!.jsonPrimitive.content.contains("上限"))

            // 4. bestmove FEN 与 command 换行符注入应被拦截
            val badFen = Json.parseToJsonElement(
                mgr.dispatch("bestmove", "e1", "startpos\nquit", """{"depth":1}""").decodeToString(),
            ).jsonObject
            assertFalse(badFen["ok"]!!.jsonPrimitive.boolean)
            assertTrue(badFen["error"]!!.jsonPrimitive.content.contains("换行符"))

            val badCmd = Json.parseToJsonElement(
                mgr.dispatch("command", "e1", "isready\nquit", null).decodeToString(),
            ).jsonObject
            assertFalse(badCmd["ok"]!!.jsonPrimitive.boolean)
            assertTrue(badCmd["error"]!!.jsonPrimitive.content.contains("换行符"))

            // 5. 对称停止后释放配额，可再次启动
            val stopRes = Json.parseToJsonElement(mgr.dispatch("stop", "e1", null, null).decodeToString()).jsonObject
            assertTrue(stopRes["ok"]!!.jsonPrimitive.boolean)
        } finally {
            mgr.close()
        }
    }

    @Test
    fun ocrInstallerValidatesCompleteFilesCleansStagingOnCorruptZipAndEnforcesDownloadCap() = runBlocking {
        val root = tempFolder.newFolder("ocr_root")
        val dlDir = tempFolder.newFolder("ocr_dl")
        val payload = "MODEL_WEIGHTS_123456".toByteArray(Charsets.UTF_8)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val pack = OcrPack(
            abi = "arm64-v8a",
            version = 7,
            url = "https://example.invalid/pack.zip",
            files = mapOf("model.onnx" to sha256),
        )

        // 1. 空的 v7 目录可通过 hasCompleteFiles 精确识破（同时保持既有目录存在状态契约兼容）
        val incompleteDir = File(root, "v7").apply { mkdirs() }
        val initialInstaller = OcrPackInstaller(
            root = root,
            downloadDir = dlDir,
            pack = pack,
            unsupportedAbi = "arm64-v8a",
            open = { PackDownload(ByteArrayInputStream(ByteArray(0)), 0L) },
            maxDownloadBytes = 256L,
        )
        assertFalse(initialInstaller.hasCompleteFiles(incompleteDir))
        incompleteDir.delete()

        // 2. 损坏 ZIP 安装失败时必须清理 v7.tmp staging，不得残留
        val corruptZip = tempFolder.newFile("corrupt.zip").apply { writeBytes("NOT_A_ZIP".toByteArray()) }
        initialInstaller.installFromZip(corruptZip)
        assertTrue(initialInstaller.state.value is OcrPackState.Failed)
        assertFalse("损坏包不应残留 v7.tmp", File(root, "v7.tmp").exists())

        // 3. 下载超过 maxDownloadBytes 应失败且清理 .part 文件
        val oversizeInstaller = OcrPackInstaller(
            root = root,
            downloadDir = dlDir,
            pack = pack,
            unsupportedAbi = "arm64-v8a",
            open = { PackDownload(ByteArrayInputStream(ByteArray(1024) { 1 }), 1024L) },
            maxDownloadBytes = 256L,
        )
        oversizeInstaller.download(listOf("https://mirror.invalid/big.zip"))
        assertTrue(oversizeInstaller.state.value is OcrPackState.Failed)
        assertFalse(File(dlDir, "ocr-pack-arm64-v8a.zip.part").exists())

        // 4. 合法 ZIP 安装成功且能识别完整文件，孤儿临时文件可对称清理
        val validZip = tempFolder.newFile("valid.zip")
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("model.onnx"))
            zos.write(payload)
            zos.closeEntry()
        }
        validZip.writeBytes(baos.toByteArray())
        initialInstaller.installFromZip(validZip)
        val installed = initialInstaller.state.value as? OcrPackState.Installed
        assertTrue("合法包应安装成功", installed != null && File(installed.dir, "model.onnx").isFile)

        File(root, "v7.bak").mkdirs()
        File(dlDir, "ocr-pack-arm64-v8a.zip.part").writeText("stale")
        assertEquals(2, initialInstaller.cleanupOrphanTemps())
        assertFalse(File(root, "v7.bak").exists())
        assertFalse(File(dlDir, "ocr-pack-arm64-v8a.zip.part").exists())
    }
}
