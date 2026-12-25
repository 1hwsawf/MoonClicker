package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.engine.ReplResult
import com.xaxaxax.moonclicker.engine.ReplStatus
import com.xaxaxax.moonclicker.script.ReplChunk
import com.xaxaxax.moonclicker.script.ReplInfo
import com.xaxaxax.moonclicker.script.ReplLogLine
import com.xaxaxax.moonclicker.script.ReplState
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptMeta
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-B22 端到端契约测试：覆盖 Workbench 文件路由路径边界（`.` 防误删、自重命名保护、
 * 目录移入自身拦截、原子写入、上传体积上限、`/tree` 过滤 `.tmp` 与越界符号链接）
 * 以及 `POST /repl/close-all` 对称批量关闭。
 */
class WorkbenchScriptRoutesSecurityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private class IdleScriptRunner : ScriptRunner {
        override fun isRunning(scriptId: String): Boolean = false
        override suspend fun start(script: Script): ScriptStartOutcome = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int): ScriptStartOutcome = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
    }

    private class FakeReplRunner : ReplRunner {
        private val _state = MutableStateFlow<List<ReplState>>(emptyList())
        override val state: StateFlow<List<ReplState>> = _state
        override val logLines: Flow<ReplLogLine> = emptyFlow()
        override val chunks: Flow<ReplChunk> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
        private var nextId = 1

        override suspend fun open(displayId: Int, scriptId: String?): Result<ReplInfo> {
            val info = ReplInfo(id = "${nextId++}", displayId = displayId, scriptId = scriptId)
            _state.value = _state.value + ReplState(info = info, busy = false)
            return Result.success(info)
        }

        override suspend fun reset(id: String): Result<ReplInfo>? =
            _state.value.find { it.info.id == id }?.let { Result.success(it.info) }

        override suspend fun close(id: String): Boolean {
            val before = _state.value.size
            _state.value = _state.value.filterNot { it.info.id == id }
            return _state.value.size < before
        }

        override suspend fun eval(id: String, code: String, client: String): ReplResult =
            ReplResult(ReplStatus.OK, "")

        override fun interrupt(id: String): Boolean = false
    }

    private fun createScript(root: File, id: String, mainContent: String = "log('ok')\n"): File {
        val dir = File(root, id).apply { mkdirs() }
        File(dir, Script.MAIN_FILE).writeText(mainContent)
        File(dir, Script.META_FILE).writeText(Json.encodeToString(ScriptMeta(uniqueId = id)))
        return dir
    }

    @Test
    fun deleteFileDotAndRenameToDotAreBlockedWithoutDeletingScriptDir() = testApplication {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val scriptDir = createScript(scriptsRoot, "demo", "log('keep')\n")
        val changes = MutableSharedFlow<ScriptFileChange>(extraBufferCapacity = 16)

        application {
            routing {
                scriptRoutes(scriptsRoot, IdleScriptRunner(), changes)
            }
        }

        val delDot = client.delete("/scripts/demo/files/.")
        assertEquals(HttpStatusCode.BadRequest, delDot.status)
        assertTrue(scriptDir.isDirectory)
        assertEquals("log('keep')\n", File(scriptDir, Script.MAIN_FILE).readText())

        val renameToDot = client.post("/scripts/demo/rename") {
            contentType(ContentType.Application.Json)
            setBody("""{"from":"main.lua","to":".","overwrite":true}""")
        }
        assertEquals(HttpStatusCode.BadRequest, renameToDot.status)
        assertTrue(scriptDir.isDirectory)
        assertEquals("log('keep')\n", File(scriptDir, Script.MAIN_FILE).readText())
    }

    @Test
    fun selfRenamePreservesContentAndMovingDirIntoItselfIsRejected() = testApplication {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val scriptDir = createScript(scriptsRoot, "demo", "log('precious')\n")
        val subDir = File(scriptDir, "sub").apply { mkdirs() }
        File(subDir, "helper.lua").writeText("return 1\n")
        val changes = MutableSharedFlow<ScriptFileChange>(extraBufferCapacity = 16)

        application {
            routing {
                scriptRoutes(scriptsRoot, IdleScriptRunner(), changes)
            }
        }

        val selfRename = client.post("/scripts/demo/rename") {
            contentType(ContentType.Application.Json)
            setBody("""{"from":"main.lua","to":"main.lua","overwrite":true}""")
        }
        assertEquals(HttpStatusCode.OK, selfRename.status)
        assertEquals("log('precious')\n", File(scriptDir, Script.MAIN_FILE).readText())

        val moveIntoSelf = client.post("/scripts/demo/rename") {
            contentType(ContentType.Application.Json)
            setBody("""{"from":"sub","to":"sub/nested","overwrite":true}""")
        }
        assertEquals(HttpStatusCode.BadRequest, moveIntoSelf.status)
        assertTrue(File(subDir, "helper.lua").isFile)
    }

    @Test
    fun putFileIsAtomicAndEnforcesUploadLimit() = testApplication {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val scriptDir = createScript(scriptsRoot, "demo", "original\n")
        val changes = MutableSharedFlow<ScriptFileChange>(extraBufferCapacity = 16)

        application {
            routing {
                scriptRoutes(scriptsRoot, IdleScriptRunner(), changes, maxUploadBytes = 16L)
            }
        }

        val okPut = client.put("/scripts/demo/files/main.lua") {
            setBody("updated\n")
        }
        assertEquals(HttpStatusCode.OK, okPut.status)
        assertEquals("updated\n", File(scriptDir, Script.MAIN_FILE).readText())
        assertTrue(scriptDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        val oversized = client.put("/scripts/demo/files/main.lua") {
            setBody("0123456789abcdef_overflow")
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, oversized.status)
        // 拒绝超大上传后既有文件保持完好
        assertEquals("updated\n", File(scriptDir, Script.MAIN_FILE).readText())
    }

    @Test
    fun treeFiltersTempFilesAndEscapingSymlinks() = testApplication {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val scriptDir = createScript(scriptsRoot, "demo", "log('ok')\n")
        File(scriptDir, ".main.lua.abcd1234.tmp").writeText("stale tmp")

        val outsideSecret = tempFolder.newFile("outside_secret.txt").apply { writeText("secret") }
        val symlink = File(scriptDir, "escape.txt")
        Files.createSymbolicLink(symlink.toPath(), outsideSecret.toPath())

        val changes = MutableSharedFlow<ScriptFileChange>(extraBufferCapacity = 16)
        application {
            routing {
                scriptRoutes(scriptsRoot, IdleScriptRunner(), changes)
            }
        }

        val response = client.get("/scripts/demo/tree")
        assertEquals(HttpStatusCode.OK, response.status)
        val entries = Json.decodeFromString<List<ScriptTreeEntry>>(response.bodyAsText())
        val paths = entries.map { it.path }.toSet()
        assertTrue(Script.MAIN_FILE in paths)
        assertFalse(paths.any { it.endsWith(".tmp") })
        assertFalse("escape.txt" in paths)
    }

    @Test
    fun replCloseAllSymmetricallyClosesEverySession() = testApplication {
        val repl = FakeReplRunner()
        application {
            routing {
                replRoutes(repl)
            }
        }

        val r1 = client.post("/repl/open") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":10}""")
        }
        val r2 = client.post("/repl/open") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":11}""")
        }
        assertEquals(HttpStatusCode.OK, r1.status)
        assertEquals(HttpStatusCode.OK, r2.status)
        assertEquals(2, repl.state.value.size)

        val closeAll = client.post("/repl/close-all")
        assertEquals(HttpStatusCode.OK, closeAll.status)
        val payload = Json.decodeFromString<ReplCloseAllResponse>(closeAll.bodyAsText())
        assertEquals(2, payload.closed)
        assertTrue(repl.state.value.isEmpty())
    }
}
