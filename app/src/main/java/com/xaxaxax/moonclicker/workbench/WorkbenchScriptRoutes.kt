package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.script.SafePath
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptMeta
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.TemplateStore
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receiveStream
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber

internal const val MAX_FILE_UPLOAD_BYTES: Long = 32L * 1024 * 1024

/**
 * 有界读取上传流，超过 [maxBytes] 时返回 null，避免恶意/超大上传撑爆 JVM 堆内存。
 */
internal fun InputStream.readBytesBounded(maxBytes: Long): ByteArray? {
    if (maxBytes <= 0L) return null
    val buffer = ByteArray(8192)
    val out = ByteArrayOutputStream()
    var total = 0L
    while (true) {
        val read = read(buffer)
        if (read < 0) break
        total += read
        if (total > maxBytes) {
            return null
        }
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

/**
 * 原子写入字节数组到目标文件：先写同目录 `.tmp`，成功后再原子重命名覆盖；异常时自动清理 `.tmp`。
 */
internal fun writeBytesAtomically(target: File, bytes: ByteArray) {
    val parent = target.parentFile ?: throw IOException("Target has no parent directory: ${target.path}")
    if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
        throw IOException("Failed to create parent directory: ${parent.path}")
    }
    val tmp = File(parent, ".${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
    try {
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            if (!tmp.delete()) {
                Timber.w("Failed to delete fallback temp file %s", tmp.name)
            }
        }
    } catch (e: IOException) {
        runCatching { tmp.delete() }
            .onFailure { Timber.w(it, "Failed to cleanup temp file %s", tmp.name) }
        throw e
    }
}

/** 腳本清單、Script Folder 單檔案讀寫同步、觸發執行，委派給既有的 [ScriptStore]/[ScriptRunner]。 */
fun Route.scriptRoutes(
    scriptsRoot: File,
    scriptRunner: ScriptRunner,
    fileChanges: MutableSharedFlow<ScriptFileChange>,
    maxUploadBytes: Long = MAX_FILE_UPLOAD_BYTES,
) {
    get("/scripts") {
        val scripts = ScriptStore.scan(scriptsRoot).map { script ->
            val mainMtime = script.mainFile.takeIf { it.isFile }?.lastModified() ?: 0L
            val metaMtime = File(script.dir, TemplateStore.META_FILE).takeIf { it.isFile }?.lastModified() ?: 0L
            WorkbenchScriptSummary(
                id = script.id,
                name = script.name,
                templateCount = TemplateStore.list(script.dir).size,
                modifiedMs = maxOf(mainMtime, metaMtime),
            )
        }
        call.respondText(Json.encodeToString(scripts), ContentType.Application.Json)
    }

    // 新增腳本：{id} 直接當資料夾名兼 script.json 的 uniqueId（見 Script.UNIQUE_ID_PATTERN），
    // 兩者共用同一個值就不用另外想一套 id 產生規則。main.lua 給個最小骨架，讓腳本一建立
    // 就是可執行的狀態（uniqueId 缺失會被 ScriptSession.start 擋下來，見 #103）。
    post("/scripts/{id}") {
        val id = call.parameters["id"]
        if (id.isNullOrBlank() || id.startsWith(".") || !Script.UNIQUE_ID_PATTERN.matches(id)) {
            call.respondText(
                "Invalid script id (expects ${Script.UNIQUE_ID_PATTERN.pattern}, not starting with '.')",
                status = HttpStatusCode.BadRequest,
            )
            return@post
        }
        val dir = SafePath.resolve(scriptsRoot, id)?.takeIf { SafePath.isStrictlyInside(scriptsRoot, it) }
        if (dir == null) {
            call.respondText("Invalid script id", status = HttpStatusCode.BadRequest)
            return@post
        }
        if (dir.exists()) {
            call.respondText("Script already exists: $id", status = HttpStatusCode.Conflict)
            return@post
        }
        try {
            dir.mkdirs()
            ScriptStore.writeTextAtomically(File(dir, Script.MAIN_FILE), "-- $id\n")
            ScriptStore.writeTextAtomically(File(dir, Script.META_FILE), Json.encodeToString(ScriptMeta(uniqueId = id)))
            call.respondText("Created", status = HttpStatusCode.Created)
        } catch (e: IOException) {
            Timber.w(e, "Failed to create script %s", id)
            ScriptStore.safeDeleteScriptDir(scriptsRoot, dir)
            call.respondText(e.message ?: "Failed to create script", status = HttpStatusCode.InternalServerError)
        }
    }

    // 刪除整個腳本：VS Code 那邊整個腳本資料夾被刪掉時用。單檔案的 DELETE 不接受空路徑，
    // 刪不到資料夾本身。這支腳本執行中時拒絕。
    delete("/scripts/{id}") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@delete
        }
        if (scriptRunner.isRunning(script.id)) {
            call.respondText("Script is running", status = HttpStatusCode.Conflict)
            return@delete
        }
        if (!ScriptStore.safeDeleteScriptDir(scriptsRoot, script.dir)) {
            call.respondText("Failed to delete", status = HttpStatusCode.InternalServerError)
            return@delete
        }
        // 空路徑代表整個腳本。
        fileChanges.tryEmit(ScriptFileChange(script.id, "", ScriptFileChangeKind.DELETED))
        call.respondText("OK")
    }

    // Script Folder 單檔案讀寫（見 vscode-local-mirror-plan）：VS Code 端維護一份本機
    // 鏡像資料夾，靠這幾個路由跟裝置做背景同步——取代整包 zip 的 export/import，
    // 也取代直接把這份 API 接成 vscode.FileSystemProvider 的做法（LuaLS 讀不到
    // virtual scheme，見 vscode-fsprovider-plan E2）。
    get("/scripts/{id}/tree") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@get
        }
        val entries = script.dir.walkTopDown()
            .filter { file ->
                file != script.dir &&
                    !file.name.endsWith(".tmp") &&
                    SafePath.isStrictlyInside(script.dir, file)
            }
            .mapNotNull { file ->
                runCatching {
                    ScriptTreeEntry(
                        path = file.relativeTo(script.dir).invariantSeparatorsPath,
                        size = if (file.isFile) file.length() else 0L,
                        mtimeMs = file.lastModified(),
                        isDirectory = file.isDirectory,
                        // VS Code 端拿這個判斷 self-echo（自己剛推上去的改動不用重新下載）
                        // 跟要不要跳過某個檔案的 pull，見 vscode-local-mirror-plan Q2。
                        sha256 = if (file.isFile) file.sha256Hex() else "",
                    )
                }.onFailure { err ->
                    Timber.w(err, "Skipping unreadable tree entry %s/%s", script.id, file.name)
                }.getOrNull()
            }
            .toList()
        call.respondText(Json.encodeToString(entries), ContentType.Application.Json)
    }

    get("/scripts/{id}/files/{path...}") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@get
        }
        val relativePath = call.filePathParam()
        if (relativePath.any { it.code < 0x20 }) {
            call.respondText("Invalid path", status = HttpStatusCode.BadRequest)
            return@get
        }
        val target = SafePath.resolve(script.dir, relativePath)
        if (target == null || !SafePath.isStrictlyInside(script.dir, target) || !target.isFile) {
            call.respondText("File not found", status = HttpStatusCode.NotFound)
            return@get
        }
        if (target.length() > maxUploadBytes) {
            call.respondText(
                "File exceeds maximum download size ($maxUploadBytes bytes)",
                status = HttpStatusCode.PayloadTooLarge,
            )
            return@get
        }
        val bytes = try {
            target.inputStream().use { it.readBytesBounded(maxUploadBytes) }
        } catch (e: IOException) {
            Timber.w(e, "Failed to read script file %s/%s", script.id, relativePath)
            call.respondText(e.message ?: "Failed to read file", status = HttpStatusCode.InternalServerError)
            return@get
        }
        if (bytes == null) {
            call.respondText(
                "File exceeds maximum download size ($maxUploadBytes bytes)",
                status = HttpStatusCode.PayloadTooLarge,
            )
            return@get
        }
        call.respondBytes(bytes)
    }

    put("/scripts/{id}/files/{path...}") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@put
        }
        val relativePath = call.filePathParam()
        val target = SafePath.resolve(script.dir, relativePath)
        if (target == null || relativePath.isBlank() || relativePath.any { it.code < 0x20 } || !SafePath.isStrictlyInside(script.dir, target)) {
            call.respondText("Invalid path", status = HttpStatusCode.BadRequest)
            return@put
        }
        if (target.isDirectory) {
            call.respondText("Path is a directory", status = HttpStatusCode.Conflict)
            return@put
        }
        val bytes = call.receiveStream().use { it.readBytesBounded(maxUploadBytes) }
        if (bytes == null) {
            call.respondText(
                "File exceeds maximum upload size ($maxUploadBytes bytes)",
                status = HttpStatusCode.PayloadTooLarge,
            )
            return@put
        }
        val existed = target.isFile
        try {
            writeBytesAtomically(target, bytes)
        } catch (e: IOException) {
            Timber.w(e, "Failed to write script file %s/%s", script.id, relativePath)
            call.respondText(e.message ?: "Failed to write file", status = HttpStatusCode.InternalServerError)
            return@put
        }
        fileChanges.tryEmit(
            ScriptFileChange(script.id, relativePath, if (existed) ScriptFileChangeKind.CHANGED else ScriptFileChangeKind.CREATED)
        )
        call.respondText("OK")
    }

    delete("/scripts/{id}/files/{path...}") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@delete
        }
        val relativePath = call.filePathParam()
        val target = SafePath.resolve(script.dir, relativePath)
        if (target == null || relativePath.isBlank() || relativePath.any { it.code < 0x20 } || !SafePath.isStrictlyInside(script.dir, target)) {
            call.respondText("Invalid path", status = HttpStatusCode.BadRequest)
            return@delete
        }
        if (!target.exists()) {
            call.respondText("File not found", status = HttpStatusCode.NotFound)
            return@delete
        }
        if (!target.deleteRecursively()) {
            Timber.w("Failed to delete script file %s/%s", script.id, relativePath)
            call.respondText("Failed to delete", status = HttpStatusCode.InternalServerError)
            return@delete
        }
        fileChanges.tryEmit(ScriptFileChange(script.id, relativePath, ScriptFileChangeKind.DELETED))
        call.respondText("OK")
    }

    post("/scripts/{id}/mkdir/{path...}") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@post
        }
        val relativePath = call.filePathParam()
        val target = SafePath.resolve(script.dir, relativePath)
        if (target == null || relativePath.isBlank() || relativePath.any { it.code < 0x20 } || !SafePath.isStrictlyInside(script.dir, target)) {
            call.respondText("Invalid path", status = HttpStatusCode.BadRequest)
            return@post
        }
        if (target.isFile) {
            call.respondText("Path already exists as a file", status = HttpStatusCode.Conflict)
            return@post
        }
        val existed = target.isDirectory
        if (!target.mkdirs() && !target.isDirectory) {
            Timber.w("Failed to mkdir %s/%s", script.id, relativePath)
            call.respondText("Failed to create directory", status = HttpStatusCode.InternalServerError)
            return@post
        }
        if (!existed) {
            fileChanges.tryEmit(ScriptFileChange(script.id, relativePath, ScriptFileChangeKind.CREATED))
        }
        call.respondText("OK")
    }

    // body 是 JSON {"from": "...", "to": "...", "overwrite": false}——跟 mkdir/files 不同，
    // 來源與目的地都是欄位，不適合塞進路徑本身。
    post("/scripts/{id}/rename") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@post
        }
        val body = runCatching { Json.decodeFromString<RenameRequest>(call.receiveText()) }.getOrNull()
        if (body == null ||
            body.from.isBlank() ||
            body.to.isBlank() ||
            body.from.any { it.code < 0x20 } ||
            body.to.any { it.code < 0x20 }
        ) {
            call.respondText("Invalid request body", status = HttpStatusCode.BadRequest)
            return@post
        }
        val source = SafePath.resolve(script.dir, body.from)
        val destination = SafePath.resolve(script.dir, body.to)
        if (source == null ||
            destination == null ||
            !SafePath.isStrictlyInside(script.dir, source) ||
            !SafePath.isStrictlyInside(script.dir, destination) ||
            !source.exists()
        ) {
            call.respondText("Invalid rename request", status = HttpStatusCode.BadRequest)
            return@post
        }
        val sourceCanonical = source.canonicalFile
        val destCanonical = destination.canonicalFile
        if (sourceCanonical == destCanonical) {
            call.respondText("OK")
            return@post
        }
        if (source.isDirectory && SafePath.isStrictlyInside(source, destination)) {
            call.respondText("Cannot move directory into itself", status = HttpStatusCode.BadRequest)
            return@post
        }
        if (destination.exists() && !body.overwrite) {
            call.respondText("Destination already exists", status = HttpStatusCode.Conflict)
            return@post
        }
        destination.parentFile?.mkdirs()
        var backup: File? = null
        if (destination.exists()) {
            val candidate = File(
                destination.parentFile ?: script.dir,
                ".${destination.name}.${UUID.randomUUID().toString().take(8)}.bak.tmp",
            )
            if (destination.renameTo(candidate)) {
                backup = candidate
            } else if (!destination.deleteRecursively()) {
                Timber.w("Failed to clear existing destination before rename %s/%s", script.id, body.to)
                call.respondText("Failed to rename", status = HttpStatusCode.InternalServerError)
                return@post
            }
        }
        if (!source.renameTo(destination)) {
            if (backup != null && !backup.renameTo(destination)) {
                Timber.w("Failed to restore backup %s after rename failure", backup.name)
            }
            Timber.w("Failed to rename %s/%s -> %s", script.id, body.from, body.to)
            call.respondText("Failed to rename", status = HttpStatusCode.InternalServerError)
            return@post
        }
        if (backup != null && !backup.deleteRecursively()) {
            Timber.w("Failed to cleanup rename backup %s", backup.name)
        }
        fileChanges.tryEmit(ScriptFileChange(script.id, body.from, ScriptFileChangeKind.DELETED))
        fileChanges.tryEmit(ScriptFileChange(script.id, body.to, ScriptFileChangeKind.CREATED))
        call.respondText("OK")
    }

    // 觸發執行（見 #61）：統一經過既有 ScriptSession，不建立第二條執行路徑——
    // 透過 VS Code 觸發跟透過 App UI 觸發，都會是同一個 ScriptSession.start()。
    post("/scripts/{id}/run") {
        val script = call.parameters["id"]?.let { id -> ScriptStore.scan(scriptsRoot).find { it.id == id } }
        if (script == null) {
            call.respondText("Script not found", status = HttpStatusCode.NotFound)
            return@post
        }
        call.respondStart(script.id, scriptRunner.start(script))
    }

    // 停止 `?script=` 指定的腳本，沒指定就全部停。沒有在跑時呼叫也不報錯。
    post("/run/stop") {
        scriptRunner.stop(call.request.queryParameters["script"])
        call.respondText("Stopped")
    }
}

/**
 * 啟動結果對應的回應。202 的 body 是腳本 id（vision-test 之類的暫存腳本，呼叫端停止時要用）；
 * 目標顯示器被佔用或這支腳本已在跑時回 409，訊息帶上佔用的腳本。
 */
internal suspend fun ApplicationCall.respondStart(scriptId: String, outcome: ScriptStartOutcome) = when (outcome) {
    ScriptStartOutcome.Started -> respondText(scriptId, status = HttpStatusCode.Accepted)
    ScriptStartOutcome.AlreadyRunning -> respondText("Script is already running: $scriptId", status = HttpStatusCode.Conflict)
    is ScriptStartOutcome.DisplayBusy ->
        respondText("Display ${outcome.displayId} is running ${outcome.scriptId}", status = HttpStatusCode.Conflict)
    is ScriptStartOutcome.Failed -> respondText(outcome.message, status = HttpStatusCode.InternalServerError)
}
