package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.backend.ChannelFailoverController
import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.core.CrashReportKind
import com.xaxaxax.moonclicker.core.CustomComponentManager
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import com.xaxaxax.moonclicker.engine.ReplStatus
import com.xaxaxax.moonclicker.overlay.FloatingScreenshotStore
import com.xaxaxax.moonclicker.overlay.OverlayMirrorCoordinator
import com.xaxaxax.moonclicker.permission.SystemHealthFormatter
import com.xaxaxax.moonclicker.permission.SystemHealthService
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.CronExpression
import com.xaxaxax.moonclicker.script.BootAutoStartCoordinator
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.RunExitReason
import com.xaxaxax.moonclicker.script.ScriptRunHistoryFormatter
import com.xaxaxax.moonclicker.script.ScheduleController
import com.xaxaxax.moonclicker.script.ScheduleConflictPolicy
import com.xaxaxax.moonclicker.script.ScheduleMode
import com.xaxaxax.moonclicker.script.PngCropper
import com.xaxaxax.moonclicker.script.SafePath
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.LuaSyntaxChecker
import com.xaxaxax.moonclicker.script.LuaSyntaxResult
import com.xaxaxax.moonclicker.script.ScriptAssetRepository
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.vision.DisplayCalibrationCoordinator
import com.xaxaxax.moonclicker.vision.DisplayCoordinateGeometry
import com.xaxaxax.moonclicker.vision.MultiColorVerifier
import java.util.UUID
import com.xaxaxax.moonclicker.vision.DisplayGeometrySnapshot
import com.xaxaxax.moonclicker.vision.MultiScalePlanHelper
import com.xaxaxax.moonclicker.script.ScriptSchedule
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.ScriptSubscriptionManager
import com.xaxaxax.moonclicker.script.ScriptVariable
import com.xaxaxax.moonclicker.script.ScriptVariableRepository
import com.xaxaxax.moonclicker.script.VarRuleType
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import java.io.File
import java.util.Base64
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * MCP server（Streamable HTTP，stateless）：`POST /mcp` 收一則 JSON-RPC 訊息，回 `application/json`。
 * 不開 SSE 串流，所以 `GET /mcp` 回 405。驗證沿用 Workbench token（`Authorization: Bearer`）。
 */
fun Route.mcpRoutes(
    scope: CoroutineScope,
    scriptsRoot: File,
    scriptRunner: ScriptRunner,
    scriptStream: ScriptStream,
    displaySource: DisplaySource,
    repl: ReplRunner?,
    serverVersion: String,
    floatingScreenshots: FloatingScreenshotStore? = null,
    logStore: PersistentLogStore? = null,
    scheduleController: ScheduleController? = null,
    channelHealthController: ChannelHealthController? = null,
    displayReclaimController: DisplayReclaimController? = null,
    subscriptionController: SubscriptionController? = null,
    overlayStateController: OverlayStateController? = null,
    systemHealthController: SystemHealthController? = null,
    runHistoryController: ScriptRunHistoryController? = null,
    crashReportController: CrashReportController? = null,
    displayPreflightController: DisplayPreflightController? = null,
    auditStore: McpAuditStore? = null,
    calibrationCoordinator: DisplayCalibrationCoordinator? = null,
    bootAutoStartController: BootAutoStartController? = null,
    extensionsController: ExtensionsController? = null,
    onScriptSourceChanged: (String) -> Unit = {},
    onTemplateChanged: (scriptId: String, templateName: String, kind: ScriptFileChangeKind) -> Unit = { _, _, _ -> },
) {
    val tools = McpTools(scope, scriptsRoot, scriptRunner, scriptStream, displaySource, repl, floatingScreenshots, logStore, scheduleController, channelHealthController, displayReclaimController, subscriptionController, overlayStateController, systemHealthController, runHistoryController, crashReportController, displayPreflightController, auditStore, calibrationCoordinator, bootAutoStartController, extensionsController, onScriptSourceChanged, onTemplateChanged)

    get("/mcp") {
        call.respondText("SSE stream not supported", status = HttpStatusCode.MethodNotAllowed)
    }

    post("/mcp") {
        val message = runCatching { Json.parseToJsonElement(call.receiveText()) }.getOrNull() as? JsonObject
        if (message == null) {
            call.respondJson(rpcError(JsonNull, PARSE_ERROR, "Expected a single JSON-RPC message"))
            return@post
        }
        val id = message["id"]
        val method = (message["method"] as? JsonPrimitive)?.contentOrNull
        // 沒有 id 的是 notification 或 client 的 response，不用回。
        if (id == null || id is JsonNull || method == null) {
            call.respond(HttpStatusCode.Accepted)
            return@post
        }
        val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
        val response = when (method) {
            "initialize" -> rpcResult(id, initializeResult(params, serverVersion))
            "ping" -> rpcResult(id, JsonObject(emptyMap()))
            "tools/list" -> rpcResult(id, buildJsonObject { put("tools", tools.definitions) })
            "tools/call" -> {
                val name = (params["name"] as? JsonPrimitive)?.contentOrNull
                val args = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                if (name == null || !tools.has(name)) {
                    rpcError(id, INVALID_PARAMS, "Unknown tool: $name")
                } else {
                    rpcResult(id, tools.call(name, args))
                }
            }
            else -> rpcError(id, METHOD_NOT_FOUND, "Method not found: $method")
        }
        call.respondJson(response)
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.respondJson(body: JsonElement) =
    respondText(body.toString(), ContentType.Application.Json)

/** 支援的 MCP 協定版本，新的在前。client 要求的版本在清單裡就照用，否則回最新的。 */
internal val MCP_PROTOCOL_VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

private fun initializeResult(params: JsonObject, serverVersion: String) = buildJsonObject {
    val requested = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
    put("protocolVersion", requested?.takeIf { it in MCP_PROTOCOL_VERSIONS } ?: MCP_PROTOCOL_VERSIONS.first())
    putJsonObject("capabilities") { putJsonObject("tools") {} }
    putJsonObject("serverInfo") {
        put("name", "moonclicker")
        put("version", serverVersion)
    }
    put("instructions", MCP_INSTRUCTIONS)
}

private val MCP_INSTRUCTIONS = """
    Controls an Android device running MoonClicker. Coordinates are display pixels in the display's logical space; ids come from list_displays (0 is the physical screen).
    Prefer view_tree to locate elements and tap their @x,y centers; use screenshot when the tree lacks the information.
    repl_eval runs Lua with the MoonClicker script API (input, vision, ocr, ui, app, data, log); see https://github.com/kuomartin/MoonClicker/blob/master/docs/lua-api.md.
    Use list_script_assets, get_script_asset, save_script_template, crop_script_template, delete_script_template, and cleanup_orphan_templates to inspect, crop from live display, save, delete, or clean up orphan script templates (supports script://<scriptId>/<path> URIs and templates.json ROIs).
    Use script_logs to read persisted script logs (with optional keyword filter), get_script_schedule / set_script_schedule / remove_script_schedule to manage symmetric scheduled start/stop/maxDuration rules, and get_script_variables / set_script_variable / remove_script_variable to inspect and tune script @var parameters.
    Call get_health_status before remote automation to inspect active work mode, Shizuku/Root/Accessibility channel readiness, permissions, and battery/thermal protection state.
    Use verify_multi_color to test multi-point color specs against a live display screenshot or script:// asset, preflight_display to verify display/mirror/Surface readiness, read_script_source / push_and_run_script to inspect or hot-push and run Lua scripts, and get_boot_autostart / set_boot_autostart / cancel_boot_autostart to manage boot auto-start config and network-gated script launch.
""".trimIndent()

private fun rpcResult(id: JsonElement, result: JsonElement) = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    put("result", result)
}

private fun rpcError(id: JsonElement, code: Int, message: String) = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    putJsonObject("error") {
        put("code", code)
        put("message", message)
    }
}

private const val PARSE_ERROR = -32700
private const val METHOD_NOT_FOUND = -32601
private const val INVALID_PARAMS = -32602

/** 工具的錯誤（參數不對、裝置端失敗）以 `isError` 回給模型，不是 JSON-RPC error。 */
private class ToolError(message: String) : Exception(message)

private class McpTools(
    scope: CoroutineScope,
    private val scriptsRoot: File,
    private val scriptRunner: ScriptRunner,
    scriptStream: ScriptStream,
    private val displaySource: DisplaySource,
    private val repl: ReplRunner?,
    private val floatingScreenshots: FloatingScreenshotStore? = null,
    private val logStore: PersistentLogStore? = null,
    private val scheduleController: ScheduleController? = null,
    private val channelHealthController: ChannelHealthController? = null,
    private val displayReclaimController: DisplayReclaimController? = null,
    private val subscriptionController: SubscriptionController? = null,
    private val overlayStateController: OverlayStateController? = null,
    private val systemHealthController: SystemHealthController? = null,
    private val runHistoryController: ScriptRunHistoryController? = null,
    private val crashReportController: CrashReportController? = null,
    private val displayPreflightController: DisplayPreflightController? = null,
    private val auditStore: McpAuditStore? = null,
    private val calibrationCoordinator: DisplayCalibrationCoordinator? = null,
    private val bootAutoStartController: BootAutoStartController? = null,
    private val extensionsController: ExtensionsController? = null,
    private val onScriptSourceChanged: (String) -> Unit = {},
    private val onTemplateChanged: (scriptId: String, templateName: String, kind: ScriptFileChangeKind) -> Unit = { _, _, _ -> },
) {
    private class Tool(val definition: JsonObject, val run: suspend (JsonObject) -> JsonObject)

    private val tools = LinkedHashMap<String, Tool>()

    /** MCP 自己開的 REPL，每個顯示器一個。被別人關掉時下次 eval 重開。 */
    private val replIds = HashMap<Int, String>()
    private val replLock = Mutex()

    /** 每支腳本最近的 log，從 server 啟動開始收。 */
    private val logs = HashMap<String, ArrayDeque<String>>()

    init {
        scope.launch {
            scriptStream.logLines.collect { line ->
                synchronized(logs) {
                    val buffer = logs.getOrPut(line.scriptId) { ArrayDeque() }
                    buffer.addLast(line.line)
                    while (buffer.size > MAX_LOG_LINES) buffer.removeFirst()
                }
            }
        }

        tool("list_displays", "List displays with their ids and logical sizes.") { _ ->
            val displays = displaySource.getDisplays() ?: throw ToolError("MoonClicker service is not connected")
            text(displays.joinToString("\n") { d ->
                "${d.id}: ${d.name} ${d.width}x${d.height}" +
                    (if (d.isVirtual) " virtual" else "") + (if (d.isMirrorActive) "" else " (mirror off)")
            })
        }

        tool(
            "screenshot",
            "Capture a display as PNG. The image may be scaled down; tap coordinates use display pixels, as the text says.",
            { int("displayId", "Display id from list_displays.", required = true) },
        ) { args ->
            val displayId = args.requireInt("displayId")
            val shot = displaySource.screenshot(displayId, SCREENSHOT_MAX_EDGE).toolResult()
            content(
                textItem(
                    "Display $displayId is ${shot.width}x${shot.height}; image is ${shot.imageWidth}x${shot.imageHeight}" +
                        if (shot.imageWidth != shot.width) " (multiply image coordinates by %.3f).".format(shot.width.toDouble() / shot.imageWidth) else ".",
                ),
                buildJsonObject {
                    put("type", "image")
                    put("data", Base64.getEncoder().encodeToString(shot.png))
                    put("mimeType", "image/png")
                },
            )
        }

        tool(
            "view_tree",
            "Read the accessibility view tree of a display (Android 11+), top-most window first. Each line is one element: class, \"text\", desc, id, @centerX,centerY and state flags.",
            {
                int("displayId", "Display id from list_displays.", required = true)
                bool("raw", "Return the full JSON (every node, bounds and flag) instead of the compact text.")
            },
        ) { args ->
            val json = displaySource.viewTree(args.requireInt("displayId")).toolResult()
            text(if (args.bool("raw") == true) json else compactViewTree(json))
        }

        tool(
            "tap",
            "Tap at a point in display pixels.",
            {
                int("displayId", "Display id from list_displays.", required = true)
                int("x", "X in display pixels.", required = true)
                int("y", "Y in display pixels.", required = true)
                int("durationMs", "How long to hold, default 50. Use 600 or more for a long press.")
            },
        ) { args ->
            val x = args.requireInt("x")
            val y = args.requireInt("y")
            displaySource.touch(args.requireInt("displayId"), intArrayOf(x, y, x, y), args.duration(50)).toolResult()
            text("Tapped ($x, $y)")
        }

        tool(
            "swipe",
            "Swipe in a straight line between two points in display pixels.",
            {
                int("displayId", "Display id from list_displays.", required = true)
                int("x1", "Start X.", required = true)
                int("y1", "Start Y.", required = true)
                int("x2", "End X.", required = true)
                int("y2", "End Y.", required = true)
                int("durationMs", "Duration, default 300.")
            },
        ) { args ->
            val points = intArrayOf(args.requireInt("x1"), args.requireInt("y1"), args.requireInt("x2"), args.requireInt("y2"))
            displaySource.touch(args.requireInt("displayId"), points, args.duration(300)).toolResult()
            text("Swiped (${points[0]}, ${points[1]}) to (${points[2]}, ${points[3]})")
        }

        if (repl != null) {
            tool(
                "repl_eval",
                "Run Lua in a persistent REPL bound to a display, with the MoonClicker script API. Globals persist between calls; locals do not. Returns log() output and the returned values.",
                {
                    string("code", "Lua code.", required = true)
                    int("displayId", "Display the REPL targets for input and vision, default 0.")
                    int("timeoutMs", "Interrupt the code after this long, default 30000.")
                },
            ) { args -> evalInRepl(args) }

            tool(
                "repl_reset",
                "Clear the globals of the REPL bound to a display.",
                { int("displayId", "Display id, default 0.") },
            ) { args ->
                val displayId = args.int("displayId") ?: 0
                val id = replLock.withLock { replIds[displayId] }
                if (id == null || repl.reset(id)?.isSuccess != true) {
                    replLock.withLock { replIds.remove(displayId) }
                }
                text("REPL for display $displayId reset")
            }
        }

        tool("list_scripts", "List scripts on the device and whether they are running.") { _ ->
            val scripts = ScriptStore.scan(scriptsRoot)
            text(
                scripts.joinToString("\n") { s ->
                    "${s.id}: ${s.name}" + if (scriptRunner.isRunning(s.id)) " (running)" else ""
                }.ifEmpty { "No scripts" },
            )
        }

        tool(
            "start_script",
            "Start a script by id. Use script_logs to follow it.",
            { string("scriptId", "Script id from list_scripts.", required = true) },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val script = ScriptStore.scan(scriptsRoot).find { it.id == scriptId } ?: throw ToolError("Script not found: $scriptId")
            when (val outcome = scriptRunner.start(script)) {
                ScriptStartOutcome.Started -> text("Started $scriptId")
                ScriptStartOutcome.AlreadyRunning -> throw ToolError("$scriptId is already running")
                is ScriptStartOutcome.DisplayBusy -> throw ToolError("Display ${outcome.displayId} is running ${outcome.scriptId}")
                is ScriptStartOutcome.Failed -> throw ToolError(outcome.message)
            }
        }

        tool(
            "stop_script",
            "Stop a script, or every script when scriptId is omitted.",
            { string("scriptId", "Script id; omit to stop all.") },
        ) { args ->
            val scriptId = args.string("scriptId")
            scriptRunner.stop(scriptId)
            text(if (scriptId == null) "Stopped all scripts" else "Stopped $scriptId")
        }

        tool(
            "pause_script",
            "Pause a running script, or all running scripts when scriptId is omitted.",
            { string("scriptId", "Script id; omit to pause all.") },
        ) { args ->
            val scriptId = args.string("scriptId")
            scriptRunner.pause(scriptId)
            text(if (scriptId == null) "Paused all running scripts" else "Paused $scriptId")
        }

        tool(
            "resume_script",
            "Resume a paused script, or all paused scripts when scriptId is omitted.",
            { string("scriptId", "Script id; omit to resume all.") },
        ) { args ->
            val scriptId = args.string("scriptId")
            scriptRunner.resume(scriptId)
            text(if (scriptId == null) "Resumed all paused scripts" else "Resumed $scriptId")
        }

        tool(
            "read_script_source",
            "Read UTF-8 source text of a script file (default main.lua). Path is sandboxed via SafePath.",
            {
                string("scriptId", "Script id from list_scripts.", required = true)
                string("path", "Relative file path inside the script directory (default 'main.lua').")
            },
        ) { args ->
            val scriptId = args.requireString("scriptId").trim().takeIf { it.isNotEmpty() && "/" !in it && "\\" !in it && it != "." && it != ".." && !it.contains("..") }
                ?: throw ToolError("Invalid scriptId (path traversal or illegal characters)")
            val relPath = args.string("path")?.trim()?.ifBlank { Script.MAIN_FILE } ?: Script.MAIN_FILE
            val scriptDir = File(scriptsRoot, scriptId)
            if (!scriptDir.isDirectory) throw ToolError("Script not found: $scriptId")
            val target = SafePath.resolve(scriptDir, relPath)
                ?: throw ToolError("Invalid relative path (path traversal blocked): $relPath")
            if (!target.isFile) throw ToolError("File not found: $scriptId/$relPath")
            if (target.length() > MAX_SCRIPT_SOURCE_BYTES) {
                throw ToolError("File too large to read as source (${target.length()}B > ${MAX_SCRIPT_SOURCE_BYTES}B)")
            }
            text(target.readText(Charsets.UTF_8))
        }

        tool(
            "push_and_run_script",
            "Hot-push Lua source code to a script's main.lua (creating script.json if new) and optionally restart & run it immediately.",
            {
                string("scriptId", "Target script directory id (no slashes or '..').", required = true)
                string("code", "Complete Lua source code to write to main.lua.", required = true)
                string("name", "Display name for script.json when creating a new script (defaults to scriptId).")
                bool("run", "Start the script immediately after pushing (default true).")
                bool("restartIfRunning", "If script is already running and run=true, stop it first before restarting (default true).")
            },
        ) { args ->
            val scriptId = args.requireString("scriptId").trim().takeIf { it.isNotEmpty() && "/" !in it && "\\" !in it && it != "." && it != ".." && !it.contains("..") }
                ?: throw ToolError("Invalid scriptId (path traversal or illegal characters)")
            val code = args.requireString("code")
            if (code.toByteArray(Charsets.UTF_8).size > MAX_SCRIPT_SOURCE_BYTES) {
                throw ToolError("Lua source exceeds limit (${MAX_SCRIPT_SOURCE_BYTES}B)")
            }
            val syntaxResult = LuaSyntaxChecker.checkSource(code, Script.MAIN_FILE)
            if (syntaxResult is LuaSyntaxResult.Invalid) {
                logStore?.appendSystem(scriptId, "SYNTAX_PRECHECK", "MCP 推送被拦截: ${syntaxResult.formatSummary()}")
                throw ToolError("Lua syntax pre-check failed: ${syntaxResult.formatSummary()}")
            }
            val displayName = args.string("name")?.trim()?.ifBlank { scriptId } ?: scriptId
            val shouldRun = args.bool("run") ?: true
            val restartIfRunning = args.bool("restartIfRunning") ?: true

            scriptsRoot.mkdirs()
            val scriptDir = SafePath.resolve(scriptsRoot, scriptId)
                ?: throw ToolError("Invalid scriptId path: $scriptId")
            val createdNew = !scriptDir.isDirectory
            scriptDir.mkdirs()

            val manifestFile = File(scriptDir, "script.json")
            if (!manifestFile.isFile) {
                val manifest = buildJsonObject {
                    put("uniqueId", UUID.randomUUID().toString())
                    put("name", displayName)
                }
                manifestFile.writeText(manifest.toString() + "\n", Charsets.UTF_8)
            }

            val mainFile = File(scriptDir, Script.MAIN_FILE)
            val tmpFile = File(scriptDir, "${Script.MAIN_FILE}.tmp")
            tmpFile.writeText(code, Charsets.UTF_8)
            if (!tmpFile.renameTo(mainFile)) {
                mainFile.writeText(code, Charsets.UTF_8)
                tmpFile.delete()
            }
            onScriptSourceChanged(scriptId)
            logStore?.appendSystem(
                scriptId,
                "HOT_PUSH",
                "MCP 热推脚本 main.lua (${code.length} chars, createdNew=$createdNew, run=$shouldRun)",
            )

            if (!shouldRun) {
                return@tool text("Pushed $scriptId/main.lua (${code.length} chars, createdNew=$createdNew, run=false)")
            }

            val script = ScriptStore.scan(scriptsRoot).find { it.id == scriptId }
                ?: throw ToolError("Failed to reload script after push: $scriptId")
            var restarted = false
            if (scriptRunner.isRunning(scriptId)) {
                if (!restartIfRunning) {
                    throw ToolError("$scriptId is already running (pass restartIfRunning=true to restart)")
                }
                scriptRunner.stop(scriptId)
                restarted = true
            }
            when (val outcome = scriptRunner.start(script)) {
                ScriptStartOutcome.Started ->
                    text("Pushed and started $scriptId (${code.length} chars, createdNew=$createdNew, restarted=$restarted)")
                ScriptStartOutcome.AlreadyRunning ->
                    throw ToolError("$scriptId is still running after stop request")
                is ScriptStartOutcome.DisplayBusy ->
                    throw ToolError("Display ${outcome.displayId} is running ${outcome.scriptId}")
                is ScriptStartOutcome.Failed ->
                    throw ToolError("Pushed $scriptId/main.lua but start failed: ${outcome.message}")
            }
        }

        tool(
            "verify_multi_color",
            "Verify a multi-point color spec (Damoyun/Anjian syntax) against a live display screenshot or a script:// asset PNG.",
            {
                string("firstColor", "Base color hex or bias spec, e.g. '0xFF3300' or '#FF3300-#101010'.", required = true)
                string("offsets", "Optional multi-point offsets: 'dx|dy|0xRRGGBB,dx2|dy2|#RRGGBB-#101010|tol'.")
                int("displayId", "Live display id to capture (default 0; ignored when uri is provided).")
                string("uri", "Optional script asset URI (script://<scriptId>/<path>) to verify offline instead of live display.")
                int("tolerance", "Default per-channel tolerance 0..255 (default 16).")
                int("x", "Optional logical ROI left X.")
                int("y", "Optional logical ROI top Y.")
                int("w", "Optional logical ROI width (>0).")
                int("h", "Optional logical ROI height (>0).")
            },
        ) { args ->
            val firstColor = args.requireString("firstColor")
            val offsets = args.string("offsets")
            val tolerance = (args.int("tolerance") ?: 16).coerceIn(0, 255)
            val rx = args.int("x")
            val ry = args.int("y")
            val rw = args.int("w")
            val rh = args.int("h")
            val roi = if (rx != null || ry != null || rw != null || rh != null) {
                if (rx == null || ry == null || rw == null || rh == null) {
                    throw ToolError("ROI requires all four parameters: x, y, w, h")
                }
                TemplateRoi(rx, ry, rw, rh)
            } else {
                null
            }

            val uri = args.string("uri")?.takeIf { it.isNotBlank() }
            val pngBytes: ByteArray
            val logicalW: Int?
            val logicalH: Int?
            val sourceLabel: String
            if (uri != null) {
                val (scriptId, relPath) = ScriptAssetRepository.parseUri(uri)
                    ?: throw ToolError("Invalid script asset URI: $uri")
                val asset = ScriptAssetRepository.readAsset(scriptsRoot, scriptId, relPath).toolResult()
                pngBytes = asset.bytes
                logicalW = null
                logicalH = null
                sourceLabel = asset.info.uri
            } else {
                val displayId = args.int("displayId") ?: 0
                val shot = displaySource.screenshot(displayId, SCREENSHOT_MAX_EDGE).toolResult()
                pngBytes = shot.png
                logicalW = shot.width
                logicalH = shot.height
                sourceLabel = "display#$displayId"
            }

            val res = MultiColorVerifier.verifyPng(
                pngBytes = pngBytes,
                firstColorRaw = firstColor,
                offsetsRaw = offsets,
                tolerance = tolerance,
                logicalWidth = logicalW,
                logicalHeight = logicalH,
                roi = roi,
            ).toolResult()

            val report = buildString {
                appendLine("source=$sourceLabel")
                appendLine("found=${res.found}")
                if (res.found) {
                    appendLine("matched=(${res.matchedX},${res.matchedY})")
                    appendLine("maxChannelDelta=${res.maxChannelDelta}")
                }
                appendLine("logicalSize=${res.logicalWidth}x${res.logicalHeight} imageSize=${res.imageWidth}x${res.imageHeight} elapsedMs=${res.elapsedMs}")
                if (res.samples.isNotEmpty()) {
                    appendLine("samples:")
                    res.samples.forEach { sample ->
                        appendLine("  (${sample.dx},${sample.dy}) expected=${sample.expectedHex} actual=${sample.actualHex} delta=${sample.delta}")
                    }
                }
                append("lua=${res.luaSnippet}")
            }
            text(report)
        }

        if (floatingScreenshots != null) {
            tool(
                "list_floating_screenshots",
                "List screenshots captured via the on-device floating control widget (newest first).",
            ) { _ ->
                val list = floatingScreenshots.list()
                if (list.isEmpty()) {
                    text("No floating screenshots captured yet.")
                } else {
                    text(list.joinToString("\n") { s ->
                        "${s.id}: display=${s.displayId} ${s.width}x${s.height} (img ${s.imageWidth}x${s.imageHeight}) ts=${s.timestampMs} path=${s.filePath}"
                    })
                }
            }

            tool(
                "get_floating_screenshot",
                "Fetch the latest (or specific id) PNG screenshot captured via the phone floating control widget.",
                { string("id", "Optional screenshot id from list_floating_screenshots; omit for latest.") },
            ) { args ->
                val id = args.string("id")
                val shot = if (id != null) floatingScreenshots.getById(id) else floatingScreenshots.latest()
                if (shot == null) {
                    throw ToolError(if (id != null) "Floating screenshot not found: $id" else "No floating screenshot captured yet")
                }
                content(
                    textItem(
                        "Floating screenshot ${shot.id} on display ${shot.displayId} (${shot.width}x${shot.height}, image ${shot.imageWidth}x${shot.imageHeight}, saved at ${shot.filePath})"
                    ),
                    buildJsonObject {
                        put("type", "image")
                        put("data", Base64.getEncoder().encodeToString(shot.png))
                        put("mimeType", "image/png")
                    },
                )
            }
        }

        tool(
            "list_script_assets",
            "List image/template assets stored inside a script directory with script:// URIs and templates.json ROIs.",
            { string("scriptId", "Script id from list_scripts.", required = true) },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val assets = ScriptAssetRepository.listAssets(scriptsRoot, scriptId).toolResult()
            if (assets.isEmpty()) {
                text("No image assets in script $scriptId")
            } else {
                text(assets.joinToString("\n") { a ->
                    val roiPart = a.roi?.let { " roi=(${it.x},${it.y},${it.w}x${it.h})" } ?: ""
                    "${a.relativePath} | uri=${a.uri} | ${a.mimeType} | ${a.sizeBytes}B$roiPart"
                })
            }
        }

        tool(
            "get_script_asset",
            "Read an image/template stored inside a script directory as an MCP image block. Provide either uri (script://<scriptId>/<path>) or both scriptId and path.",
            {
                string("uri", "Canonical asset URI like script://<scriptId>/<relativePath>.")
                string("scriptId", "Script id from list_scripts (required when uri is omitted).")
                string("path", "Relative image path inside the script directory (required when uri is omitted).")
            },
        ) { args ->
            val uri = args.string("uri")
            val asset = if (!uri.isNullOrBlank()) {
                ScriptAssetRepository.readAssetByUri(scriptsRoot, uri).toolResult()
            } else {
                val scriptId = args.requireString("scriptId")
                val path = args.requireString("path")
                ScriptAssetRepository.readAsset(scriptsRoot, scriptId, path).toolResult()
            }
            val roiText = asset.info.roi?.let { ", roi=(${it.x},${it.y},${it.w}x${it.h})" } ?: ""
            content(
                textItem("Script asset ${asset.info.uri} (${asset.info.mimeType}, ${asset.info.sizeBytes}B$roiText)"),
                buildJsonObject {
                    put("type", "image")
                    put("data", Base64.getEncoder().encodeToString(asset.bytes))
                    put("mimeType", asset.info.mimeType)
                },
            )
        }

        tool(
            "save_script_template",
            "Save a PNG template (base64-encoded) and its logical ROI into a script directory (aligned with TemplateStore.write and templates.json).",
            {
                string("scriptId", "Script id from list_scripts.", required = true)
                string("name", "Template PNG filename (e.g. ok_btn.png, no slashes).", required = true)
                int("x", "Logical ROI left X.", required = true)
                int("y", "Logical ROI top Y.", required = true)
                int("w", "Logical ROI width (>0).", required = true)
                int("h", "Logical ROI height (>0).", required = true)
                string("pngBase64", "Base64-encoded PNG image bytes.", required = true)
                bool("overwrite", "Replace existing template with same name (default false).")
            },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val name = args.requireString("name")
            val roi = TemplateRoi(
                x = args.requireInt("x"),
                y = args.requireInt("y"),
                w = args.requireInt("w"),
                h = args.requireInt("h"),
            )
            val pngBytes = runCatching { Base64.getDecoder().decode(args.requireString("pngBase64").trim()) }
                .getOrElse { throw ToolError("Invalid base64 PNG data: ${it.message}") }
            val overwrite = args.bool("overwrite") ?: false
            val info = ScriptAssetRepository.writeTemplate(scriptsRoot, scriptId, name, roi, pngBytes, overwrite).toolResult()
            onTemplateChanged(scriptId, info.relativePath, ScriptFileChangeKind.CREATED)
            logStore?.appendSystem(scriptId, "TEMPLATE_WRITE", "保存模板 ${info.relativePath} roi=(${roi.x},${roi.y},${roi.w}x${roi.h}) overwrite=$overwrite")
            text("Saved template ${info.uri} (${info.sizeBytes}B, roi=(${roi.x},${roi.y},${roi.w}x${roi.h}))")
        }

        tool(
            "crop_script_template",
            "Capture a live screenshot from a display, crop the logical ROI region, and save it as a script template in templates.json.",
            {
                string("scriptId", "Script id from list_scripts.", required = true)
                string("name", "Template PNG filename (e.g. start_btn.png, no slashes).", required = true)
                int("displayId", "Display id to capture from (default 0).")
                int("x", "Logical ROI left X.", required = true)
                int("y", "Logical ROI top Y.", required = true)
                int("w", "Logical ROI width (>0).", required = true)
                int("h", "Logical ROI height (>0).", required = true)
                bool("overwrite", "Replace existing template with same name (default false).")
            },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val name = args.requireString("name")
            val displayId = args.int("displayId") ?: 0
            val roi = TemplateRoi(
                x = args.requireInt("x"),
                y = args.requireInt("y"),
                w = args.requireInt("w"),
                h = args.requireInt("h"),
            )
            val overwrite = args.bool("overwrite") ?: false
            val shot = displaySource.screenshot(displayId, SCREENSHOT_MAX_EDGE).toolResult()
            val croppedPng = PngCropper.cropLogicalRoi(shot.png, shot.width, shot.height, roi).toolResult()
            val info = ScriptAssetRepository.writeTemplate(scriptsRoot, scriptId, name, roi, croppedPng, overwrite).toolResult()
            onTemplateChanged(scriptId, info.relativePath, ScriptFileChangeKind.CREATED)
            logStore?.appendSystem(scriptId, "TEMPLATE_CROP", "从 display=$displayId 裁切模板 ${info.relativePath} roi=(${roi.x},${roi.y},${roi.w}x${roi.h})")
            content(
                textItem("Cropped and saved template ${info.uri} (${info.sizeBytes}B, roi=(${roi.x},${roi.y},${roi.w}x${roi.h}))"),
                buildJsonObject {
                    put("type", "image")
                    put("data", Base64.getEncoder().encodeToString(croppedPng))
                    put("mimeType", "image/png")
                },
            )
        }

        tool(
            "delete_script_template",
            "Delete a script template image and its templates.json entry. Provide either uri (script://<scriptId>/<name>) or both scriptId and name.",
            {
                string("uri", "Canonical template URI like script://<scriptId>/<name>.")
                string("scriptId", "Script id from list_scripts (required when uri is omitted).")
                string("name", "Template filename inside the script directory (required when uri is omitted).")
            },
        ) { args ->
            val uri = args.string("uri")?.takeIf { it.isNotBlank() }
            val (scriptId, name) = if (uri != null) {
                ScriptAssetRepository.parseUri(uri) ?: throw ToolError("Invalid script asset URI: $uri")
            } else {
                args.requireString("scriptId") to args.requireString("name")
            }
            val deletedUri = ScriptAssetRepository.deleteTemplate(scriptsRoot, scriptId, name).toolResult()
            onTemplateChanged(scriptId, name.trim(), ScriptFileChangeKind.DELETED)
            logStore?.appendSystem(scriptId, "TEMPLATE_DELETE", "删除模板 ${name.trim()}")
            text("Deleted template $deletedUri")
        }

        tool(
            "cleanup_orphan_templates",
            "Scan or clean up orphan image files (not registered in templates.json and not referenced in Lua sources) and stale templates.json entries for a script.",
            {
                string("scriptId", "Script id from list_scripts.", required = true)
                bool("dryRun", "Preview orphans without deleting when true (default: true).")
                bool("pruneStaleMeta", "Also remove templates.json entries whose image file is missing (default: true).")
            },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val dryRun = args.bool("dryRun") ?: true
            val pruneStaleMeta = args.bool("pruneStaleMeta") ?: true
            val report = ScriptAssetRepository.cleanupOrphanTemplates(
                scriptsRoot = scriptsRoot,
                scriptId = scriptId,
                dryRun = dryRun,
                pruneStaleMeta = pruneStaleMeta,
            ).toolResult()
            if (!dryRun) {
                report.deletedFiles.forEach { fileName ->
                    onTemplateChanged(scriptId, fileName, ScriptFileChangeKind.DELETED)
                }
                if (report.prunedStaleEntries.isNotEmpty() || report.deletedFiles.isNotEmpty()) {
                    logStore?.appendSystem(
                        scriptId,
                        "TEMPLATE_CLEANUP",
                        "清理孤儿图片 ${report.deletedFiles.size} 个（释放 ${report.reclaimedBytes} B），修剪失效模板项 ${report.prunedStaleEntries.size} 条",
                    )
                }
            }
            val summary = buildString {
                append(if (dryRun) "[DRY RUN] " else "[CLEANED] ")
                append("orphans=${report.orphanFiles.size}, deleted=${report.deletedFiles.size}, reclaimedBytes=${report.reclaimedBytes}, staleMeta=${report.staleMetaEntries.size}, prunedMeta=${report.prunedStaleEntries.size}")
                if (report.orphanFiles.isNotEmpty()) {
                    append("\nOrphan files: ")
                    append(report.orphanFiles.joinToString(", ") { "${it.name} (${it.sizeBytes} B)" })
                }
                if (report.staleMetaEntries.isNotEmpty()) {
                    append("\nStale templates.json entries: ")
                    append(report.staleMetaEntries.joinToString(", "))
                }
            }
            text(summary)
        }

        if (scheduleController != null) {
            tool(
                "get_script_schedule",
                "Get the scheduled start/stop/max-duration rule for a script, or list all schedules when scriptId is omitted.",
                { string("scriptId", "Optional script id; omit to list all configured schedules.") },
            ) { args ->
                val scriptId = args.string("scriptId")
                if (scriptId == null) {
                    val all = scheduleController.listSchedules()
                    if (all.isEmpty()) {
                        text("No schedules configured")
                    } else {
                        text(all.joinToString("\n") { formatScheduleSummary(it) })
                    }
                } else {
                    val s = scheduleController.getSchedule(scriptId)
                    text(s?.let(::formatScheduleSummary) ?: "No schedule configured for $scriptId")
                }
            }

            tool(
                "set_script_schedule",
                "Configure symmetric scheduled start, scheduled stop, and/or max runtime duration (minutes) for a script.",
                {
                    string("scriptId", "Script id from list_scripts.", required = true)
                    bool("enabled", "Enable scheduled start (default true).")
                    string("cronExpression", "5-field start Cron expression (min hour dom month dow), default '0 8 * * *'.")
                    bool("stopEnabled", "Enable scheduled stop (default false).")
                    string("stopCronExpression", "5-field stop Cron expression when stopEnabled is true.")
                    int("maxDurationMinutes", "Auto-stop after N minutes from scheduled start (0 = unlimited).")
                    bool("repeat", "Repeat schedule after triggering (default true).")
                    string("conflictPolicy", "Concurrency conflict policy when busy or already running: SKIP (default), RESTART, or QUEUE.")
                    int("queueTimeoutMinutes", "Max wait minutes when conflictPolicy is QUEUE (default 30, range 1..1440).")
                    bool("triggerOnWifiConnected", "Auto-start script when WiFi connects (default false).")
                    bool("triggerOnBluetoothConnected", "Auto-start script when a Bluetooth device connects (default false).")
                    bool("triggerOnPowerConnected", "Auto-start script when charging/power connects (default false).")
                    bool("requireCharging", "Only allow scheduled trigger while device is charging (default false).")
                    bool("requireWifi", "Only allow scheduled trigger while Wi-Fi is connected (default false).")
                    int("maxRetryCount", "Max automatic retries after a failed scheduled start (0..5, default 0).")
                    int("retryDelaySeconds", "Delay in seconds between failure retries (10..1800, default 60).")
                    bool("notifyOnResult", "Post system notification on scheduled start/failure/stop result (default false).")
                },
            ) { args ->
                val scriptId = args.requireString("scriptId")
                if (ScriptStore.scan(scriptsRoot).none { it.id == scriptId }) throw ToolError("Unknown script: $scriptId")
                val enabled = args.bool("enabled") ?: true
                val startCron = (args.string("cronExpression") ?: ScriptSchedule.DEFAULT_CRON).trim()
                CronExpression.parse(startCron).getOrElse { throw ToolError(it.message ?: "Invalid start cron") }
                val stopEnabled = args.bool("stopEnabled") ?: false
                val stopCron = (args.string("stopCronExpression") ?: "").trim()
                if (stopEnabled) {
                    CronExpression.parse(stopCron).getOrElse { throw ToolError(it.message ?: "Invalid stop cron") }
                }
                val maxDuration = (args.int("maxDurationMinutes") ?: 0)
                    .coerceIn(0, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES)
                val repeat = args.bool("repeat") ?: true
                val conflictRaw = args.string("conflictPolicy")
                val conflictPolicy = if (conflictRaw == null) {
                    ScheduleConflictPolicy.SKIP
                } else {
                    ScheduleConflictPolicy.parseOrNull(conflictRaw)
                        ?: throw ToolError("Invalid conflictPolicy: $conflictRaw (expected SKIP, RESTART, or QUEUE)")
                }
                val queueTimeout = (args.int("queueTimeoutMinutes") ?: ScriptSchedule.DEFAULT_QUEUE_TIMEOUT_MINUTES)
                    .coerceIn(1, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES)
                val triggerWifi = args.bool("triggerOnWifiConnected") ?: false
                val triggerBt = args.bool("triggerOnBluetoothConnected") ?: false
                val triggerPower = args.bool("triggerOnPowerConnected") ?: false
                val requireCharging = args.bool("requireCharging") ?: false
                val requireWifi = args.bool("requireWifi") ?: false
                val maxRetryCount = (args.int("maxRetryCount") ?: 0)
                    .coerceIn(0, ScriptSchedule.MAX_RETRY_COUNT)
                val retryDelaySeconds = (args.int("retryDelaySeconds") ?: ScriptSchedule.DEFAULT_RETRY_DELAY_SECONDS)
                    .coerceIn(ScriptSchedule.MIN_RETRY_DELAY_SECONDS, ScriptSchedule.MAX_RETRY_DELAY_SECONDS)
                val notifyOnResult = args.bool("notifyOnResult") ?: false
                scheduleController.upsert(
                    ScriptSchedule(
                        scriptId = scriptId,
                        enabled = enabled,
                        mode = ScheduleMode.CRON,
                        cronExpression = startCron,
                        repeat = repeat,
                        stopEnabled = stopEnabled,
                        stopCronExpression = stopCron,
                        maxDurationMinutes = maxDuration,
                        conflictPolicy = conflictPolicy,
                        queueTimeoutMinutes = queueTimeout,
                        triggerOnWifiConnected = triggerWifi,
                        triggerOnBluetoothConnected = triggerBt,
                        triggerOnPowerConnected = triggerPower,
                        requireCharging = requireCharging,
                        requireWifi = requireWifi,
                        maxRetryCount = maxRetryCount,
                        retryDelaySeconds = retryDelaySeconds,
                        notifyOnResult = notifyOnResult,
                    )
                )
                val saved = scheduleController.getSchedule(scriptId)
                text(saved?.let { "Saved schedule: ${formatScheduleSummary(it)}" } ?: "Saved schedule for $scriptId")
            }

            tool(
                "remove_script_schedule",
                "Remove the configured schedule for a script.",
                { string("scriptId", "Script id from list_scripts.", required = true) },
            ) { args ->
                val scriptId = args.requireString("scriptId")
                scheduleController.remove(scriptId)
                text("Removed schedule for $scriptId")
            }
        }

        tool(
            "script_logs",
            "Read persisted and live log lines of a script (oldest first), with optional keyword filter.",
            {
                string("scriptId", "Script id.", required = true)
                int("limit", "Maximum lines, default 100.")
                string("keyword", "Optional case-insensitive substring filter.")
            },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            if (ScriptStore.scan(scriptsRoot).none { it.id == scriptId }) throw ToolError("Unknown script: $scriptId")
            val limit = (args.int("limit") ?: 100).coerceIn(1, MAX_LOG_LINES)
            val keyword = args.string("keyword")
            val persisted = logStore?.readLines(scriptId, limit = limit, keyword = keyword).orEmpty()
            val lines = if (persisted.isNotEmpty()) {
                persisted
            } else {
                val mem = synchronized(logs) { logs[scriptId].orEmpty().toList() }
                val filtered = if (keyword.isNullOrBlank()) mem else mem.filter { it.contains(keyword, ignoreCase = true) }
                filtered.takeLast(limit)
            }
            text(lines.joinToString("\n").ifEmpty { "No log lines from $scriptId" })
        }

        tool(
            "get_script_variables",
            "List editable top-level @var configuration variables parsed from a script's main.lua, including types, values, labels, and constraints.",
            { string("scriptId", "Script id from list_scripts.", required = true) },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val vars = ScriptVariableRepository.listVariables(scriptsRoot, scriptId).toolResult()
            if (vars.isEmpty()) {
                text("No editable variables in script $scriptId")
            } else {
                text(vars.joinToString("\n") { formatVariableSummary(it) })
            }
        }

        tool(
            "set_script_variable",
            "Create or update a script configuration variable in main.lua with full rule validation and persistent audit logging.",
            {
                string("scriptId", "Script id from list_scripts.", required = true)
                string("name", "Lua identifier name of the variable.", required = true)
                string("value", "New value as string (e.g. '1200', 'true', 'red').", required = true)
                string("type", "Optional rule type: number, boolean, string, or select. Preserves existing type when omitted.")
                string("label", "Optional human-readable label.")
                number("min", "Optional minimum bound for number variables.")
                number("max", "Optional maximum bound for number variables.")
                number("step", "Optional step increment for number variables.")
                string("options", "Optional comma-separated allowed options for select variables.")
            },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val name = args.requireString("name")
            val value = args.scalarString("value") ?: throw ToolError("Missing argument: value")
            val typeToken = args.string("type")
            val parsedType = typeToken?.let { token ->
                VarRuleType.entries.firstOrNull { it.token.equals(token.trim(), ignoreCase = true) }
                    ?: throw ToolError("Invalid variable type: $token (expected number, boolean, string, or select)")
            }
            val options = args.string("options")?.let { raw ->
                raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }
            val updated = ScriptVariableRepository.setVariable(
                scriptsRoot = scriptsRoot,
                scriptId = scriptId,
                name = name,
                value = value,
                type = parsedType,
                label = args.string("label"),
                min = args.double("min"),
                max = args.double("max"),
                step = args.double("step"),
                options = options,
                logStore = logStore,
                sourceTag = MCP_CLIENT,
            ).toolResult()
            onScriptSourceChanged(scriptId)
            text("Saved variable: ${formatVariableSummary(updated)}")
        }

        tool(
            "remove_script_variable",
            "Remove an editable configuration variable (and its -- @var rule comment) from a script's main.lua.",
            {
                string("scriptId", "Script id from list_scripts.", required = true)
                string("name", "Variable name to remove.", required = true)
            },
        ) { args ->
            val scriptId = args.requireString("scriptId")
            val name = args.requireString("name")
            ScriptVariableRepository.removeVariable(
                scriptsRoot = scriptsRoot,
                scriptId = scriptId,
                name = name,
                logStore = logStore,
                sourceTag = MCP_CLIENT,
            ).toolResult()
            onScriptSourceChanged(scriptId)
            text("Removed variable $name from $scriptId")
        }

        if (channelHealthController != null) {
            tool(
                "get_channel_health",
                "Inspect injection channel health (Shizuku/Root/Accessibility), active vs preferred mode, degradation status, and recent persisted channel events.",
            ) { _ ->
                val snap = channelHealthController.snapshot()
                val recentLogs = logStore?.readLines(ChannelFailoverController.CHANNEL_LOG_ID, limit = 10).orEmpty()
                text(formatChannelHealth(snap, recentLogs))
            }

            tool(
                "recover_channel",
                "Probe the injection channels and perform automatic reconnect, failover to a healthy fallback channel, or failback to the preferred channel.",
                { bool("allowFailover", "Whether to immediately fail over to another healthy channel if in-place reconnect fails, default true.") },
            ) { args ->
                val allowFailover = args.bool("allowFailover") ?: true
                val result = channelHealthController.recover(allowFailover = allowFailover)
                text(
                    "action=${result.action.name} previous=${result.previousMode.name} active=${result.activeMode.name} " +
                        "degraded=${result.snapshot.isDegraded} detail=${result.detail}"
                )
            }
        }

        if (displayReclaimController != null) {
            tool(
                "inspect_orphan_displays",
                "Inspect idle/orphan virtual displays and leaked display mirrors that have no running script.",
                { bool("includeAllIdle", "Include all idle managed virtual displays and physical mirrors (default true).") },
            ) { args ->
                val includeAllIdle = args.bool("includeAllIdle") ?: true
                val report = displayReclaimController.inspectOrphans(includeAllIdle = includeAllIdle)
                val recentLogs = logStore?.readLines(VirtualDisplayReclaimer.DISPLAY_LOG_ID, limit = 10).orEmpty()
                text(
                    buildString {
                        append("orphanVirtualDisplays=${report.orphanVirtualDisplayIds} ")
                        append("orphanMirrors=${report.orphanMirrorDisplayIds} ")
                        append("activeDisplays=${report.activeDisplayIds} ")
                        append("trackedVirtualDisplays=${report.trackedVirtualDisplayIds}")
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }

            tool(
                "reclaim_orphan_displays",
                "Destroy orphan virtual displays and release leaked display mirrors while protecting displays with active running scripts.",
                { bool("includeAllIdle", "Include all idle managed virtual displays and physical mirrors (default true).") },
            ) { args ->
                val includeAllIdle = args.bool("includeAllIdle") ?: true
                val res = displayReclaimController.reclaimOrphans(includeAllIdle = includeAllIdle)
                text(
                    "reclaimed=${res.reclaimedCount} destroyedVirtualDisplays=${res.destroyedVirtualDisplayIds} " +
                        "releasedMirrors=${res.releasedMirrorDisplayIds} failed=${res.failedDisplayIds}"
                )
            }
        }

        if (subscriptionController != null) {
            tool(
                "list_subscriptions",
                "List configured remote script subscriptions along with rollback counts, last error, and recent persisted subscription logs.",
                { int("logLines", "Maximum persisted subscription log lines to include (default 15).") },
            ) { args ->
                val limit = (args.int("logLines") ?: 15).coerceIn(1, 100)
                val subs = subscriptionController.listSubscriptions()
                val recentLogs = logStore?.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID, limit = limit).orEmpty()
                text(
                    buildString {
                        if (subs.isEmpty()) {
                            append("No subscriptions configured.")
                        } else {
                            subs.forEachIndexed { idx, sub ->
                                if (idx > 0) append('\n')
                                append("${sub.id}: name=${sub.name} url=${sub.url} scripts=${sub.scriptCount} rollbacks=${sub.lastRollbackCount}")
                                if (!sub.lastError.isNullOrBlank()) append(" lastError=${sub.lastError}")
                            }
                        }
                        val rollbacks = subscriptionController.listRollbackSnapshots()
                        if (rollbacks.isNotEmpty()) {
                            append("\nrollbackSnapshots:")
                            rollbacks.forEach { (sid, snaps) ->
                                append("\n  $sid: ${snaps.size} snapshot(s) latest=${snaps.firstOrNull()?.snapshotId.orEmpty()}")
                            }
                        }
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }

            tool(
                "add_subscription",
                "Add or update a remote script subscription (Atom XML feed, GitHub repo, or zip/lua URL) and optionally sync immediately.",
                {
                    string("url", "HTTP/HTTPS subscription URL (e.g. Atom feed.xml, GitHub repo, or direct zip/lua URL).", required = true)
                    string("name", "Optional display name for the subscription. Inferred from URL when omitted.")
                    bool("syncNow", "Whether to immediately sync after saving (default true).")
                },
            ) { args ->
                val rawUrl = args.requireString("url")
                val cleanUrl = ScriptSubscriptionManager.requireHttpUrl(rawUrl)
                val name = args.string("name").orEmpty()
                val syncNow = args.bool("syncNow") ?: true
                val (sub, summary) = subscriptionController.addSubscription(
                    name = name,
                    url = cleanUrl,
                    syncNow = syncNow,
                )
                val recentLogs = logStore?.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID, limit = 10).orEmpty()
                text(
                    buildString {
                        append("id=${sub.id} name=${sub.name} url=${sub.url} syncNow=$syncNow")
                        if (syncNow) {
                            append(" imported=${summary.importedIds} rolledBack=${summary.rolledBackIds} errors=${summary.errors}")
                        }
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }

            tool(
                "remove_subscription",
                "Remove a configured remote script subscription by id and record the removal in persisted subscription logs.",
                { string("id", "Subscription id to remove.", required = true) },
            ) { args ->
                val id = args.requireString("id").trim()
                if (id.isEmpty()) throw IllegalArgumentException("id must not be blank")
                val removed = subscriptionController.removeSubscription(id)
                if (!removed) {
                    throw NoSuchElementException("Subscription not found: $id")
                }
                val recentLogs = logStore?.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID, limit = 10).orEmpty()
                text(
                    buildString {
                        append("removed=$id")
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }

            tool(
                "sync_subscription",
                "Sync a specific script subscription by id (or all subscriptions if omitted) with integrity validation and automatic rollback on failure.",
                { string("id", "Optional subscription id. Omit to sync all subscriptions.") },
            ) { args ->
                val id = args.string("id")?.takeIf { it.isNotBlank() }
                val summary = subscriptionController.syncSubscription(id)
                val recentLogs = logStore?.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID, limit = 10).orEmpty()
                text(
                    buildString {
                        append("imported=${summary.importedIds} rolledBack=${summary.rolledBackIds} errors=${summary.errors}")
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }

            tool(
                "rollback_subscription_script",
                "Roll back a script updated via subscription to a persisted rollback snapshot (defaults to the most recent snapshot).",
                {
                    string("scriptId", "Target script id to roll back.", required = true)
                    string("snapshotId", "Optional specific rollback snapshot id. Omit to restore the latest snapshot.")
                },
            ) { args ->
                val scriptId = args.requireString("scriptId").trim()
                if (scriptId.isEmpty()) throw IllegalArgumentException("scriptId must not be blank")
                SafePath.resolve(scriptsRoot, scriptId)
                val snapshotId = args.string("snapshotId")?.trim()?.takeIf { it.isNotEmpty() }
                val result = subscriptionController.rollbackScript(scriptId = scriptId, snapshotId = snapshotId)
                val restored = result.getOrElse { err ->
                    throw NoSuchElementException(err.message ?: "Rollback failed for script: $scriptId")
                }
                val recentLogs = logStore?.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID, limit = 10).orEmpty()
                text(
                    buildString {
                        append("scriptId=$scriptId restoredSnapshot=${restored.snapshotId} files=${restored.restoredFileCount} digest=${restored.restoredDigest.take(12)}")
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }
        }

        if (overlayStateController != null) {
            tool(
                "get_overlay_state",
                "Inspect synchronized state of the floating control service, fullscreen mirror activity, and screen-off AFK black overlay, along with recent persisted transition logs.",
                { int("logLines", "Maximum persisted overlay transition log lines to include (default 15).") },
            ) { args ->
                val limit = (args.int("logLines") ?: 15).coerceIn(1, 100)
                val st = overlayStateController.state()
                val recentLogs = logStore?.readLines(OverlayMirrorCoordinator.OVERLAY_LOG_ID, limit = limit).orEmpty()
                text(
                    buildString {
                        append("floatingRunning=${st.floatingServiceRunning} floatingExpanded=${st.floatingExpanded} ")
                        append("hiddenForFullscreen=${st.floatingHiddenForFullscreen} fullscreenDisplayId=${st.fullscreenDisplayId} ")
                        append("screenOffAfkActive=${st.screenOffAfkActive} lastReason=${st.lastTransitionReason}")
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }

            tool(
                "clear_black_overlay",
                "Force-clear any active or residual screen-off AFK black overlay and synchronize floating/fullscreen state.",
                { string("reason", "Optional reason recorded in persisted overlay logs (default 'mcp_clear').") },
            ) { args ->
                val reason = args.string("reason")?.takeIf { it.isNotBlank() } ?: "mcp_clear"
                val st = overlayStateController.clearBlackOverlay(reason)
                text("screenOffAfkActive=${st.screenOffAfkActive} lastReason=${st.lastTransitionReason}")
            }
        }

        if (systemHealthController != null) {
            tool(
                "get_health_status",
                "Inspect overall device automation health: preferred/active work mode, Shizuku/Root/Accessibility channel readiness, overlay/notification/battery-whitelist permissions, battery & thermal protection state, and preflight execution blockers.",
                {
                    bool("refresh", "Re-probe permissions, Shizuku/Root availability, and live battery/thermal telemetry before returning (default false).")
                    string("format", "Output format: 'text' (compact summary, default) or 'json' (structured JSON snapshot).")
                    int("logLines", "Maximum recent persisted health/protection log lines to include (default 10, max 100).")
                },
            ) { args ->
                val refresh = args.bool("refresh") ?: false
                val format = (args.string("format") ?: "text").trim().lowercase()
                if (format != "text" && format != "json") {
                    throw ToolError("Invalid format: $format (expected 'text' or 'json')")
                }
                val limit = (args.int("logLines") ?: 10).coerceIn(1, 100)
                val snapshot = systemHealthController.inspect(refresh = refresh)
                val recentLogs = logStore?.readLines(SystemHealthService.HEALTH_LOG_ID, limit = limit).orEmpty()
                val body = if (format == "json") {
                    SystemHealthFormatter.toJson(snapshot, recentLogs).toString()
                } else {
                    SystemHealthFormatter.formatText(snapshot, recentLogs)
                }
                text(body)
            }
        }

        if (runHistoryController != null) {
            tool(
                "get_script_run_history",
                "Inspect persisted execution history and aggregate statistics (total runs, success rate, average duration, trigger source, and exit reasons) for a script.",
                {
                    string("scriptId", "Script id from list_scripts.", required = true)
                    int("limit", "Maximum recent run records to return (default 20, max 200).")
                    string("exitReason", "Optional filter by exit reason: NORMAL, MANUAL_STOP, SCHEDULED_STOP, TIMEOUT, CRASH, START_FAILED, APP_INTERRUPTED, or RUNNING.")
                    string("format", "Output format: 'text' (default) or 'json'.")
                },
            ) { args ->
                val scriptId = args.requireString("scriptId")
                val limit = (args.int("limit") ?: 20).coerceIn(1, 200)
                val format = (args.string("format") ?: "text").trim().lowercase()
                if (format != "text" && format != "json") {
                    throw ToolError("Invalid format: $format (expected 'text' or 'json')")
                }
                val reasonFilter = args.string("exitReason")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    RunExitReason.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                        ?: throw ToolError("Invalid exitReason: $raw")
                }
                val stats = runHistoryController.computeStats(scriptId)
                val runs = runHistoryController.listRuns(scriptId, limit = limit, exitReason = reasonFilter)
                val body = if (format == "json") {
                    ScriptRunHistoryFormatter.toJson(stats, runs).toString()
                } else {
                    ScriptRunHistoryFormatter.formatText(stats, runs)
                }
                text(body)
            }

            tool(
                "clear_script_run_history",
                "Clear all persisted run history records for a script.",
                {
                    string("scriptId", "Script id from list_scripts.", required = true)
                },
            ) { args ->
                val scriptId = args.requireString("scriptId")
                val cleared = runHistoryController.clear(scriptId)
                logStore?.appendSystem(scriptId, "HISTORY", "已通过 MCP 清空运行历史 (deleted=$cleared)")
                text("Cleared run history for $scriptId (deleted=$cleared)")
            }
        }

        if (crashReportController != null) {
            tool(
                "list_crash_reports",
                "List archived JVM crash logs and Lua script error diagnostic reports, newest first.",
                {
                    string("kind", "Optional filter: 'JVM_CRASH' or 'LUA_ERROR'.")
                    string("scriptId", "Optional script id filter (for LUA_ERROR reports).")
                    int("limit", "Maximum reports to return (default 20, max 100).")
                    string("format", "Output format: 'text' (default) or 'json'.")
                },
            ) { args ->
                val kindFilter = args.string("kind")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                    CrashReportKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                        ?: throw ToolError("Invalid kind: $raw (expected JVM_CRASH or LUA_ERROR)")
                }
                val scriptId = args.string("scriptId")?.trim()?.takeIf { it.isNotEmpty() }
                val limit = (args.int("limit") ?: 20).coerceIn(1, 100)
                val format = (args.string("format") ?: "text").trim().lowercase()
                if (format != "text" && format != "json") {
                    throw ToolError("Invalid format: $format (expected 'text' or 'json')")
                }
                val entries = crashReportController.listReports(kind = kindFilter, scriptId = scriptId, limit = limit)
                val body = if (format == "json") {
                    CrashLogManager.formatEntryListJson(entries).toString()
                } else {
                    CrashLogManager.formatEntryListText(entries)
                }
                text(body)
            }

            tool(
                "get_crash_report",
                "Read the full diagnostic context (stack trace, Lua source context lines, device & app metadata) of a specific report or the most recent report when fileName is omitted.",
                {
                    string("fileName", "Optional report filename from list_crash_reports. Omit to read the latest report.")
                    string("kind", "Optional filter when reading the latest report: 'JVM_CRASH' or 'LUA_ERROR'.")
                    string("scriptId", "Optional script id filter when reading the latest LUA_ERROR report.")
                },
            ) { args ->
                val explicitName = args.string("fileName")?.trim()?.takeIf { it.isNotEmpty() }
                val targetName = if (explicitName != null) {
                    explicitName
                } else {
                    val kindFilter = args.string("kind")?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                        CrashReportKind.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                            ?: throw ToolError("Invalid kind: $raw (expected JVM_CRASH or LUA_ERROR)")
                    }
                    val scriptId = args.string("scriptId")?.trim()?.takeIf { it.isNotEmpty() }
                    crashReportController.listReports(kind = kindFilter, scriptId = scriptId, limit = 1)
                        .firstOrNull()?.fileName
                        ?: throw ToolError("No matching crash or Lua error reports found")
                }
                val content = crashReportController.readReport(targetName)
                    ?: throw ToolError("Crash report not found or invalid filename: $targetName")
                text("fileName=$targetName\n$content")
            }

            tool(
                "clear_crash_reports",
                "Delete a specific archived crash/Lua error report by fileName, or clear all reports when fileName is omitted.",
                {
                    string("fileName", "Optional report filename to delete. Omit to clear all archived reports.")
                },
            ) { args ->
                val explicitName = args.string("fileName")?.trim()?.takeIf { it.isNotEmpty() }
                if (explicitName != null) {
                    val deleted = crashReportController.deleteReport(explicitName)
                    if (!deleted) throw ToolError("Crash report not found or invalid filename: $explicitName")
                    text("Deleted crash report: $explicitName")
                } else {
                    val removed = crashReportController.clearAll()
                    text("Cleared $removed crash report(s)")
                }
            }
        }

        tool(
            "verify_display_coordinates",
            "Verify vision.* and input.* logical coordinate consistency for a display, checking ROI/point bounds, rotation mismatch, and multi-resolution projected ROI/scale anchors.",
            {
                int("displayId", "Target display ID.", required = true)
                int("x", "Optional logical X coordinate (or ROI left).")
                int("y", "Optional logical Y coordinate (or ROI top).")
                int("w", "Optional ROI width (must be > 0 when validating an ROI).")
                int("h", "Optional ROI height (must be > 0 when validating an ROI).")
                int("baseWidth", "Optional source logical width where template/ROI was captured.")
                int("baseHeight", "Optional source logical height where template/ROI was captured.")
                int("baseRotation", "Optional source rotation quarter-turns (0..3, default 0).")
                int("targetRotation", "Optional target rotation quarter-turns (0..3, default 0).")
            },
        ) { args ->
            val displayId = args.requireInt("displayId")
            val displays = displaySource.getDisplays()
                ?: throw ToolError("Display service unavailable")
            val display = displays.find { it.id == displayId }
                ?: throw ToolError("Display not found: $displayId")

            val x = args.int("x")
            val y = args.int("y")
            val w = args.int("w")
            val h = args.int("h")
            val baseW = args.int("baseWidth") ?: 0
            val baseH = args.int("baseHeight") ?: 0
            val baseRot = args.int("baseRotation") ?: 0
            val targetRot = args.int("targetRotation") ?: 0

            val sb = StringBuilder()
            sb.appendLine("displayId=${display.id} name=${display.name} logical=${display.width}x${display.height} virtual=${display.isVirtual}")

            if (x != null && y != null && w != null && h != null) {
                val roi = TemplateRoi(x, y, w, h)
                val validation = DisplayCoordinateGeometry.validateRoiForDisplay(roi, display.width, display.height)
                sb.appendLine("roiValid=${validation.valid} outOfBounds=${validation.outOfBounds} orientationMismatchLikely=${validation.orientationMismatchLikely}")
                sb.appendLine("reason=${validation.reason}")
                validation.clippedRoi?.let { c ->
                    sb.appendLine("clippedRoi=${c.x},${c.y},${c.w},${c.h}")
                }
                if (!validation.valid) {
                    logStore?.append(
                        "_system_vision",
                        "[COORD] ROI mismatch on display#${display.id} (${display.width}x${display.height}): ${validation.reason}",
                    )
                }
                val alignment = DisplayCoordinateGeometry.mapVisionMatchToInputPoint(
                    matchX = x,
                    matchY = y,
                    matchW = w,
                    matchH = h,
                    logicalWidth = display.width,
                    logicalHeight = display.height,
                )
                sb.appendLine("inputCenter=${alignment.inputX},${alignment.inputY} inBounds=${alignment.inBounds} clamped=${alignment.clamped}")

                if (baseW > 0 && baseH > 0) {
                    val normTargetRot = DisplayCoordinateGeometry.normalizeQuarterTurns(targetRot)
                    val surfW = if (normTargetRot == 1 || normTargetRot == 3) display.height else display.width
                    val surfH = if (normTargetRot == 1 || normTargetRot == 3) display.width else display.height
                    val plan = MultiScalePlanHelper.buildRotationAwarePlan(
                        baseWidth = baseW,
                        baseHeight = baseH,
                        baseRotation = baseRot,
                        target = DisplayGeometrySnapshot(surfW, surfH, normTargetRot),
                        templateRoi = roi,
                    )
                    plan.projectedRoi?.let { p ->
                        sb.appendLine("projectedRoi=${p.x},${p.y},${p.w},${p.h} deltaQuarterTurns=${plan.deltaQuarterTurns} orientationFlipped=${plan.orientationFlipped}")
                    }
                    sb.appendLine("topScales=${plan.candidateScales.take(5).joinToString(",") { "%.3f".format(java.util.Locale.US, it) }}")
                }
            } else if (x != null && y != null) {
                val inBounds = x in 0 until display.width && y in 0 until display.height
                val clampedX = x.coerceIn(0, (display.width - 1).coerceAtLeast(0))
                val clampedY = y.coerceIn(0, (display.height - 1).coerceAtLeast(0))
                sb.appendLine("point=${x},${y} inBounds=$inBounds clamped=${clampedX},${clampedY}")
                if (!inBounds) {
                    logStore?.append(
                        "_system_vision",
                        "[COORD] Point ($x,$y) out of bounds on display#${display.id} (${display.width}x${display.height})",
                    )
                }
            }
            calibrationCoordinator?.let { coord ->
                coord.stateFor(displayId)?.let { st ->
                    sb.appendLine(
                        "calibrationBaseline=${st.baseline.logicalWidth}x${st.baseline.logicalHeight}@rot${st.baseline.normalizedRotation} " +
                            "calibrationCurrent=${st.current.logicalWidth}x${st.current.logicalHeight}@rot${st.current.normalizedRotation} " +
                            "calibrationDeltaQuarterTurns=${st.rotationDeltaQuarterTurns} calibrationCount=${st.calibrationCount}",
                    )
                    if (x != null && y != null && w != null && h != null) {
                        coord.recalibrateRoi(displayId, TemplateRoi(x, y, w, h))?.let { r ->
                            sb.appendLine("recalibratedRoi=${r.x},${r.y},${r.w},${r.h}")
                        }
                    } else if (x != null && y != null) {
                        val pt = coord.recalibratePoint(displayId, x, y)
                        sb.appendLine("recalibratedPoint=${pt.x},${pt.y}")
                    }
                }
                sb.appendLine("calibrationHistoryCount=${coord.readHistory(limit = 100).size}")
            }
            text(sb.toString().trimEnd())
        }

        if (displayPreflightController != null) {
            tool(
                "preflight_display",
                "Read-only preflight check for display existence, mirror readiness, and Surface frame dimensions before starting a script.",
                {
                    int("displayId", "Target display id to inspect (default 0 for physical display).")
                    bool("requireVision", "Whether script requires screen capture/vision (default true).")
                },
            ) { args ->
                val displayId = args.int("displayId") ?: 0
                val requireVision = args.bool("requireVision") ?: true
                val r = displayPreflightController.preflightDisplay(displayId = displayId, requireVision = requireVision)
                val summary = buildString {
                    appendLine("ready=${r.ready}")
                    appendLine("displayId=${r.displayId}")
                    appendLine("hasVision=${r.hasVision}")
                    appendLine("surface=${r.surfaceWidth}x${r.surfaceHeight}")
                    appendLine("mirrorActive=${r.mirrorActive}")
                    if (r.failureCode != null) appendLine("failureCode=${r.failureCode.name}")
                    append("message=${r.message}")
                }
                text(summary)
            }
        }

        if (auditStore != null) {
            tool(
                "get_mcp_audit_logs",
                "Read persisted MCP audit logs for mutating actions (start/stop script, schedule edits, REPL eval, template/variable edits) and failed tool calls.",
                {
                    int("limit", "Maximum number of recent audit records to return (default 50).")
                    string("tool", "Optional exact tool name filter.")
                    bool("onlyErrors", "When true, return only failed tool invocations.")
                },
            ) { args ->
                val limit = args.int("limit") ?: McpAuditStore.DEFAULT_READ_LIMIT
                val toolFilter = args.string("tool")
                val onlyErrors = args.bool("onlyErrors") ?: false
                val records = auditStore.readRecent(limit = limit, toolFilter = toolFilter, onlyErrors = onlyErrors)
                if (records.isEmpty()) {
                    text("No MCP audit records matched.")
                } else {
                    val formatted = records.joinToString("\n") { r ->
                        val ts = McpAuditStore.formatTimestamp(r.timestampMs)
                        val status = if (r.success) "OK" else "ERR(${r.errorCode ?: "UNKNOWN"})"
                        val detailPart = if (r.detail.isNotBlank()) " | ${r.detail}" else ""
                        "$ts | ${r.category} | ${r.tool} | $status | ${r.durationMs}ms | ${r.argsSummary}$detailPart"
                    }
                    text(formatted)
                }
            }

            tool(
                "clear_mcp_audit_logs",
                "Clear all persisted MCP audit log records.",
            ) { _ ->
                auditStore.clear()
                text("Cleared MCP audit logs")
            }
        }


        if (extensionsController != null) {
            tool(
                "list_components",
                "Inspect installed extension engines (OCR pack, Pikafish NNUE weights) and custom components, along with recent persisted component logs.",
                { int("logLines", "Maximum persisted component log lines to include (default 15).") },
            ) { args ->
                val limit = (args.int("logLines") ?: 15).coerceIn(1, 100)
                val snap = extensionsController.snapshot()
                val recentLogs = logStore?.readLines(CustomComponentManager.COMPONENT_LOG_ID, limit = limit).orEmpty()
                text(
                    buildString {
                        append("ocr: state=${snap.ocrState} threads=${snap.ocrThreads}")
                        append("\npikafish_nnue: state=${snap.pikafishState} sizeBytes=${snap.pikafishSizeBytes} verified=${snap.pikafishVerified} partialBytes=${snap.pikafishPartialBytes}")
                        append("\ncustomComponents (${snap.customComponents.size}):")
                        if (snap.customComponents.isEmpty()) {
                            append(" none")
                        } else {
                            for (c in snap.customComponents) {
                                append("\n  ${c.id}: name=${c.name} version=${c.version} source=${c.sourceType} files=${c.fileCount} sizeBytes=${c.sizeBytes}")
                            }
                        }
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }

            tool(
                "delete_component",
                "Delete an installed custom component by id (validated against path traversal) and record the deletion in persisted logs and audit history.",
                { string("id", "Custom component id to delete.", required = true) },
            ) { args ->
                val id = args.requireString("id").trim()
                if (id.isEmpty() || id == "." || id == ".." || id.contains('/') || id.contains('\\')) {
                    throw IllegalArgumentException("Invalid component id: $id")
                }
                val deleted = extensionsController.deleteCustomComponent(id)
                if (!deleted) {
                    throw NoSuchElementException("Custom component not found: $id")
                }
                val recentLogs = logStore?.readLines(CustomComponentManager.COMPONENT_LOG_ID, limit = 10).orEmpty()
                text(
                    buildString {
                        append("deleted=$id")
                        if (recentLogs.isNotEmpty()) {
                            append("\nrecentLogs:")
                            for (line in recentLogs) append("\n  $line")
                        }
                    }
                )
            }
        }

        if (bootAutoStartController != null) {
            tool(
                "get_boot_autostart",
                "Inspect boot auto-start configuration (enabled, requireNetwork, targetScriptId), live launch phase, and recent persisted boot logs.",
                {
                    int("logLimit", "Maximum number of recent persisted boot auto-start log lines to include (default 20).")
                },
            ) { args ->
                val logLimit = (args.int("logLimit") ?: 20).coerceIn(1, 200)
                val snap = bootAutoStartController.snapshot()
                val recentLogs = logStore?.readLines(BootAutoStartCoordinator.BOOT_LOG_ID, limit = logLimit).orEmpty()
                text(formatBootAutoStartSnapshot(snap, recentLogs))
            }

            tool(
                "set_boot_autostart",
                "Update boot auto-start configuration: enable/disable boot launch, toggle network-connected gate before script run, or set targetScriptId (empty string = auto-pick first script).",
                {
                    bool("enabled", "Whether to automatically launch MoonClicker and run the script after device boot.")
                    bool("requireNetwork", "Whether to wait for an active internet connection before starting the script (app still launches first).")
                    string("targetScriptId", "Script folder id to run on boot; pass empty string to clear and auto-select the first script.")
                },
            ) { args ->
                val enabled = args.bool("enabled")
                val requireNetwork = args.bool("requireNetwork")
                val targetScriptId = args.string("targetScriptId")?.trim()
                if (enabled == null && requireNetwork == null && targetScriptId == null) {
                    throw McpToolException(
                        McpErrorCode.INVALID_ARGUMENT,
                        "Provide at least one of: enabled, requireNetwork, targetScriptId",
                    )
                }
                if (!targetScriptId.isNullOrEmpty()) {
                    val dir = SafePath.resolve(scriptsRoot, targetScriptId)
                        ?: throw McpToolException(McpErrorCode.SECURITY_VIOLATION, "Invalid scriptId: $targetScriptId")
                    if (!dir.isDirectory) {
                        throw McpToolException(McpErrorCode.NOT_FOUND, "Unknown script: $targetScriptId")
                    }
                }
                val snap = bootAutoStartController.updateConfig(
                    enabled = enabled,
                    requireNetwork = requireNetwork,
                    targetScriptId = targetScriptId,
                )
                text("Updated boot auto-start\n" + formatBootAutoStartSnapshot(snap, emptyList()))
            }

            tool(
                "cancel_boot_autostart",
                "Symmetrically cancel any in-progress boot auto-start network wait or script launch sequence.",
                {
                    string("reason", "Optional cancellation reason for persisted logs (default 'mcp').")
                },
            ) { args ->
                val reason = args.string("reason")?.trim().orEmpty().ifEmpty { "mcp" }
                val snap = bootAutoStartController.cancel(reason)
                text("Cancelled boot auto-start (reason=$reason)\n" + formatBootAutoStartSnapshot(snap, emptyList()))
            }
        }
    }

    val definitions: JsonArray get() = JsonArray(tools.values.map { it.definition })

    fun has(name: String) = name in tools

    suspend fun call(name: String, args: JsonObject): JsonObject {
        val startMs = System.currentTimeMillis()
        return try {
            val res = tools.getValue(name).run(args)
            val isErr = (res["isError"] as? JsonPrimitive)?.booleanOrNull == true
            val errorCode = if (isErr) {
                val explicit = (res["errorCode"] as? JsonPrimitive)?.contentOrNull
                explicit?.let { runCatching { McpErrorCode.valueOf(it) }.getOrNull() } ?: McpErrorCode.EXECUTION_FAILED
            } else {
                null
            }
            val finalRes = if (isErr && res["errorCode"] == null) {
                val msg = ((res["content"] as? JsonArray)?.firstOrNull() as? JsonObject)
                    ?.get("text")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                buildJsonObject {
                    res.forEach { (k, v) -> put(k, v) }
                    put("errorCode", errorCode!!.name)
                    putJsonObject("error") {
                        put("code", errorCode.name)
                        put("message", msg)
                    }
                }
            } else {
                res
            }
            if (auditStore != null && McpAuditStore.shouldAudit(name, failed = isErr)) {
                val detail = if (isErr) {
                    ((finalRes["content"] as? JsonArray)?.firstOrNull() as? JsonObject)
                        ?.get("text")?.let { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
                } else {
                    ""
                }
                auditStore.record(
                    tool = name,
                    args = args,
                    success = !isErr,
                    durationMs = System.currentTimeMillis() - startMs,
                    errorCode = errorCode,
                    detail = detail,
                )
            }
            finalRes
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val code = McpErrorClassifier.classify(e)
            val msg = e.message ?: e.javaClass.simpleName
            if (auditStore != null && McpAuditStore.shouldAudit(name, failed = true)) {
                auditStore.record(
                    tool = name,
                    args = args,
                    success = false,
                    durationMs = System.currentTimeMillis() - startMs,
                    errorCode = code,
                    detail = msg,
                )
            }
            errorResult(msg, code)
        }
    }

    private suspend fun evalInRepl(args: JsonObject): JsonObject = coroutineScope {
        val repl = repl!!
        val code = args.requireString("code")
        val displayId = args.int("displayId") ?: 0
        val timeoutMs = (args.int("timeoutMs") ?: 30_000).toLong().coerceIn(100, 600_000)
        val replId = replLock.withLock {
            replIds[displayId]?.takeIf { id -> repl.state.value.any { it.info.id == id } }
                ?: repl.open(displayId, null).getOrElse { throw ToolError(it.message ?: "Failed to open a REPL") }.id
                    .also { replIds[displayId] = it }
        }
        val logLines = mutableListOf<String>()
        val logJob = launch(start = CoroutineStart.UNDISPATCHED) {
            repl.logLines.filter { it.replId == replId }.collect { synchronized(logLines) { logLines += it.line } }
        }
        val pending = async { repl.eval(replId, code, MCP_CLIENT) }
        val result = withTimeoutOrNull(timeoutMs) { pending.await() } ?: run {
            repl.interrupt(replId)
            pending.await()
        }
        // log 與結果走不同的 flow，給還在路上的 log 一點時間。
        delay(LOG_GRACE_MS)
        logJob.cancel()
        val logs = synchronized(logLines) { logLines.joinToString("\n") }
        val outcome = when (result.status) {
            ReplStatus.OK -> result.output.ifEmpty { "(no return value)" }
            ReplStatus.ERROR -> result.output
            ReplStatus.INCOMPLETE -> "Incomplete code: ${result.output}"
            ReplStatus.INTERRUPTED -> "Interrupted (timeout ${timeoutMs}ms)"
            ReplStatus.CLOSED -> "REPL was closed"
        }
        // log 與結果分成兩段，agent 才分得出哪些是回傳值。
        val items = listOfNotNull(
            logs.takeIf { it.isNotEmpty() }?.let { textItem("log:\n$it") },
            textItem(if (result.status == ReplStatus.OK) "result: $outcome" else outcome),
        )
        content(*items.toTypedArray(), isError = result.status != ReplStatus.OK)
    }

    private fun tool(
        name: String,
        description: String,
        schema: SchemaBuilder.() -> Unit = {},
        run: suspend (JsonObject) -> JsonObject,
    ) {
        val properties = SchemaBuilder().apply(schema)
        val definition = buildJsonObject {
            put("name", name)
            put("description", description)
            putJsonObject("inputSchema") {
                put("type", "object")
                put("properties", JsonObject(properties.properties))
                if (properties.required.isNotEmpty()) putJsonArray("required") { properties.required.forEach { add(it) } }
            }
        }
        tools[name] = Tool(definition, run)
    }

    private fun <T> Result<T>.toolResult(): T = getOrElse { throw ToolError(it.message ?: it.javaClass.simpleName) }

    private fun JsonObject.duration(default: Long) = (int("durationMs")?.toLong() ?: default).coerceIn(1, MirrorGesture.MAX_DURATION_MS)

    private fun formatBootAutoStartSnapshot(snap: BootAutoStartSnapshot, recentLogs: List<String>): String = buildString {
        append("enabled=${snap.enabled} requireNetwork=${snap.requireNetwork} ")
        append("targetScriptId=${snap.targetScriptId.ifBlank { "<auto>" }}\n")
        append("phase=${snap.phase.name} (${snap.phase.label}) active=${snap.isActive}")
        if (!snap.scriptName.isNullOrBlank()) append(" script=${snap.scriptName}")
        if (snap.detail.isNotBlank()) append("\ndetail=${snap.detail}")
        if (recentLogs.isNotEmpty()) {
            append("\nrecentLogs:")
            for (line in recentLogs) append("\n  $line")
        }
    }

    private fun formatScheduleSummary(s: ScriptSchedule): String =
        "${s.scriptId}: start=${s.enabled}(${s.effectiveCron()}) stop=${s.stopEnabled}(${s.stopCronExpression.ifBlank { "-" }}) maxDurationMin=${s.maxDurationMinutes} repeat=${s.repeat} conflict=${s.conflictPolicy.name} queueTimeoutMin=${s.queueTimeoutMinutes} queued=${s.queuedAtMs > 0L} events(wifi=${s.triggerOnWifiConnected},bt=${s.triggerOnBluetoothConnected},power=${s.triggerOnPowerConnected}) cond(charging=${s.requireCharging},wifi=${s.requireWifi}) retry(max=${s.maxRetryCount},delaySec=${s.retryDelaySeconds},pending=${s.pendingRetryCount}) notify=${s.notifyOnResult}"

    private fun formatChannelHealth(snap: ChannelHealthSnapshot, recentLogs: List<String>): String = buildString {
    append("preferred=${snap.preferredMode.name} active=${snap.activeMode.name} degraded=${snap.isDegraded} ")
    append("heartbeat=${snap.heartbeatRunning} failovers=${snap.failoverCount} recoveries=${snap.recoveryCount} ")
    append("lastEvent=${snap.lastEvent}")
    for ((mode, state) in snap.channelStates) {
        append("\n- ${mode.name}: healthy=${state.healthy} (${state.detail})")
    }
    if (recentLogs.isNotEmpty()) {
        append("\nrecentLogs:")
        for (line in recentLogs) append("\n  $line")
    }
}

private fun formatVariableSummary(v: ScriptVariable): String = buildString {
        append(v.name).append('=').append(v.value).append(" (").append(v.type.token)
        v.min?.let { append(", min=").append(com.xaxaxax.moonclicker.script.ScriptVariableRule.formatNumber(it)) }
        v.max?.let { append(", max=").append(com.xaxaxax.moonclicker.script.ScriptVariableRule.formatNumber(it)) }
        v.step?.let { append(", step=").append(com.xaxaxax.moonclicker.script.ScriptVariableRule.formatNumber(it)) }
        if (v.options.isNotEmpty()) append(", options=").append(v.options.joinToString("/"))
        if (v.label.isNotBlank()) append(", label=").append(v.label)
        append(')')
    }

    companion object {
        const val MAX_LOG_LINES = 500
        const val SCREENSHOT_MAX_EDGE = 1280
        const val MAX_SCRIPT_SOURCE_BYTES = 512 * 1024
        const val MCP_CLIENT = "mcp"
        const val LOG_GRACE_MS = 100L
    }
}

private class SchemaBuilder {
    val properties = LinkedHashMap<String, JsonElement>()
    val required = mutableListOf<String>()

    private fun prop(name: String, type: String, description: String, required: Boolean) {
        properties[name] = buildJsonObject {
            put("type", type)
            put("description", description)
        }
        if (required) this.required += name
    }

    fun int(name: String, description: String, required: Boolean = false) = prop(name, "integer", description, required)
    fun number(name: String, description: String, required: Boolean = false) = prop(name, "number", description, required)
    fun string(name: String, description: String, required: Boolean = false) = prop(name, "string", description, required)
    fun bool(name: String, description: String, required: Boolean = false) = prop(name, "boolean", description, required)
}

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toDoubleOrNull()?.toInt() }

private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** 容错读取标量参数（允许外部 Agent 传数字或布尔而非字符串）。 */
private fun JsonObject.scalarString(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.requireInt(key: String) = int(key) ?: throw ToolError("Missing integer argument: $key")

private fun JsonObject.requireString(key: String) = string(key) ?: throw ToolError("Missing string argument: $key")

private fun textItem(text: String) = buildJsonObject {
    put("type", "text")
    put("text", text)
}

private fun content(vararg items: JsonObject, isError: Boolean = false) = buildJsonObject {
    put("content", JsonArray(items.toList()))
    if (isError) put("isError", true)
}

private fun text(text: String) = content(textItem(text))

private fun errorResult(message: String, code: McpErrorCode = McpErrorCode.INTERNAL_ERROR) = buildJsonObject {
    put("content", JsonArray(listOf(textItem(message))))
    put("isError", true)
    put("errorCode", code.name)
    putJsonObject("error") {
        put("code", code.name)
        put("message", message)
    }
}
