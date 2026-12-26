package com.xaxaxax.moonclicker.script

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
data class BackupScriptSummary(
    val id: String,
    val name: String,
    val uniqueId: String? = null,
    val fileCount: Int = 0,
    val hasKv: Boolean = false,
    val templateCount: Int = 0,
)

@Serializable
data class BackupManifest(
    val magic: String = FullBackupArchive.MAGIC,
    val formatVersion: Int = FullBackupArchive.FORMAT_VERSION,
    val createdAtMs: Long = 0L,
    val appVersionName: String = "",
    val scriptCount: Int = 0,
    val globalKvCount: Int = 0,
    val templateFileCount: Int = 0,
    val hasOrganization: Boolean = false,
    val hasSubscriptions: Boolean = false,
    val hasSchedules: Boolean = false,
    val scripts: List<BackupScriptSummary> = emptyList(),
)

enum class BackupImportMode {
    /** 仅导入新脚本与缺失配置，跳过已存在的同名或同 uniqueId 脚本。 */
    MERGE_SKIP_EXISTING,
    /** 原子覆盖同名或同 uniqueId 脚本，并覆盖全局 KV 与配置文件。 */
    OVERWRITE_EXISTING,
}

data class BackupExportSummary(
    val manifest: BackupManifest,
    val totalEntries: Int,
    val totalBytes: Long,
)

sealed interface BackupInspectResult {
    data class Success(
        val manifest: BackupManifest,
        val conflictingScriptIds: List<String>,
    ) : BackupInspectResult

    data class Failed(val reason: String) : BackupInspectResult
}

data class BackupImportSummary(
    val importedScripts: List<String>,
    val overwrittenScripts: List<String>,
    val skippedScripts: List<String>,
    val restoredGlobalKvCount: Int,
    val restoredOrganization: Boolean,
    val restoredSubscriptions: Boolean,
    val restoredScheduleCount: Int,
    val warnings: List<String> = emptyList(),
) {
    val totalActiveScripts: Int
        get() = importedScripts.size + overwrittenScripts.size
}

sealed interface BackupImportResult {
    data class Success(val summary: BackupImportSummary) : BackupImportResult
    data class Failed(val reason: String) : BackupImportResult
}

/**
 * `.mcbackup` 整机脚本与配置一键迁移归档引擎（M5-7）。
 *
 * 打包与恢复范围：
 * - `scripts/<scriptId>/...`：全部脚本源码、`script.json`、`templates.json`、模板图片及脚本私有 KV（`.moonclicker_kv.json`）
 * - `kv/<namespace>.json`：跨脚本共享的全局持久化变量（Lua `data.*` 命名空间）
 * - `config/script_organization.json`：分组标签与置顶收藏
 * - `config/script_subscriptions.json`：远程脚本订阅源配置
 * - `config/schedules.json`：定时任务与系统事件触发规则
 * - `manifest.json`：格式魔数、版本号与摘要清单
 *
 * 安全底线：
 * - 不打包敏感凭据（如 `WorkbenchAuthStore` 令牌）与运行日志。
 * - 导出过滤 `.tmp` 临时文件并阻止符号链接越界打包。
 * - 解压严格经由 [SafePath.resolve] 阻断 ZipSlip，并执行条目数、总大小与单配置文件体积上限校验。
 * - 导入前强制通过 [LuaSyntaxChecker.checkDirectory] 全量静态语法预检，并在覆盖配置前校验 JSON 合法性。
 * - 所有导出/导入与失败事件均落盘至 [PersistentLogStore] (`_system_backup`)。
 */
object FullBackupArchive {

    const val FILE_EXTENSION = ".mcbackup"
    const val MAGIC = "moonclicker-backup"
    const val FORMAT_VERSION = 1
    const val MANIFEST_ENTRY = "manifest.json"
    const val SCRIPTS_PREFIX = "scripts/"
    const val GLOBAL_KV_PREFIX = "kv/"
    const val ORG_ENTRY = "config/script_organization.json"
    const val SUBS_ENTRY = "config/script_subscriptions.json"
    const val SCHEDULES_ENTRY = "config/schedules.json"
    const val LOG_CHANNEL_ID = "_system_backup"
    const val SCRIPT_KV_FILE_NAME = ".moonclicker_kv.json"

    private const val MAX_ENTRIES = 10_000
    private const val MAX_TOTAL_BYTES = 500L * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
    private const val MAX_CONFIG_FILE_BYTES = 4L * 1024 * 1024
    private const val MAX_META_BYTES = 1L * 1024 * 1024
    private const val DEFAULT_ORPHAN_STAGING_AGE_MS = 60L * 60L * 1000L
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "bmp")

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val compactJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        prettyPrint = false
    }

    /**
     * 将整机脚本、模板、持久化变量与配置打包写入 [output]（`.mcbackup` ZIP 格式）。
     */
    fun export(
        scriptsRoot: File,
        globalKvDir: File? = null,
        organizationFile: File? = null,
        subscriptionsFile: File? = null,
        schedulesJson: String? = null,
        appVersionName: String = "",
        output: OutputStream,
        logStore: PersistentLogStore? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): Result<BackupExportSummary> = runCatching {
        val scriptDirs = listValidScriptDirs(scriptsRoot)
        val scriptSummaries = ArrayList<BackupScriptSummary>(scriptDirs.size)
        val scriptFileEntries = ArrayList<Pair<String, File>>()
        var totalTemplates = 0

        for (dir in scriptDirs) {
            val dirRootPath = dir.canonicalFile.toPath()
            val meta = readScriptMeta(File(dir, Script.META_FILE))
            val files = dir.walkTopDown()
                .filter { file ->
                    if (!file.isFile || file.name.endsWith(".tmp", ignoreCase = true)) return@filter false
                    runCatching { file.canonicalFile.toPath().startsWith(dirRootPath) }.getOrDefault(false)
                }
                .sortedBy { dirRootPath.relativize(it.canonicalFile.toPath()).toString().replace('\\', '/') }
                .toList()
            var templateCount = 0
            var hasKv = false
            for (file in files) {
                val rel = dirRootPath.relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')
                if (file.name == SCRIPT_KV_FILE_NAME) hasKv = true
                if (file.extension.lowercase() in IMAGE_EXTENSIONS) {
                    templateCount++
                    totalTemplates++
                }
                scriptFileEntries.add("$SCRIPTS_PREFIX${dir.name}/$rel" to file)
            }
            scriptSummaries.add(
                BackupScriptSummary(
                    id = dir.name,
                    name = meta?.name?.takeIf { it.isNotBlank() } ?: dir.name,
                    uniqueId = meta?.uniqueId?.takeIf { Script.UNIQUE_ID_PATTERN.matches(it) },
                    fileCount = files.size,
                    hasKv = hasKv,
                    templateCount = templateCount,
                ),
            )
        }

        val globalKvRootPath = globalKvDir?.takeIf { it.isDirectory }?.canonicalFile?.toPath()
        val globalKvFiles = globalKvDir
            ?.takeIf { it.isDirectory && globalKvRootPath != null }
            ?.listFiles()
            ?.filter { file ->
                if (!file.isFile || !file.extension.equals("json", ignoreCase = true) ||
                    file.name.endsWith(".tmp", ignoreCase = true)
                ) {
                    return@filter false
                }
                runCatching { file.canonicalFile.toPath().startsWith(globalKvRootPath!!) }.getOrDefault(false)
            }
            ?.sortedBy { it.name }
            .orEmpty()

        val orgPayload = organizationFile?.let { readBoundedUtf8(it, MAX_CONFIG_FILE_BYTES) }?.takeIf { it.isNotBlank() }
        val subsPayload = subscriptionsFile?.let { readBoundedUtf8(it, MAX_CONFIG_FILE_BYTES) }?.takeIf { it.isNotBlank() }
        val schedulesPayload = schedulesJson?.trim()?.takeIf { it.isNotEmpty() && it != "[]" }

        val manifest = BackupManifest(
            magic = MAGIC,
            formatVersion = FORMAT_VERSION,
            createdAtMs = nowMs,
            appVersionName = appVersionName,
            scriptCount = scriptSummaries.size,
            globalKvCount = globalKvFiles.size,
            templateFileCount = totalTemplates,
            hasOrganization = orgPayload != null,
            hasSubscriptions = subsPayload != null,
            hasSchedules = schedulesPayload != null,
            scripts = scriptSummaries,
        )

        var totalEntries = 0
        var totalBytes = 0L

        ZipOutputStream(output).use { zip ->
            fun writeBytesEntry(entryName: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(entryName))
                try {
                    zip.write(bytes)
                } finally {
                    zip.closeEntry()
                }
                totalEntries++
                totalBytes += bytes.size
            }

            fun writeFileEntry(entryName: String, file: File) {
                zip.putNextEntry(ZipEntry(entryName))
                try {
                    file.inputStream().use { input ->
                        totalBytes += input.copyTo(zip)
                    }
                } finally {
                    zip.closeEntry()
                }
                totalEntries++
            }

            // 1. manifest.json 置于首条，便于 inspect 快速预览
            writeBytesEntry(MANIFEST_ENTRY, json.encodeToString(manifest).toByteArray(Charsets.UTF_8))

            // 2. 脚本与模板、脚本私有 KV
            for ((entryName, file) in scriptFileEntries) {
                writeFileEntry(entryName, file)
            }

            // 3. 全局 KV 命名空间
            for (kvFile in globalKvFiles) {
                writeFileEntry("$GLOBAL_KV_PREFIX${kvFile.name}", kvFile)
            }

            // 4. 分组标签 / 订阅源 / 定时任务配置
            if (orgPayload != null) {
                writeBytesEntry(ORG_ENTRY, orgPayload.toByteArray(Charsets.UTF_8))
            }
            if (subsPayload != null) {
                writeBytesEntry(SUBS_ENTRY, subsPayload.toByteArray(Charsets.UTF_8))
            }
            if (schedulesPayload != null) {
                writeBytesEntry(SCHEDULES_ENTRY, schedulesPayload.toByteArray(Charsets.UTF_8))
            }
        }

        val summary = BackupExportSummary(
            manifest = manifest,
            totalEntries = totalEntries,
            totalBytes = totalBytes,
        )
        logStore?.appendSystem(
            LOG_CHANNEL_ID,
            "BACKUP_EXPORT",
            "导出成功: scripts=${manifest.scriptCount}, globalKv=${manifest.globalKvCount}, " +
                "templates=${manifest.templateFileCount}, entries=$totalEntries, bytes=$totalBytes",
        )
        summary
    }.onFailure { err ->
        Timber.w(err, "Full backup export failed")
        logStore?.appendSystem(
            LOG_CHANNEL_ID,
            "BACKUP_EXPORT_ERROR",
            "导出失败: ${err.message ?: err.javaClass.simpleName}",
        )
    }

    /**
     * 只读预览 `.mcbackup` 归档清单，并可选比对本机 [scriptsRoot] 找出冲突脚本。
     */
    fun inspect(input: InputStream, scriptsRoot: File? = null): BackupInspectResult {
        return try {
            var entries = 0
            var manifestText: String? = null
            ZipInputStream(input).use { zip ->
                var entry: ZipEntry? = zip.nextEntry
                while (entry != null) {
                    try {
                        if (++entries > MAX_ENTRIES) {
                            return BackupInspectResult.Failed("备份包条目过多（超过 $MAX_ENTRIES）")
                        }
                        if (!isSafeRelativeEntryName(entry.name)) {
                            return BackupInspectResult.Failed("备份包包含不安全路径: ${entry.name}")
                        }
                        if (!entry.isDirectory && entry.name == MANIFEST_ENTRY) {
                            val bytes = readBoundedBytes(zip, MAX_MANIFEST_BYTES)
                                ?: return BackupInspectResult.Failed("manifest.json 体积超过上限")
                            manifestText = bytes.toString(Charsets.UTF_8)
                        }
                    } finally {
                        runCatching { zip.closeEntry() }
                    }
                    entry = zip.nextEntry
                }
            }

            val raw = manifestText ?: return BackupInspectResult.Failed("无效的 .mcbackup 备份包：缺少 manifest.json")
            val manifest = parseAndValidateManifest(raw)
                ?: return BackupInspectResult.Failed("不支持或损坏的 .mcbackup 清单格式")

            val conflicts = if (scriptsRoot != null && scriptsRoot.isDirectory) {
                val existingDirs = listValidScriptDirs(scriptsRoot)
                val existingIds = existingDirs.map { it.name }.toSet()
                val existingUniqueIds = existingDirs.mapNotNull { dir ->
                    readScriptMeta(File(dir, Script.META_FILE))?.uniqueId
                }.toSet()
                manifest.scripts.filter { s ->
                    s.id in existingIds || (s.uniqueId != null && s.uniqueId in existingUniqueIds)
                }.map { it.id }
            } else {
                emptyList()
            }

            BackupInspectResult.Success(manifest = manifest, conflictingScriptIds = conflicts)
        } catch (e: IOException) {
            Timber.w(e, "Failed to inspect .mcbackup archive")
            BackupInspectResult.Failed("读取备份包失败: ${e.message ?: "IO 错误"}")
        } catch (e: Exception) {
            Timber.w(e, "Failed to parse .mcbackup archive")
            BackupInspectResult.Failed("解析备份包失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 从 `.mcbackup` 归档恢复脚本、模板、持久化变量与配置。
     */
    fun import(
        input: InputStream,
        scriptsRoot: File,
        globalKvDir: File? = null,
        organizationFile: File? = null,
        subscriptionsFile: File? = null,
        onImportSchedules: ((rawJson: String, overwrite: Boolean) -> Int)? = null,
        mode: BackupImportMode = BackupImportMode.MERGE_SKIP_EXISTING,
        checkSyntax: Boolean = true,
        logStore: PersistentLogStore? = null,
    ): BackupImportResult {
        scriptsRoot.mkdirs()
        val stagingDir = File(scriptsRoot, "${AtomicScriptTransaction.MCBACKUP_IMPORT_PREFIX}${UUID.randomUUID()}")
        stagingDir.deleteRecursively()
        if (!stagingDir.mkdirs()) {
            val msg = "无法创建备份导入暂存目录"
            logStore?.appendSystem(LOG_CHANNEL_ID, "BACKUP_IMPORT_ERROR", msg)
            return BackupImportResult.Failed(msg)
        }

        try {
            val extractErr = extractZipSecurely(input, stagingDir)
            if (extractErr != null) {
                logStore?.appendSystem(LOG_CHANNEL_ID, "BACKUP_IMPORT_ERROR", extractErr)
                return BackupImportResult.Failed(extractErr)
            }

            val manifestFile = File(stagingDir, MANIFEST_ENTRY)
            if (!manifestFile.isFile) {
                val msg = "无效的 .mcbackup 备份包：缺少 manifest.json"
                logStore?.appendSystem(LOG_CHANNEL_ID, "BACKUP_IMPORT_ERROR", msg)
                return BackupImportResult.Failed(msg)
            }
            val manifestText = readBoundedUtf8(manifestFile, MAX_MANIFEST_BYTES.toLong())
                ?: run {
                    val msg = "manifest.json 体积超过上限或无法读取"
                    logStore?.appendSystem(LOG_CHANNEL_ID, "BACKUP_IMPORT_ERROR", msg)
                    return BackupImportResult.Failed(msg)
                }
            val manifest = parseAndValidateManifest(manifestText)
                ?: run {
                    val msg = "不支持或损坏的 .mcbackup 清单格式"
                    logStore?.appendSystem(LOG_CHANNEL_ID, "BACKUP_IMPORT_ERROR", msg)
                    return BackupImportResult.Failed(msg)
                }

            val stagedScriptsRoot = File(stagingDir, "scripts")
            val candidateScriptDirs = if (stagedScriptsRoot.isDirectory) {
                stagedScriptsRoot.listFiles()
                    ?.filter { it.isDirectory && !AtomicScriptTransaction.isInternalDirName(it.name) }
                    ?.sortedBy { it.name }
                    .orEmpty()
            } else {
                emptyList()
            }

            // 预检阶段：确保所有脚本包含 main.lua 且通过 Lua 5.4 静态语法校验后再落地，避免半成品污染
            val warnings = ArrayList<String>()
            val validCandidates = ArrayList<File>(candidateScriptDirs.size)
            for (candidate in candidateScriptDirs) {
                if (!File(candidate, Script.MAIN_FILE).isFile) {
                    warnings.add("跳过缺少 ${Script.MAIN_FILE} 的目录: ${candidate.name}")
                    continue
                }
                if (checkSyntax) {
                    val syntaxResult = LuaSyntaxChecker.checkDirectory(candidate)
                    if (syntaxResult is LuaSyntaxResult.Invalid) {
                        val msg = "脚本 ${candidate.name} Lua 语法预检失败，已中止导入: ${syntaxResult.formatSummary()}"
                        logStore?.appendSystem(LOG_CHANNEL_ID, "BACKUP_IMPORT_ERROR", msg)
                        return BackupImportResult.Failed(msg)
                    }
                }
                validCandidates.add(candidate)
            }

            val importedScripts = ArrayList<String>()
            val overwrittenScripts = ArrayList<String>()
            val skippedScripts = ArrayList<String>()

            val overwrite = mode == BackupImportMode.OVERWRITE_EXISTING

            for (candidate in validCandidates) {
                val candidateMeta = readScriptMeta(File(candidate, Script.META_FILE))
                val candidateUniqueId = candidateMeta?.uniqueId?.takeIf { Script.UNIQUE_ID_PATTERN.matches(it) }
                val existingByUid = candidateUniqueId?.let { findScriptByUniqueId(scriptsRoot, it) }
                val safeName = ScriptArchive.sanitizeId(candidate.name)
                val existingByName = File(scriptsRoot, safeName).takeIf { it.isDirectory }
                val conflictDir = existingByUid ?: existingByName

                if (conflictDir != null) {
                    if (!overwrite) {
                        skippedScripts.add(candidate.name)
                        continue
                    }
                    AtomicScriptTransaction.commitStagingDir(
                        root = scriptsRoot,
                        targetDirName = conflictDir.name,
                        stagingDir = candidate,
                        overwrite = true,
                    )
                    overwrittenScripts.add(conflictDir.name)
                } else {
                    AtomicScriptTransaction.commitStagingDir(
                        root = scriptsRoot,
                        targetDirName = safeName,
                        stagingDir = candidate,
                        overwrite = false,
                    )
                    importedScripts.add(safeName)
                }
            }

            // 恢复全局 KV 命名空间（先校验体积与合法 JSON，避免超大或损坏文件污染既有存储）
            var restoredGlobalKvCount = 0
            val stagedKvDir = File(stagingDir, "kv")
            if (globalKvDir != null && stagedKvDir.isDirectory) {
                globalKvDir.mkdirs()
                val kvFiles = stagedKvDir.listFiles()
                    ?.filter { it.isFile && it.extension.equals("json", ignoreCase = true) }
                    ?.sortedBy { it.name }
                    .orEmpty()
                for (kvFile in kvFiles) {
                    val target = SafePath.resolve(globalKvDir, kvFile.name) ?: continue
                    if (target.exists() && !overwrite) continue
                    val payload = readBoundedUtf8(kvFile, MAX_CONFIG_FILE_BYTES)
                    if (payload == null) {
                        warnings.add("跳过体积超限的全局 KV 文件: ${kvFile.name}")
                        continue
                    }
                    if (!isValidJsonObject(payload)) {
                        warnings.add("跳过损坏的全局 KV 文件: ${kvFile.name}")
                        continue
                    }
                    ScriptStore.writeTextAtomically(target, payload)
                    restoredGlobalKvCount++
                }
            }

            // 恢复分组标签与置顶收藏（先校验体积与合法 JSON Object）
            var restoredOrganization = false
            val stagedOrgFile = File(stagingDir, ORG_ENTRY)
            if (organizationFile != null && stagedOrgFile.isFile) {
                val incoming = readBoundedUtf8(stagedOrgFile, MAX_CONFIG_FILE_BYTES)
                if (incoming == null) {
                    warnings.add("跳过体积超限的分组配置: $ORG_ENTRY")
                } else if (incoming.isNotBlank()) {
                    if (!isValidJsonObject(incoming)) {
                        warnings.add("跳过损坏的分组配置: $ORG_ENTRY")
                    } else if (overwrite || !organizationFile.isFile) {
                        ScriptStore.writeTextAtomically(organizationFile, incoming)
                        restoredOrganization = true
                    } else {
                        val existingOrg = readBoundedUtf8(organizationFile, MAX_CONFIG_FILE_BYTES)
                        val merged = existingOrg?.let { mergeOrganizationJson(it, incoming) }
                        if (merged != null) {
                            ScriptStore.writeTextAtomically(organizationFile, merged)
                            restoredOrganization = true
                        }
                    }
                }
            }

            // 恢复订阅源（先校验体积与合法 JSON Array）
            var restoredSubscriptions = false
            val stagedSubsFile = File(stagingDir, SUBS_ENTRY)
            if (subscriptionsFile != null && stagedSubsFile.isFile) {
                val incoming = readBoundedUtf8(stagedSubsFile, MAX_CONFIG_FILE_BYTES)
                if (incoming == null) {
                    warnings.add("跳过体积超限的订阅源配置: $SUBS_ENTRY")
                } else if (incoming.isNotBlank()) {
                    if (!isValidJsonArray(incoming)) {
                        warnings.add("跳过损坏的订阅源配置: $SUBS_ENTRY")
                    } else if (overwrite || !subscriptionsFile.isFile) {
                        ScriptStore.writeTextAtomically(subscriptionsFile, incoming)
                        restoredSubscriptions = true
                    } else {
                        val existingSubs = readBoundedUtf8(subscriptionsFile, MAX_CONFIG_FILE_BYTES)
                        val merged = existingSubs?.let { mergeSubscriptionsJson(it, incoming) }
                        if (merged != null) {
                            ScriptStore.writeTextAtomically(subscriptionsFile, merged)
                            restoredSubscriptions = true
                        }
                    }
                }
            }

            // 恢复定时任务（先校验体积与 JSON 数组合法性，并隔离回调异常防止已提交脚本与配置被误报整包失败）
            var restoredScheduleCount = 0
            val stagedSchedulesFile = File(stagingDir, SCHEDULES_ENTRY)
            if (onImportSchedules != null && stagedSchedulesFile.isFile) {
                val rawSchedules = readBoundedUtf8(stagedSchedulesFile, MAX_CONFIG_FILE_BYTES)?.trim()
                if (rawSchedules == null) {
                    warnings.add("跳过体积超限的定时任务配置: $SCHEDULES_ENTRY")
                } else if (rawSchedules.isNotEmpty()) {
                    if (!isValidJsonArray(rawSchedules)) {
                        warnings.add("跳过损坏的定时任务配置: $SCHEDULES_ENTRY")
                    } else {
                        restoredScheduleCount = runCatching {
                            onImportSchedules(rawSchedules, overwrite).coerceAtLeast(0)
                        }.onFailure { err ->
                            Timber.w(err, "Failed to restore schedules during backup import")
                            warnings.add("恢复定时任务失败: ${err.message ?: err.javaClass.simpleName}")
                        }.getOrDefault(0)
                    }
                }
            }

            val summary = BackupImportSummary(
                importedScripts = importedScripts,
                overwrittenScripts = overwrittenScripts,
                skippedScripts = skippedScripts,
                restoredGlobalKvCount = restoredGlobalKvCount,
                restoredOrganization = restoredOrganization,
                restoredSubscriptions = restoredSubscriptions,
                restoredScheduleCount = restoredScheduleCount,
                warnings = warnings,
            )
            logStore?.appendSystem(
                LOG_CHANNEL_ID,
                "BACKUP_IMPORT",
                "导入成功(mode=$mode, manifestScripts=${manifest.scriptCount}): " +
                    "imported=${importedScripts.size}, overwritten=${overwrittenScripts.size}, " +
                    "skipped=${skippedScripts.size}, globalKv=$restoredGlobalKvCount, " +
                    "org=$restoredOrganization, subs=$restoredSubscriptions, schedules=$restoredScheduleCount",
            )
            return BackupImportResult.Success(summary)
        } catch (e: Exception) {
            Timber.w(e, "Full backup import failed")
            val msg = "导入备份失败: ${e.message ?: e.javaClass.simpleName}"
            logStore?.appendSystem(LOG_CHANNEL_ID, "BACKUP_IMPORT_ERROR", msg)
            return BackupImportResult.Failed(msg)
        } finally {
            if (stagingDir.exists() && !stagingDir.deleteRecursively()) {
                Timber.w("Failed to delete backup import staging dir: %s", stagingDir.name)
            }
        }
    }

    /** 清理 [scriptsRoot] 下因异常中断残留的过期 `.mcbackup-import-*` 暂存目录，返回删除数量。 */
    fun cleanupOrphanStagingDirs(
        scriptsRoot: File,
        maxAgeMs: Long = DEFAULT_ORPHAN_STAGING_AGE_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        if (!scriptsRoot.isDirectory) return 0
        var removed = 0
        scriptsRoot.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(AtomicScriptTransaction.MCBACKUP_IMPORT_PREFIX) }
            ?.forEach { dir ->
                val ageMs = nowMs - dir.lastModified()
                if (maxAgeMs <= 0L || ageMs >= maxAgeMs) {
                    if (dir.deleteRecursively()) {
                        removed++
                    } else {
                        Timber.w("Failed to delete orphan backup staging dir: %s", dir.name)
                    }
                }
            }
        return removed
    }

    private fun extractZipSecurely(input: InputStream, stagingDir: File): String? {
        return try {
            var entries = 0
            var totalBytes = 0L
            ZipInputStream(input).use { zip ->
                var entry: ZipEntry? = zip.nextEntry
                while (entry != null) {
                    try {
                        if (++entries > MAX_ENTRIES) {
                            return "备份包条目过多（超过 $MAX_ENTRIES）"
                        }
                        if (!isSafeRelativeEntryName(entry.name)) {
                            return "备份包包含不安全路径: ${entry.name}"
                        }
                        val target = SafePath.resolve(stagingDir, entry.name)
                            ?: return "备份包包含不安全路径: ${entry.name}"
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            target.outputStream().use { out ->
                                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read <= 0) break
                                    totalBytes += read
                                    if (totalBytes > MAX_TOTAL_BYTES) {
                                        return "备份包解压体积超过安全上限"
                                    }
                                    out.write(buffer, 0, read)
                                }
                            }
                        }
                    } finally {
                        runCatching { zip.closeEntry() }
                    }
                    entry = zip.nextEntry
                }
            }
            null
        } catch (e: IOException) {
            Timber.w(e, "Failed to extract .mcbackup zip")
            "读取备份包失败: ${e.message ?: "IO 错误"}"
        }
    }

    private fun parseAndValidateManifest(raw: String): BackupManifest? {
        val parsed = runCatching { json.decodeFromString<BackupManifest>(raw) }
            .onFailure { Timber.w(it, "Failed to decode backup manifest.json") }
            .getOrNull()
            ?: return null
        if (parsed.magic != MAGIC) return null
        if (parsed.formatVersion !in 1..FORMAT_VERSION) return null
        return parsed
    }

    private fun isValidJsonObject(raw: String): Boolean = runCatching {
        compactJson.parseToJsonElement(raw).jsonObject
        true
    }.onFailure { Timber.w(it, "Invalid JSON object payload in backup archive") }.getOrDefault(false)

    private fun isValidJsonArray(raw: String): Boolean = runCatching {
        compactJson.parseToJsonElement(raw).jsonArray
        true
    }.onFailure { Timber.w(it, "Invalid JSON array payload in backup archive") }.getOrDefault(false)

    internal fun isSafeRelativeEntryName(rawName: String): Boolean {
        if (rawName.isBlank()) return false
        if (rawName.any { it.code < 0x20 || it.code == 0x7F }) return false
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith("/")) return false
        val segments = normalized.split('/')
        return segments.none { it == ".." }
    }

    private fun readBoundedUtf8(file: File, maxBytes: Long): String? {
        if (!file.isFile) return null
        if (file.length() > maxBytes) {
            Timber.w("File exceeds bounded read cap (%d > %d): %s", file.length(), maxBytes, file.name)
            return null
        }
        return runCatching { file.readText(Charsets.UTF_8) }
            .onFailure { Timber.w(it, "Failed to read bounded UTF-8 file: %s", file.name) }
            .getOrNull()
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun listValidScriptDirs(scriptsRoot: File): List<File> =
        scriptsRoot.listFiles()
            ?.filter { dir ->
                dir.isDirectory &&
                    !dir.name.startsWith(".") &&
                    !AtomicScriptTransaction.isInternalDirName(dir.name) &&
                    File(dir, Script.MAIN_FILE).isFile
            }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()

    private fun findScriptByUniqueId(scriptsRoot: File, uniqueId: String): File? =
        listValidScriptDirs(scriptsRoot).firstOrNull { dir ->
            readScriptMeta(File(dir, Script.META_FILE))?.uniqueId == uniqueId
        }

    private fun readScriptMeta(metaFile: File): ScriptMeta? {
        if (!metaFile.isFile) return null
        val text = readBoundedUtf8(metaFile, MAX_META_BYTES)
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return runCatching { compactJson.decodeFromString<ScriptMeta>(text) }
            .onFailure { Timber.w(it, "Failed to parse script metadata during backup: %s", metaFile.path) }
            .getOrNull()
    }

    private fun mergeOrganizationJson(existingRaw: String, incomingRaw: String): String? = runCatching {
        val existingObj = compactJson.parseToJsonElement(existingRaw).jsonObject
        val incomingObj = compactJson.parseToJsonElement(incomingRaw).jsonObject
        val existingEntries = existingObj["entries"]?.jsonObject ?: JsonObject(emptyMap())
        val incomingEntries = incomingObj["entries"]?.jsonObject ?: JsonObject(emptyMap())
        val merged = LinkedHashMap(incomingEntries)
        // 合并模式保留本机已有条目的优先级
        merged.putAll(existingEntries)
        compactJson.encodeToString(JsonObject(mapOf("entries" to JsonObject(merged))))
    }.onFailure { Timber.w(it, "Failed to merge organization JSON during backup import") }.getOrNull()

    private fun mergeSubscriptionsJson(existingRaw: String, incomingRaw: String): String? = runCatching {
        val existingArr = compactJson.parseToJsonElement(existingRaw).jsonArray
        val incomingArr = compactJson.parseToJsonElement(incomingRaw).jsonArray
        val seenUrls = HashSet<String>()
        val merged = ArrayList<kotlinx.serialization.json.JsonElement>()
        for (item in existingArr) {
            merged.add(item)
            val url = ((item as? JsonObject)?.get("url") as? JsonPrimitive)?.content?.trim()?.lowercase()
            if (!url.isNullOrEmpty()) seenUrls.add(url)
        }
        for (item in incomingArr) {
            val url = ((item as? JsonObject)?.get("url") as? JsonPrimitive)?.content?.trim()?.lowercase()
            if (url.isNullOrEmpty() || seenUrls.add(url)) {
                merged.add(item)
            }
        }
        compactJson.encodeToString(JsonArray(merged))
    }.onFailure { Timber.w(it, "Failed to merge subscriptions JSON during backup import") }.getOrNull()
}
