package com.xaxaxax.moonclicker.script

import java.io.File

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
                val mime = mimeTypeFor(file.name) ?: return@mapNotNull null
                val rel = rootPath.relativize(file.canonicalFile.toPath()).toString().replace('\\', '/')
                val roi = templates[rel]?.roi ?: templates[file.name]?.roi
                ScriptAssetInfo(
                    scriptId = scriptId,
                    relativePath = rel,
                    uri = buildUri(scriptId, rel),
                    mimeType = mime,
                    sizeBytes = file.length(),
                    roi = roi,
                )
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
        return runCatching { ScriptAssetData(info = info, bytes = target.readBytes()) }
    }

    /** 通过 `script://<scriptId>/<relativePath>` URI 直接读取脚本内图片资源。 */
    fun readAssetByUri(scriptsRoot: File, uri: String): Result<ScriptAssetData> {
        val (scriptId, relativePath) = parseUri(uri)
            ?: return Result.failure(IllegalArgumentException("Invalid script asset URI: $uri"))
        return readAsset(scriptsRoot, scriptId, relativePath)
    }

    private fun resolveScriptDir(scriptsRoot: File, scriptId: String): File? {
        if (scriptId.isBlank() || '/' in scriptId || '\\' in scriptId) return null
        val scriptDir = SafePath.resolve(scriptsRoot, scriptId) ?: return null
        return scriptDir.takeIf { it.isDirectory }
    }
}
