package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.workbench.ScriptRunner
import com.xaxaxax.moonclicker.workbench.ScriptStream
import com.xaxaxax.moonclicker.workbench.workbenchModule
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LuaSyntaxCheckerContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `accepts full Lua 5_4 language constructs including attributes, goto, bitwise, long strings and BOM`() {
        val source = "\uFEFF#!/usr/bin/env lua\n" + """
            --[==[
                Multi-level long comment with ]=] inside
            ]==]
            local MAX <const> = 0x10p2
            local t = { a = 1, ["b"] = 2; 3, [1 + 1] = "ok" }
            local function helper(x, ...)
                local args = { ... }
                local mask = ((x & 0xFF) | (1 << 3)) ~ (0xF0 >> 1)
                local q = mask // 2
                if q > 0 then
                    goto done
                elseif q == 0 then
                    return nil
                else
                    for i = 1, 10, 2 do
                        if i == 5 then break end
                    end
                end
                ::done::
                local s = [=[raw "quoted" 'text' \n]=]
                local n = 0
                repeat
                    n = n + 1
                until n >= #args
                return s .. tostring(q)
            end
            for k, v in pairs(t) do
                log(k, v)
            end
            helper(12, "a", "b")
            log "shorthand string call"
            log { x = 1, y = 2 }
        """.trimIndent()

        val result = LuaSyntaxChecker.checkSource(source, "complex.lua")
        assertTrue("Expected Valid but got: $result", result is LuaSyntaxResult.Valid)
    }

    @Test
    fun `accepts all bundled example scripts in repository`() {
        val candidates = listOf(File("../examples"), File("examples"))
        val examplesDir = candidates.firstOrNull { it.isDirectory } ?: return
        val luaFiles = examplesDir.walkTopDown().filter { it.isFile && it.extension == "lua" }.toList()
        assertTrue("Expected bundled example .lua files", luaFiles.isNotEmpty())
        for (file in luaFiles) {
            val res = LuaSyntaxChecker.checkFile(file, file.path)
            assertTrue("Bundled example failed syntax check: $res", res is LuaSyntaxResult.Valid)
        }
    }

    @Test
    fun `detects syntax errors with accurate line numbers`() {
        val missingEnd = LuaSyntaxChecker.checkSource(
            """
            local x = 1
            if x == 1 then
                log("missing end")
            """.trimIndent(),
            "main.lua",
        ) as LuaSyntaxResult.Invalid
        assertTrue(missingEnd.firstError.message.contains("第 2 行"))

        val unterminatedStr = LuaSyntaxChecker.checkSource(
            """
            local a = 1
            local b = 2
            local s = "oops
            log(s)
            """.trimIndent(),
            "main.lua",
        ) as LuaSyntaxResult.Invalid
        assertEquals(3, unterminatedStr.firstError.line)

        val missingThen = LuaSyntaxChecker.checkSource(
            """
            local x = 1
            if x > 0
                log(x)
            end
            """.trimIndent(),
            "main.lua",
        ) as LuaSyntaxResult.Invalid
        assertEquals(3, missingThen.firstError.line)

        val unterminatedComment = LuaSyntaxChecker.checkSource(
            """
            local a = 1
            --[[ unterminated
            log(a)
            """.trimIndent(),
            "main.lua",
        ) as LuaSyntaxResult.Invalid
        assertEquals(2, unterminatedComment.firstError.line)

        val badExpr = LuaSyntaxChecker.checkSource(
            """
            local a = 1 +
            """.trimIndent(),
            "main.lua",
        ) as LuaSyntaxResult.Invalid
        assertEquals(1, badExpr.firstError.line)
    }

    @Test
    fun `ScriptArchive import rejects broken main_lua and helper lua without leaving staging residue`() {
        val root = tempFolder.newFolder("scripts_root")

        val badMainZip = zipOf(
            "main.lua" to "local x = 1\nif x == 1 then\n  log('no end')\n",
        )
        val res1 = ScriptArchive.import(ByteArrayInputStream(badMainZip), root, "bad_main.zip")
        assertTrue("Expected Failed, got $res1", res1 is ScriptArchive.ImportResult.Failed)
        val reason1 = (res1 as ScriptArchive.ImportResult.Failed).reason
        assertTrue("Should mention main.lua: $reason1", reason1.contains("main.lua:"))
        assertEquals("Root must remain empty after rejected import", 0, root.listFiles()?.size ?: 0)

        val badHelperZip = zipOf(
            "main.lua" to "require('lib.helper')\n",
            "lib/helper.lua" to "local M = {}\nfunction M.run(\n  return 1\nend\n",
        )
        val res2 = ScriptArchive.import(ByteArrayInputStream(badHelperZip), root, "bad_helper.zip")
        assertTrue("Expected Failed, got $res2", res2 is ScriptArchive.ImportResult.Failed)
        val reason2 = (res2 as ScriptArchive.ImportResult.Failed).reason
        assertTrue("Should mention lib/helper.lua: $reason2", reason2.contains("lib/helper.lua:"))
        assertEquals("Root must remain empty after rejected helper import", 0, root.listFiles()?.size ?: 0)
    }

    @Test
    fun `MCP push_and_run_script blocks broken Lua before overwriting existing script and logs event`() = testApplication {
        val scriptsRoot = tempFolder.newFolder("mcp_scripts")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("mcp_logs"))
        val existingDir = File(scriptsRoot, "demo").apply { mkdirs() }
        File(existingDir, "script.json").writeText("""{"uniqueId":"demo","name":"Demo"}""")
        File(existingDir, "main.lua").writeText("log('working_v1')")

        val fakeRunner = object : ScriptRunner {
            override fun isRunning(scriptId: String) = false
            override suspend fun start(script: Script) = ScriptStartOutcome.Started
            override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
            override suspend fun stop(scriptId: String?) = Unit
        }
        val fakeStream = object : ScriptStream {
            override val logLines: Flow<ScriptLogLine> = emptyFlow()
            override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
            override val runningScriptIds: Flow<List<String>> = emptyFlow()
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = fakeRunner,
                scriptStream = fakeStream,
                logStore = logStore,
            )
        }

        val brokenCode = "local x = 1\\nif x == 1 then\\n  log('unclosed')"
        val resp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody(
                """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"push_and_run_script","arguments":{"scriptId":"demo","code":"$brokenCode","run":true}}}""",
            )
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val body = resp.bodyAsText()
        assertTrue("Expected isError response with syntax message: $body", body.contains("Lua syntax pre-check failed"))
        assertTrue("Expected main.lua reference in error: $body", body.contains("main.lua:"))
        // Existing working script must NOT be overwritten
        assertEquals("log('working_v1')", File(existingDir, "main.lua").readText())
        // PersistentLogStore recorded the interception
        assertTrue(logStore.readLines("demo", 20).any { it.contains("[SYNTAX_PRECHECK]") })
    }
}
