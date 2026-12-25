package com.xaxaxax.moonclicker.script

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * AUD-B28 契约单测：覆盖 ScriptWebSocketClient 握手响应行上限/控制帧协议校验/过期关闭连接回收
 * 与 ScriptFileSystem 自重命名与自拷贝防毁损、目录移入自身拦截、解压超限清理残片、越界符号链接隔离及孤儿清理。
 */
class WebSocketAndFileSystemHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun webSocketRejectsOversizedHandshakeLineAndInvalidControlFrameAndPrunesClosed() {
        // 1. 服务端发送超长握手行（>16KB）应被安全拒绝而非 OOM
        ServerSocket(0).use { badServer ->
            val serverThread = thread {
                runCatching {
                    badServer.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = sock.getOutputStream()
                        out.write("HTTP/1.1 101 Switching Protocols\r\n".toByteArray(StandardCharsets.UTF_8))
                        out.write(("X-Huge: " + "A".repeat(ScriptWebSocketClient.MAX_HANDSHAKE_LINE_BYTES + 256) + "\r\n\r\n").toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                    }
                }
            }
            val client = ScriptWebSocketClient()
            try {
                val res = Json.parseToJsonElement(
                    client.dispatch("connect", "ws://127.0.0.1:${badServer.localPort}/", null, "2000").decodeToString(),
                ).jsonObject
                assertFalse(res["ok"]!!.jsonPrimitive.boolean)
                assertTrue(res["error"]!!.jsonPrimitive.content.contains("超过上限"))
            } finally {
                client.close()
                serverThread.join(2_000)
            }
        }

        // 2. 服务端发送非法分片 PING 控制帧应触发协议错误关闭，且 prune_closed 可对称回收关闭连接
        ServerSocket(0).use { protoServer ->
            val serverThread = thread {
                runCatching {
                    protoServer.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                        var secKey = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.lowercase().startsWith("sec-websocket-key:")) {
                                secKey = line.substringAfter(':').trim()
                            }
                        }
                        val accept = ScriptWebSocketClient.computeAcceptKey(secKey)
                        val out = sock.getOutputStream()
                        out.write(
                            (
                                "HTTP/1.1 101 Switching Protocols\r\n" +
                                    "Upgrade: websocket\r\n" +
                                    "Connection: Upgrade\r\n" +
                                    "Sec-WebSocket-Accept: $accept\r\n\r\n"
                                ).toByteArray(StandardCharsets.UTF_8),
                        )
                        // 发送非法分片 PING 帧：FIN=0, opcode=0x9, len=2
                        out.write(byteArrayOf(0x09, 0x02, 'h'.code.toByte(), 'i'.code.toByte()))
                        out.flush()
                        Thread.sleep(200)
                    }
                }
            }
            val client = ScriptWebSocketClient(maxRetainedClosedConnections = 0)
            try {
                val connRes = Json.parseToJsonElement(
                    client.dispatch("connect", "ws://127.0.0.1:${protoServer.localPort}/ws", null, "2000").decodeToString(),
                ).jsonObject
                assertTrue(connRes["ok"]!!.jsonPrimitive.boolean)
                val id = connRes["data"]!!.jsonObject["id"]!!.jsonPrimitive.content

                // 等待后台读线程检测到非法控制帧并转为 error 状态
                val deadline = System.currentTimeMillis() + 2_000
                var state = "open"
                var lastErr = ""
                while (state == "open" && System.currentTimeMillis() < deadline) {
                    val st = Json.parseToJsonElement(
                        client.dispatch("status", id).decodeToString(),
                    ).jsonObject["data"]!!.jsonObject
                    state = st["state"]!!.jsonPrimitive.content
                    lastErr = st["lastError"]!!.jsonPrimitive.content
                    if (state == "open") Thread.sleep(20)
                }
                assertEquals("error", state)
                assertTrue("应记录控制帧协议错误: $lastErr", lastErr.contains("控制帧"))

                val pruneRes = Json.parseToJsonElement(
                    client.dispatch("prune_closed").decodeToString(),
                ).jsonObject
                assertTrue(pruneRes["ok"]!!.jsonPrimitive.boolean)
                assertEquals(1, pruneRes["data"]!!.jsonObject["prunedCount"]!!.jsonPrimitive.int)

                val listAfter = Json.parseToJsonElement(
                    client.dispatch("list").decodeToString(),
                ).jsonObject["data"]!!.jsonObject["count"]!!.jsonPrimitive.int
                assertEquals(0, listAfter)
            } finally {
                client.close()
                serverThread.join(2_000)
            }
        }
    }

    @Test
    fun fileSystemProtectsSelfRenameSelfCopyMoveIntoSelfSymlinkAndPartialUnzip() {
        val scriptDir = tempFolder.newFolder("fs_hardening")
        val outsideFile = tempFolder.newFile("outside_secret.txt").apply { writeText("TOP_SECRET") }
        val fs = ScriptFileSystem(scriptDir = scriptDir, maxUnzipBytes = 1024L)

        // 1. 自重命名与自拷贝不得删除或截断源文件
        val dataFile = File(scriptDir, "config.txt").apply { writeText("IMPORTANT_DATA") }
        val selfRename = Json.parseToJsonElement(fs.dispatch("rename", "config.txt", "config.txt").decodeToString()).jsonObject
        assertTrue(selfRename["ok"]!!.jsonPrimitive.boolean)
        assertEquals("IMPORTANT_DATA", dataFile.readText())

        val selfCopy = Json.parseToJsonElement(fs.dispatch("copy", "config.txt", "config.txt").decodeToString()).jsonObject
        assertTrue(selfCopy["ok"]!!.jsonPrimitive.boolean)
        assertEquals("IMPORTANT_DATA", dataFile.readText())

        // 2. 禁止将目录移动到自身内部
        File(scriptDir, "dirA").mkdirs()
        val moveIntoSelf = Json.parseToJsonElement(fs.dispatch("rename", "dirA", "dirA/sub").decodeToString()).jsonObject
        assertFalse(moveIntoSelf["ok"]!!.jsonPrimitive.boolean)
        assertTrue(moveIntoSelf["error"]!!.jsonPrimitive.content.contains("into itself"))

        // 3. 越界符号链接在 list 与 zip 中应被过滤，不得泄露外部文件
        val linkPath = File(scriptDir, "escape_link.txt").toPath()
        Files.createSymbolicLink(linkPath, outsideFile.toPath())
        val listRes = Json.parseToJsonElement(fs.dispatch("list", ".").decodeToString()).jsonObject
        val names = listRes["entries"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertFalse("list 不应暴露越界符号链接", "escape_link.txt" in names)

        // 4. 解压超限时应自动清理写了一半的目标残片文件
        val bombZip = File(scriptDir, "big.zip")
        ZipOutputStream(bombZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("half.bin"))
            zos.write(ByteArray(4096) { 0x55 })
            zos.closeEntry()
        }
        val unzipRes = Json.parseToJsonElement(fs.dispatch("unzip", "big.zip", "out").decodeToString()).jsonObject
        assertFalse(unzipRes["ok"]!!.jsonPrimitive.boolean)
        assertFalse("解压超限后不应残留半截文件", File(scriptDir, "out/half.bin").exists())

        // 5. 孤儿 .tmp 清理
        val orphan = File(scriptDir, ".config.txt.12345.tmp").apply { writeText("orphan") }
        assertEquals(1, fs.cleanupOrphanTemps())
        assertFalse(orphan.exists())
    }
}
