package com.xaxaxax.moonclicker.script

import java.io.ByteArrayOutputStream
import java.io.File
import timber.log.Timber

/** 脚本内图片/模板资源的元数据描述，统一供 UI、Lua 与 MCP 三端消费。 */
data class ScriptAssetInfo(
    val scriptId: String,
    val relativePath: String,
    val uri: String,
    val mimeType: String,
    val sizeBytes: Long,
    val roi: TemplateRoi? = null,
)

/** 脚本内图片资源的完整读取结果。 */
data class ScriptAssetData(
    val info: ScriptAssetInfo,
    val bytes: ByteArray,
)

/**
 * 统一的脚本图片资源访问层。
 *
 * - 基于 [SafePath] 严格阻止路径穿越（`..`、绝对路径）。
 * - 自动合并 `templates.json` 中的逻辑坐标 ROI 元数据。
 * - 支持通过标准 `script://<scriptId>/<relativePath>` URI 跨模块寻址，打通脚本内部图片与 MCP 之间的孤岛。
 * - 统一收口模板的写入（含可选覆盖）与删除，保证 UI / HTTP Vision / MCP 三端行为完全一致。
 */
object ScriptAssetRepository {
    const val URI_SCHEME = "script://"
    const val MAX_ASSET_BYTES = 10L * 1024L * 1024L

    private val IMAGE_MIME_TYPES = mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "bmp" to "image/bmp",
    )

    fun buildUri(scriptId: String, relativePath: String): String {
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        return "$URI_SCHEME$scriptId/$normalized"
    }

    /** 解析 `script://<scriptId>/<relativePath>`，格式非法时返回 null。 */
    fun parseUri(uri: String): Pair<String, String>? {
        val trimmed = uri.trim()
        if (!trimmed.startsWith(URI_SCHEME)) return null
        val rest = trimmed.removePrefix(URI_SCHEME)
        val slash = rest.indexOf('/')
        if (slash <= 0 || slash == rest.lastIndex) return null
        val scriptId = rest.substring(0, slash)
        val relativePath = rest.substring(slash + 1)
        if (scriptId.isBlank() || relativePath.isBlank()) return null
        if (scriptId.any { it.code < 0x20 } || relativePath.any { it.code < 0x20 }) return null
        return scriptId to relativePath
    }

    fun mimeTypeFor(fileName: String): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return IMAGE_MIME_TYPES[ext]
    }

    /** 列出指定脚本目录（含子目录）下的全部图片资源，按相对路径排序。 */
    fun listAssets(scriptsRoot: File, scriptId: String): Result<List<ScriptAssetInfo>> {
        val scriptDir = resolveScriptDir(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val templates = TemplateStore.list(scriptDir)
        val rootPath = scriptDir.canonicalFile.toPath()
        val assets = scriptDir.walkTopDown()
            .filter { it.isFile }
            .mapNotNull { file ->
                runCatching {
                    val mime = mimeTypeFor(file.name) ?: return@runCatching null
                    val canonicalPath = file.canonicalFile.toPath()
                    if (!canonicalPath.startsWith(rootPath)) return@runCatching null
                    val rel = rootPath.relativize(canonicalPath).toString().replace('\\', '/')
                    val roi = templates[rel]?.roi ?: templates[file.name]?.roi
                    ScriptAssetInfo(
                        scriptId = scriptId,
                        relativePath = rel,
                        uri = buildUri(scriptId, rel),
                        mimeType = mime,
                        sizeBytes = file.length(),
                        roi = roi,
                    )
                }.onFailure { err ->
                    Timber.w(err, "Skipping unreadable asset %s in script %s", file.name, scriptId)
                }.getOrNull()
            }
            .sortedBy { it.relativePath }
            .toList()
        return Result.success(assets)
    }

    /** 安全读取指定脚本内的图片资源字节与元数据。 */
    fun readAsset(scriptsRoot: File, scriptId: String, relativePath: String): Result<ScriptAssetData> {
        val scriptDir = resolveScriptDir(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        if (normalized.isBlank()) {
            return Result.failure(IllegalArgumentException("Asset path is blank"))
        }
        val target = SafePath.resolve(scriptDir, normalized)
            ?: return Result.failure(SecurityException("Asset path escapes script directory: $relativePath"))
        if (!target.isFile) {
            return Result.failure(NoSuchElementException("Asset not found: $normalized"))
        }
        val mime = mimeTypeFor(target.name)
            ?: return Result.failure(IllegalArgumentException("Unsupported image asset type: ${target.name}"))
        val size = target.length()
        if (size > MAX_ASSET_BYTES) {
            return Result.failure(IllegalStateException("Asset exceeds ${MAX_ASSET_BYTES / (1024 * 1024)}MB limit: $normalized"))
        }
        val templates = TemplateStore.list(scriptDir)
        val roi = templates[normalized]?.roi ?: templates[target.name]?.roi
        val info = ScriptAssetInfo(
            scriptId = scriptId,
            relativePath = normalized,
            uri = buildUri(scriptId, normalized),
            mimeType = mime,
            sizeBytes = size,
            roi = roi,
        )
        return runCatching {
            val bytes = readFileBounded(target, MAX_ASSET_BYTES)
                ?: throw IllegalStateException("Asset exceeds ${MAX_ASSET_BYTES / (1024 * 1024)}MB limit: $normalized")
            ScriptAssetData(info = info.copy(sizeBytes = bytes.size.toLong()), bytes = bytes)
        }.onFailure { err ->
            Timber.w(err, "Failed to read script asset %s/%s", scriptId, normalized)
        }
    }

    /** 通过 `script://<scriptId>/<relativePath>` URI 直接读取脚本内图片资源。 */
    fun readAssetByUri(scriptsRoot: File, uri: String): Result<ScriptAssetData> {
        val (scriptId, relativePath) = parseUri(uri)
            ?: return Result.failure(IllegalArgumentException("Invalid script asset URI: $uri"))
        return readAsset(scriptsRoot, scriptId, relativePath)
    }

    /**
     * 安全写入脚本模板 PNG 与 `templates.json` ROI 元数据（与 [TemplateStore.write] 严格对齐）。
     * - 校验文件名不含路径分隔符与 `..` 且为 `.png`；
     * - 校验 ROI 宽高 > 0 且坐标非负；
     * - 默认 `overwrite = false` 遇同名冲突明确报错；显式 `overwrite = true` 时原子覆盖图片与元数据，避免先删后写的数据丢失窗口。
     */
    fun writeTemplate(
        scriptsRoot: File,
        scriptId: String,
        name: String,
        roi: TemplateRoi,
        pngBytes: ByteArray,
        overwrite: Boolean = false,
    ): Result<ScriptAssetInfo> {
        val scriptDir = resolveScriptDir(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val cleanName = validateTemplateName(scriptDir, name).getOrElse { return Result.failure(it) }
        if (roi.x < 0 || roi.y < 0 || roi.w <= 0 || roi.h <= 0) {
            return Result.failure(IllegalArgumentException("Invalid ROI: $roi"))
        }
        if (pngBytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("Template PNG bytes are empty"))
        }
        if (pngBytes.size.toLong() > MAX_ASSET_BYTES) {
            return Result.failure(IllegalStateException("Template exceeds ${MAX_ASSET_BYTES / (1024 * 1024)}MB limit"))
        }

        return when (val res = TemplateStore.write(scriptDir, cleanName, roi, pngBytes, overwrite = overwrite)) {
            is TemplateStore.WriteResult.Written -> Result.success(
                ScriptAssetInfo(
                    scriptId = scriptId,
                    relativePath = cleanName,
                    uri = buildUri(scriptId, cleanName),
                    mimeType = "image/png",
                    sizeBytes = res.imageFile.length(),
                    roi = roi,
                ),
            )
            is TemplateStore.WriteResult.Conflict ->
                Result.failure(IllegalStateException("Template already exists: ${res.name} (pass overwrite=true to replace)"))
            is TemplateStore.WriteResult.Failed ->
                Result.failure(IllegalStateException(res.reason))
        }
    }

    /**
     * 安全删除脚本模板（同步清理 `templates.json` 与对应图片文件），返回被删模板的 `script://` URI。
     */
    fun deleteTemplate(scriptsRoot: File, scriptId: String, name: String): Result<String> {
        val scriptDir = resolveScriptDir(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val cleanName = validateTemplateName(scriptDir, name).getOrElse { return Result.failure(it) }
        return when (val res = TemplateStore.delete(scriptDir, cleanName)) {
            is TemplateStore.DeleteResult.Deleted -> Result.success(buildUri(scriptId, cleanName))
            TemplateStore.DeleteResult.NotFound ->
                Result.failure(NoSuchElementException("Template not found: $cleanName"))
            is TemplateStore.DeleteResult.Failed ->
                Result.failure(IllegalStateException(res.reason))
        }
    }

    /** 扫描脚本目录内的孤儿图片与失效 `templates.json` 登记项（只读预览）。 */
    fun scanOrphanTemplates(scriptsRoot: File, scriptId: String): Result<OrphanCleanupReport> {
        val scriptDir = resolveScriptDir(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        return TemplateStore.scanOrphans(scriptDir)
    }

    /** 清理脚本目录内的孤儿图片与失效 `templates.json` 登记项（支持 dryRun 预览）。 */
    fun cleanupOrphanTemplates(
        scriptsRoot: File,
        scriptId: String,
        dryRun: Boolean = false,
        pruneStaleMeta: Boolean = true,
    ): Result<OrphanCleanupReport> {
        val scriptDir = resolveScriptDir(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        return TemplateStore.cleanupOrphans(scriptDir, dryRun = dryRun, pruneStaleMeta = pruneStaleMeta)
    }

    /** 清理脚本目录内因异常中断残留的 `.tmp` 临时文件，返回删除文件数。 */
    fun cleanupOrphanTemps(scriptsRoot: File, scriptId: String): Result<Int> {
        val scriptDir = resolveScriptDir(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        return Result.success(TemplateStore.cleanupOrphanTemps(scriptDir))
    }

    private fun validateTemplateName(scriptDir: File, rawName: String): Result<String> {
        val cleanName = rawName.trim()
        if (cleanName.isBlank() || '/' in cleanName || '\\' in cleanName || cleanName.contains("..") || cleanName.any { it.code < 0x20 }) {
            return Result.failure(SecurityException("Invalid template name: $rawName"))
        }
        if (!cleanName.endsWith(".png", ignoreCase = true)) {
            return Result.failure(IllegalArgumentException("Template name must end with .png: $cleanName"))
        }
        if (SafePath.resolve(scriptDir, cleanName) == null) {
            return Result.failure(SecurityException("Template path escapes script directory: $rawName"))
        }
        return Result.success(cleanName)
    }

    private fun resolveScriptDir(scriptsRoot: File, scriptId: String): File? {
        if (scriptId.isBlank() || '/' in scriptId || '\\' in scriptId || scriptId.any { it.code < 0x20 }) return null
        val scriptDir = SafePath.resolve(scriptsRoot, scriptId) ?: return null
        return scriptDir.takeIf { it.isDirectory }
    }

    private fun readFileBounded(file: File, maxBytes: Long): ByteArray? {
        if (maxBytes <= 0L) return null
        file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
    }
}
