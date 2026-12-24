package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.RemoteFetchResponse
import com.xaxaxax.moonclicker.script.RemoteFetcher
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptRollbackResult
import com.xaxaxax.moonclicker.script.ScriptRollbackSnapshot
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.ScriptSubscription
import com.xaxaxax.moonclicker.script.ScriptSubscriptionManager
import com.xaxaxax.moonclicker.script.TransactionRecoveryRecord
import com.xaxaxax.moonclicker.script.UrlImportSummary
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 远程脚本订阅全生命周期 MCP 契约测试（AUD-B8）：
 * 1. `add_subscription` 支持 `syncNow=false/true`、落盘持久化与 `SUB_ADD` 日志，并拦截非法协议 URL；
 * 2. `remove_subscription` 对称删除订阅、落盘 `SUB_REMOVE` 日志，重复/不存在删除返回结构化错误；
 * 3. `rollback_subscription_script` 拦截 `scriptId` 路径穿越，并能将订阅更新后的脚本回滚至持久化快照；
 * 4. 所有写操作与失败调用均记入 `McpAuditStore` 的 `SUBSCRIPTION` 审计分类。
 */
class WorkbenchSubscriptionMcpTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun stubRunner() = object : ScriptRunner, ScriptStream {
        override fun isRunning(scriptId: String) = false
        override suspend fun start(script: Script) = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
        override val logLines: Flow<ScriptLogLine> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
        override val runningScriptIds: Flow<List<String>> = flowOf(emptyList())
    }

    private fun buildZipBytes(mainLua: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("main.lua"))
            zos.write(mainLua.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun createController(manager: ScriptSubscriptionManager): SubscriptionController =
        object : SubscriptionController {
            override fun listSubscriptions(): List<ScriptSubscription> = manager.subscriptions.value
            override suspend fun syncSubscription(id: String?): UrlImportSummary =
                if (id.isNullOrBlank()) manager.syncAllSubscriptions() else manager.syncSubscription(id)
            override fun recoverInterrupted(): List<TransactionRecoveryRecord> =
                manager.recoverInterruptedUpdates()
            override suspend fun addSubscription(
                name: String,
                url: String,
                syncNow: Boolean,
            ): Pair<ScriptSubscription, UrlImportSummary> =
                manager.addSubscription(name = name, url = url, syncNow = syncNow)
            override fun removeSubscription(id: String): Boolean =
                manager.removeSubscription(id)
            override fun listRollbackSnapshots(scriptId: String?): Map<String, List<ScriptRollbackSnapshot>> =
                if (scriptId.isNullOrBlank()) manager.listAllRollbackSnapshots()
                else mapOf(scriptId to manager.listRollbackSnapshots(scriptId))
            override suspend fun rollbackScript(
                scriptId: String,
                snapshotId: String?,
            ): Result<ScriptRollbackResult> =
                manager.rollbackScript(scriptId = scriptId, snapshotId = snapshotId)
        }

    private suspend fun io.ktor.client.HttpClient.callMcpTool(
        name: String,
        arguments: JsonObject = buildJsonObject {},
    ): Pair<Boolean, String> {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            putJsonObject("params") {
                put("name", name)
                put("arguments", arguments)
            }
        }
        val resp = post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody(payload.toString())
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val result = Json.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!.jsonObject
        val isError = result["isError"]?.jsonPrimitive?.booleanOrNull == true
        val text = result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
        return isError to text
    }

    @Test
    fun addListRemoveSubscription_persistsLogsAndAuditsAndRejectsInvalidUrls() = runTest {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val subFile = File(tempFolder.root, "subscriptions.json")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs"))
        val auditStore = McpAuditStore.forDirectory(tempFolder.newFolder("audit"))

        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Demo Feed</title>
              <entry>
                <title>棋局助手 v1.0.0 [通用]</title>
                <link href="http://192.168.10.5:8080/scripts/1/download" rel="enclosure" type="application/zip" length="128"/>
              </entry>
            </feed>
        """.trimIndent()
        val zipV1 = buildZipBytes("-- v1\nprint('v1')\n")

        val manager = ScriptSubscriptionManager(
            storageFile = subFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { url, _ ->
                when (url) {
                    "https://example.test/scripts/feed.xml" -> RemoteFetchResponse(
                        bytes = atomXml.toByteArray(Charsets.UTF_8)
                    )
                    "https://example.test/scripts/1/download" -> RemoteFetchResponse(
                        bytes = zipV1
                    )
                    else -> error("Unexpected URL: $url")
                }
            },
        )
        val controller = createController(manager)
        val runner = stubRunner()

        testApplication {
            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = runner,
                    logStore = logStore,
                    subscriptionController = controller,
                    auditStore = auditStore,
                )
            }

            // 1. 拒绝危险协议 URL
            val (badErr, badText) = client.callMcpTool(
                "add_subscription",
                buildJsonObject {
                    put("name", "Evil")
                    put("url", "file:///etc/passwd")
                    put("syncNow", false)
                },
            )
            assertTrue("Expected error for file:// scheme, got: $badText", badErr)

            // 2. 新增订阅并立即同步 Atom Feed
            val (addErr, addText) = client.callMcpTool(
                "add_subscription",
                buildJsonObject {
                    put("name", "测试订阅")
                    put("url", "https://example.test/scripts/feed.xml")
                    put("syncNow", true)
                },
            )
            assertFalse("add_subscription should succeed: $addText", addErr)
            assertTrue("Expected synced script in output: $addText", addText.contains("imported="))
            val addedSub = manager.subscriptions.value.first { it.url == "https://example.test/scripts/feed.xml" }

            // 3. list_subscriptions 返回新订阅与持久化 SUB_ADD 日志
            val (listErr, listText) = client.callMcpTool("list_subscriptions")
            assertFalse(listErr)
            assertTrue(listText.contains(addedSub.id))
            assertTrue(listText.contains("SUB_ADD"))

            // 4. 对称删除订阅，并校验重复删除返回错误
            val (rmErr, rmText) = client.callMcpTool(
                "remove_subscription",
                buildJsonObject { put("id", addedSub.id) },
            )
            assertFalse("remove_subscription should succeed: $rmText", rmErr)
            assertTrue(rmText.contains("removed=${addedSub.id}"))
            assertTrue(rmText.contains("SUB_REMOVE"))

            val (rmAgainErr, _) = client.callMcpTool(
                "remove_subscription",
                buildJsonObject { put("id", addedSub.id) },
            )
            assertTrue("Deleting already removed subscription should fail", rmAgainErr)

            // 5. 审计日志落盘校验（SUBSCRIPTION 分类）
            val audits = auditStore.readRecent(limit = 20)
            assertTrue(audits.any { it.tool == "add_subscription" && it.category == "SUBSCRIPTION" && it.success })
            assertTrue(audits.any { it.tool == "add_subscription" && it.category == "SUBSCRIPTION" && !it.success })
            assertTrue(audits.any { it.tool == "remove_subscription" && it.category == "SUBSCRIPTION" && it.success })
        }
    }

    @Test
    fun rollbackSubscriptionScript_restoresPreviousVersionAndBlocksPathTraversal() = runTest {
        val scriptsRoot = tempFolder.newFolder("scripts_rb")
        val subFile = File(tempFolder.root, "subscriptions_rb.json")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs_rb"))
        val auditStore = McpAuditStore.forDirectory(tempFolder.newFolder("audit_rb"))

        // 首次同步导入 v1，二次同步升级到 v2 生成真实回滚快照
        var currentLua = "-- version 1\nprint('old')\n"
        val manifestJson = """{"scripts":[{"id":"chess_bot","name":"ChessBot","url":"https://example.test/chess_bot.lua"}]}"""

        val manager = ScriptSubscriptionManager(
            storageFile = subFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { url, _ ->
                when (url) {
                    "https://example.test/manifest.json" -> RemoteFetchResponse(bytes = manifestJson.toByteArray(Charsets.UTF_8))
                    "https://example.test/chess_bot.lua" -> RemoteFetchResponse(bytes = currentLua.toByteArray(Charsets.UTF_8))
                    else -> error("Unexpected URL: $url")
                }
            },
        )
        val (sub, summary1) = manager.addSubscription(
            name = "ChessFeed",
            url = "https://example.test/manifest.json",
            syncNow = true,
        )
        assertEquals(listOf("chess_bot"), summary1.importedIds)
        val scriptDir = File(scriptsRoot, "chess_bot")
        assertTrue(File(scriptDir, "main.lua").readText().contains("version 1"))

        currentLua = "-- version 2\nprint('new')\n"
        val summary2 = manager.syncSubscription(sub.id)
        assertEquals(listOf("chess_bot"), summary2.importedIds)
        assertTrue(File(scriptDir, "main.lua").readText().contains("version 2"))
        assertTrue(manager.listRollbackSnapshots("chess_bot").isNotEmpty())
        assertTrue(sub.id.isNotBlank())

        val controller = createController(manager)
        val runner = stubRunner()

        testApplication {
            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = runner,
                    logStore = logStore,
                    subscriptionController = controller,
                    auditStore = auditStore,
                )
            }

            // 1. 路径穿越拦截
            val (travErr, _) = client.callMcpTool(
                "rollback_subscription_script",
                buildJsonObject { put("scriptId", "../escape") },
            )
            assertTrue("Path traversal scriptId must be rejected", travErr)

            // 2. list_subscriptions 暴露可用回滚快照摘要
            val (listErr, listText) = client.callMcpTool("list_subscriptions")
            assertFalse(listErr)
            assertTrue("Expected rollbackSnapshots summary: $listText", listText.contains("rollbackSnapshots:"))
            assertTrue(listText.contains("chess_bot:"))

            // 3. 回滚至最新快照 -> 恢复 version 1
            val (rbErr, rbText) = client.callMcpTool(
                "rollback_subscription_script",
                buildJsonObject { put("scriptId", "chess_bot") },
            )
            assertFalse("Rollback should succeed: $rbText", rbErr)
            assertTrue(rbText.contains("restoredSnapshot="))
            assertTrue(File(scriptDir, "main.lua").readText().contains("version 1"))

            // 4. 审计记录核验
            val audits = auditStore.readRecent(limit = 10)
            assertTrue(audits.any { it.tool == "rollback_subscription_script" && it.category == "SUBSCRIPTION" && it.success })
        }
    }
}
