package com.xaxaxax.moonclicker.script

import java.io.File
import java.io.IOException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import com.xaxaxax.moonclicker.vision.TemplateByteCache
import timber.log.Timber

/** `roi` 的形狀，依 ADR-0013（docs/adr/0013-templates-are-logical-space.md）一律是邏輯座標。 */
@Serializable
data class TemplateRoi(val x: Int, val y: Int, val w: Int, val h: Int)

@Serializable
data class TemplateEntry(val roi: TemplateRoi)

/** 扫描发现的孤儿图片（未在 `templates.json` 登记且未被任何 `.lua` 源码引用）。 */
@Serializable
data class OrphanTemplateImage(
    val name: String,
    val sizeBytes: Long,
)

/** 孤儿模板图片扫描与清理结果报告。 */
@Serializable
data class OrphanCleanupReport(
    val orphanFiles: List<OrphanTemplateImage> = emptyList(),
    val deletedFiles: List<String> = emptyList(),
    val reclaimedBytes: Long = 0L,
    val staleMetaEntries: List<String> = emptyList(),
    val prunedStaleEntries: List<String> = emptyList(),
    val failedFiles: List<String> = emptyList(),
    val dryRun: Boolean = false,
)

/**
 * `templates.json` 的讀寫。見 #51 定案格式：`{ 模板檔名: { roi } }` 的 map，一個 script 一份，
 * 放在 script 資料夾根目錄、獨立於 `script.json`。純函式，吃 [File]，方便在 JVM 測試裡
 * 直接餵一個暫存目錄進來，比照 [ScriptArchive] 的模式。
 */
object TemplateStore {
    const val META_FILE = "templates.json"
    const val MAX_META_FILE_BYTES: Long = 4L * 1024 * 1024
    const val MAX_LUA_SCAN_FILE_BYTES: Long = 4L * 1024 * 1024
    private const val TMP_SUFFIX = ".tmp"

    private val ioLock = Any()
    private val json = Json { prettyPrint = true }
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "bmp")

    sealed interface WriteResult {
        data class Written(val imageFile: File, val metaFile: File) : WriteResult
        data class Conflict(val name: String) : WriteResult
        data class Failed(val reason: String) : WriteResult
    }

    /**
     * 把裁切完的 PNG bytes 與 [roi] 存進 [scriptDir]：新增或覆盖模板圖片本身，加上 `templates.json`
     * 裡對應的一筆。預設 `overwrite = false` 遇已存在同名模板回 [WriteResult.Conflict]——見 #72 story 8，不靜默覆蓋。
     * `templates.json` 現有內容解析失敗回 [WriteResult.Failed]，不拿半份資料去蓋掉一份
     * 可能還記著其他模板 roi 的檔案（見 #72 story 9：失敗要失敗得大聲）。
     */
    fun write(
        scriptDir: File,
        name: String,
        roi: TemplateRoi,
        pngBytes: ByteArray,
        overwrite: Boolean = false,
    ): WriteResult = synchronized(ioLock) {
        if (name.isBlank() || name.any { it.code < 0x20 }) {
            return WriteResult.Failed("Template name is blank or contains control characters")
        }
        val imageFile = SafePath.resolve(scriptDir, name)
            ?: return WriteResult.Failed("Invalid template path: $name")
        val metaFile = File(scriptDir, META_FILE)
        val existing = readExisting(metaFile)
            ?: return WriteResult.Failed("Could not parse existing $META_FILE")

        val existedBefore = existing.containsKey(name) || imageFile.exists()
        if (!overwrite && existedBefore) {
            return WriteResult.Conflict(name)
        }

        val imageExistedBefore = imageFile.isFile
        return try {
            imageFile.parentFile?.mkdirs()
            writeBytesAtomically(imageFile, pngBytes)
            val updated = existing + (name to TemplateEntry(roi))
            try {
                writeTextAtomically(metaFile, json.encodeToString(updated))
            } catch (e: IOException) {
                if (!imageExistedBefore && imageFile.isFile && !imageFile.delete()) {
                    Timber.w("Failed to rollback new template image after meta write failure: %s", imageFile.name)
                }
                throw e
            }
            TemplateByteCache.invalidateFile(imageFile)
            WriteResult.Written(imageFile, metaFile)
        } catch (e: IOException) {
            Timber.w(e, "Failed to write template %s in %s", name, scriptDir.name)
            WriteResult.Failed(e.message ?: "Failed to write template")
        }
    }

    /**
     * 列出 [scriptDir] 目前存的所有模板。`templates.json` 不存在視為空清單；解析失敗
     * 一樣回空清單（列出來的用途是給 UI 顯示，不像 [write]/[delete] 動到檔案，壞掉的
     * meta 檔在這裡不用大聲失敗——呼叫端看到空清單，改用 [write] 存新模板時才會踩到
     * 壞掉的 `templates.json` 並被擋下來）。
     */
    fun list(scriptDir: File): Map<String, TemplateEntry> = synchronized(ioLock) {
        readExisting(File(scriptDir, META_FILE)) ?: emptyMap()
    }

    sealed interface DeleteResult {
        data object Deleted : DeleteResult
        data object NotFound : DeleteResult
        data class Failed(val reason: String) : DeleteResult
    }

    /**
     * 從 [scriptDir] 刪除模板 [name]：`templates.json` 裡的那一筆與圖片檔都刪。名稱不在
     * `templates.json` 裡回 [DeleteResult.NotFound]（圖片檔可能還在但沒有 meta 紀錄，
     * 視為「這個模板不存在」，孤兒檔案請走 [cleanupOrphans] 顯式掃描與清理）。
     */
    fun delete(scriptDir: File, name: String): DeleteResult = synchronized(ioLock) {
        if (name.isBlank() || name.any { it.code < 0x20 }) {
            return DeleteResult.Failed("Template name is blank or contains control characters")
        }
        val imageFile = SafePath.resolve(scriptDir, name)
            ?: return DeleteResult.Failed("Invalid template path: $name")
        val metaFile = File(scriptDir, META_FILE)
        val existing = readExisting(metaFile)
            ?: return DeleteResult.Failed("Could not parse existing $META_FILE")
        if (!existing.containsKey(name)) {
            return DeleteResult.NotFound
        }

        return try {
            val updated = existing - name
            writeTextAtomically(metaFile, json.encodeToString(updated))
            if (imageFile.isFile && !imageFile.delete()) {
                Timber.w("Failed to delete template image file: %s", imageFile.name)
            }
            val imageTmp = File(imageFile.parentFile ?: scriptDir, "${imageFile.name}$TMP_SUFFIX")
            if (imageTmp.isFile && !imageTmp.delete()) {
                Timber.w("Failed to delete stale template tmp file: %s", imageTmp.name)
            }
            TemplateByteCache.invalidateFile(imageFile)
            DeleteResult.Deleted
        } catch (e: IOException) {
            Timber.w(e, "Failed to delete template %s in %s", name, scriptDir.name)
            DeleteResult.Failed(e.message ?: "Failed to delete template")
        }
    }

    /**
     * 扫描 [scriptDir] 内的孤儿图片与失效 `templates.json` 登记项（只读，不修改磁盘）。
     * - 孤儿图片：既不在 `templates.json` 中登记，又未被脚本目录下任何 `.lua` 源码引用的图片文件。
     * - 失效登记项：`templates.json` 中存在记录，但磁盘上已找不到对应图片文件。
     * - 若 `templates.json` 损坏则返回 failure，拒绝盲目判定并保护存量模板。
     */
    fun scanOrphans(scriptDir: File): Result<OrphanCleanupReport> {
        if (!scriptDir.isDirectory) {
            return Result.failure(IllegalArgumentException("Script directory not found: ${scriptDir.name}"))
        }
        val metaFile = File(scriptDir, META_FILE)
        val existing = readExisting(metaFile)
            ?: return Result.failure(IllegalStateException("Could not parse existing $META_FILE"))

        val rootPath = scriptDir.canonicalFile.toPath()
        val luaCombinedSource = buildString {
            scriptDir.walkTopDown()
                .filter { it.isFile && it.extension.equals("lua", ignoreCase = true) }
                .forEach { luaFile ->
                    runCatching {
                        val canonical = luaFile.canonicalFile.toPath()
                        if (canonical.startsWith(rootPath)) {
                            if (luaFile.length() > MAX_LUA_SCAN_FILE_BYTES) {
                                Timber.w(
                                    "Skipping oversized lua file while scanning orphans (%d bytes): %s",
                                    luaFile.length(),
                                    luaFile.name,
                                )
                            } else {
                                append(luaFile.readText(Charsets.UTF_8)).append('\n')
                            }
                        }
                    }.onFailure { err ->
                        Timber.w(err, "Failed to read lua source while scanning orphan templates: %s", luaFile.name)
                    }
                }
        }

        val registeredKeys = existing.keys.map { it.replace('\\', '/').trimStart('/') }.toSet()
        val orphans = scriptDir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in IMAGE_EXTENSIONS }
            .mapNotNull { file ->
                val canonicalPath = file.canonicalFile.toPath()
                if (!canonicalPath.startsWith(rootPath)) return@mapNotNull null
                val rel = rootPath.relativize(canonicalPath).toString().replace('\\', '/')
                val inMeta = rel in registeredKeys || file.name in registeredKeys
                if (inMeta) return@mapNotNull null
                val referencedInLua = luaCombinedSource.contains(rel) || luaCombinedSource.contains(file.name)
                if (referencedInLua) return@mapNotNull null
                OrphanTemplateImage(name = rel, sizeBytes = file.length())
            }
            .sortedBy { it.name }
            .toList()

        val staleMeta = existing.keys
            .filter { key ->
                val resolved = SafePath.resolve(scriptDir, key)
                resolved == null || !resolved.isFile
            }
            .sorted()

        return Result.success(
            OrphanCleanupReport(
                orphanFiles = orphans,
                staleMetaEntries = staleMeta,
                dryRun = true,
            ),
        )
    }

    /**
     * 清理 [scriptDir] 内的孤儿图片与可选失效 `templates.json` 登记项。
     * - [dryRun] 为 true 时仅返回扫描报告，不修改磁盘；
     * - [pruneStaleMeta] 为 true 时同步移除磁盘上已不存在文件的 `templates.json` 失效条目。
     */
    fun cleanupOrphans(
        scriptDir: File,
        dryRun: Boolean = false,
        pruneStaleMeta: Boolean = true,
    ): Result<OrphanCleanupReport> = synchronized(ioLock) {
        val scan = scanOrphans(scriptDir).getOrElse { return Result.failure(it) }
        if (dryRun) return Result.success(scan)

        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var reclaimed = 0L

        for (orphan in scan.orphanFiles) {
            val target = SafePath.resolve(scriptDir, orphan.name)
            if (target == null || !target.isFile) {
                failed.add(orphan.name)
                continue
            }
            val size = target.length()
            if (target.delete()) {
                TemplateByteCache.invalidateFile(target)
                deleted.add(orphan.name)
                reclaimed += size
            } else {
                Timber.w("Failed to delete orphan template image: %s", orphan.name)
                failed.add(orphan.name)
            }
        }

        val pruned = mutableListOf<String>()
        if (pruneStaleMeta && scan.staleMetaEntries.isNotEmpty()) {
            val metaFile = File(scriptDir, META_FILE)
            val existing = readExisting(metaFile)
                ?: return Result.failure(IllegalStateException("Could not parse existing $META_FILE"))
            val updated = existing - scan.staleMetaEntries.toSet()
            try {
                writeTextAtomically(metaFile, json.encodeToString(updated))
                pruned.addAll(scan.staleMetaEntries)
            } catch (e: IOException) {
                Timber.w(e, "Failed to prune stale template metadata in %s", scriptDir.name)
                return Result.failure(IllegalStateException(e.message ?: "Failed to prune stale metadata"))
            }
        }

        cleanupOrphanTempsLocked(scriptDir)

        return Result.success(
            OrphanCleanupReport(
                orphanFiles = scan.orphanFiles,
                deletedFiles = deleted,
                reclaimedBytes = reclaimed,
                staleMetaEntries = scan.staleMetaEntries,
                prunedStaleEntries = pruned,
                failedFiles = failed,
                dryRun = false,
            ),
        )
    }

    /** 清理 [scriptDir] 中因崩溃/异常中断残留的模板相关 `.tmp` 临时文件，返回删除数量。 */
    fun cleanupOrphanTemps(scriptDir: File): Int = synchronized(ioLock) {
        cleanupOrphanTempsLocked(scriptDir)
    }

    private fun cleanupOrphanTempsLocked(scriptDir: File): Int {
        if (!scriptDir.isDirectory) return 0
        val rootPath = scriptDir.canonicalFile.toPath()
        var removed = 0
        scriptDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(TMP_SUFFIX, ignoreCase = true) }
            .forEach { file ->
                val canonical = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return@forEach
                if (!canonical.startsWith(rootPath)) return@forEach
                if (file.delete()) {
                    removed++
                } else {
                    Timber.w("Failed to delete orphan temp file in %s: %s", scriptDir.name, file.name)
                }
            }
        return removed
    }

    private fun writeBytesAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.path}")
        parent.mkdirs()
        val tmp = File(parent, "${target.name}$TMP_SUFFIX")
        try {
            tmp.writeBytes(bytes)
            replaceFile(tmp, target)
        } catch (e: IOException) {
            if (tmp.exists() && !tmp.delete()) {
                Timber.w("Failed to remove leftover tmp file: %s", tmp.name)
            }
            throw e
        }
    }

    private fun writeTextAtomically(target: File, text: String) {
        writeBytesAtomically(target, text.toByteArray(Charsets.UTF_8))
    }

    private fun replaceFile(tmp: File, target: File) {
        if (tmp.renameTo(target)) return
        if (target.exists() && !target.delete()) {
            throw IOException("Failed to replace existing file: ${target.name}")
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            if (!tmp.delete()) {
                Timber.w("Failed to delete tmp file after fallback copy: %s", tmp.name)
            }
        }
    }

    /** 沒有 `templates.json` 視為空 map（第一個模板），讀不動、超上限、解不動視為壞掉（回 null）。 */
    private fun readExisting(metaFile: File): Map<String, TemplateEntry>? {
        if (!metaFile.isFile) return emptyMap()
        if (metaFile.length() > MAX_META_FILE_BYTES) {
            Timber.w("Refusing to parse oversized %s (%d bytes)", metaFile.path, metaFile.length())
            return null
        }
        return try {
            json.decodeFromString<Map<String, TemplateEntry>>(metaFile.readText(Charsets.UTF_8))
        } catch (e: SerializationException) {
            Timber.w(e, "Failed to parse %s", metaFile.path)
            null
        } catch (e: IOException) {
            Timber.w(e, "Failed to read %s", metaFile.path)
            null
        }
    }
}
