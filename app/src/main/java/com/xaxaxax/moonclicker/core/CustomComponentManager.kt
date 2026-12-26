package com.xaxaxax.moonclicker.core

import android.content.Context
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.SafePath
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** 已安装的自定义扩展组件/插件元数据。 */
@Serializable
data class CustomComponent(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val description: String = "",
    val sourceType: String = "ZIP",
    val sourceUrl: String = "",
    val dirPath: String = "",
    val sizeBytes: Long = 0L,
    val fileCount: Int = 0,
    val installedAtMs: Long = 0L,
)

sealed interface ComponentOpState {
    data object Idle : ComponentOpState
    data class Working(val message: String, val bytes: Long = 0L, val total: Long = -1L) : ComponentOpState
    data class Failed(val reason: String) : ComponentOpState
}

/**
 * 自定义插件与扩展组件管理器：
 * - 统一落盘在 `getExternalFilesDir(null)/components/<componentId>/`，外部可见且便于查看/分享。
 * - 支持 ZIP 压缩包导入、单文件导入、URL 在线下载导入（自动识别 ZIP 或单文件，支持国内加速镜像）、
 *   打包导出为 ZIP 与彻底删除。
 */
@Singleton
class CustomComponentManager private constructor(
    val rootDir: File,
    private val logStore: PersistentLogStore? = null,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        logStore: PersistentLogStore,
    ) : this(
        File(context.getExternalFilesDir(null) ?: context.filesDir, "components"),
        logStore = logStore,
    )

    private fun logEvent(tag: String, message: String) {
        logStore?.appendSystem(COMPONENT_LOG_ID, tag, message)
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val downloadSeq = AtomicLong(0L)

    private val _components = MutableStateFlow<List<CustomComponent>>(emptyList())
    val components: StateFlow<List<CustomComponent>> = _components.asStateFlow()

    private val _opState = MutableStateFlow<ComponentOpState>(ComponentOpState.Idle)
    val opState: StateFlow<ComponentOpState> = _opState.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        rootDir.mkdirs()
        val list = rootDir.listFiles()
            ?.filter { it.isDirectory && !it.name.endsWith(".tmp") }
            ?.mapNotNull { readComponent(it) }
            ?.sortedByDescending { it.installedAtMs }
            .orEmpty()
        _components.value = list
    }

    /** 清理异常中断遗留的 `*.tmp` 暂存目录与 `url_download_*.part` 临时下载文件。 */
    fun cleanupOrphanTemps(): Int {
        rootDir.mkdirs()
        val orphans = rootDir.listFiles()?.filter { f ->
            (f.isDirectory && f.name.endsWith(".tmp")) ||
                (f.isFile && f.name.startsWith("url_download_") && f.name.endsWith(".part"))
        }.orEmpty()
        var removed = 0
        for (orphan in orphans) {
            if (orphan.deleteRecursively()) {
                removed++
            }
        }
        if (removed > 0) {
            logEvent("COMPONENT_CLEANUP", "removed $removed orphan temp file(s)")
        }
        return removed
    }

    /** 从 ZIP 输入流安全导入组件（防止路径穿越，自动读取包内 manifest.json / plugin.json 元数据）。 */
    suspend fun importFromZip(
        input: InputStream,
        suggestedName: String,
        sourceType: String = "ZIP",
        sourceUrl: String = "",
    ): Result<CustomComponent> = withContext(Dispatchers.IO) {
        _opState.value = ComponentOpState.Working("正在导入组件压缩包...")
        rootDir.mkdirs()
        val baseName = sanitizeDisplayName(suggestedName.substringBeforeLast('.').ifBlank { "custom_component" })
        val id = uniqueIdFor(baseName)
        val staging = File(rootDir, "$id.tmp")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            var entryCount = 0
            var extractedCount = 0
            var extractedBytes = 0L
            val buf = ByteArray(DEFAULT_BUFFER_SIZE)
            ZipInputStream(input.buffered()).use { zis ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = zis.nextEntry ?: break
                    try {
                        if (++entryCount > MAX_ZIP_ENTRIES) {
                            throw SecurityException("压缩包条目数超出上限 ($MAX_ZIP_ENTRIES)")
                        }
                        val outFile = SafePath.resolve(staging, entry.name) ?: run {
                            logEvent("COMPONENT_ZIP_SKIP_UNSAFE", "skipped insecure zip entry: ${entry.name}")
                            continue
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val n = zis.read(buf)
                                    if (n <= 0) break
                                    extractedBytes += n
                                    if (extractedBytes > MAX_EXTRACT_BYTES) {
                                        throw SecurityException("压缩包解压大小超出上限 (${MAX_EXTRACT_BYTES / (1024 * 1024)} MB)")
                                    }
                                    fos.write(buf, 0, n)
                                }
                            }
                            extractedCount++
                        }
                    } finally {
                        zis.closeEntry()
                    }
                }
            }
            if (extractedCount == 0) {
                staging.deleteRecursively()
                val err = IllegalArgumentException("ZIP 压缩包为空或未包含有效文件")
                _opState.value = ComponentOpState.Failed(err.message ?: "导入失败")
                return@withContext Result.failure(err)
            }

            val meta = extractManifestMeta(staging)
            val target = File(rootDir, id)
            target.deleteRecursively()
            if (!staging.renameTo(target)) {
                staging.copyRecursively(target, overwrite = true)
                staging.deleteRecursively()
            }

            val (filesCount, totalBytes) = measureDirectory(target)
            val component = CustomComponent(
                id = id,
                name = meta.name?.ifBlank { null } ?: baseName,
                version = meta.version?.ifBlank { null } ?: "1.0.0",
                description = meta.description.orEmpty(),
                sourceType = sourceType,
                sourceUrl = sourceUrl,
                dirPath = target.absolutePath,
                sizeBytes = totalBytes,
                fileCount = filesCount,
                installedAtMs = System.currentTimeMillis(),
            )
            writeMetadata(target, component)
            refresh()
            _opState.value = ComponentOpState.Idle
            logEvent("COMPONENT_IMPORT", "imported zip id=$id source=$sourceType files=$filesCount bytes=$totalBytes")
            Result.success(component)
        } catch (e: CancellationException) {
            staging.deleteRecursively()
            _opState.value = ComponentOpState.Idle
            logEvent("COMPONENT_IMPORT_CANCEL", "cancelled zip import id=$id")
            throw e
        } catch (t: Throwable) {
            staging.deleteRecursively()
            Timber.e(t, "Failed to import component zip")
            logEvent("COMPONENT_IMPORT_FAIL", "failed zip import id=$id reason=${t.message ?: t.javaClass.simpleName}")
            _opState.value = ComponentOpState.Failed(t.message ?: t.javaClass.simpleName)
            Result.failure(t)
        }
    }

    /** 导入单个组件文件（如 .lua / .onnx / .nnue / .so / .json 等）。 */
    suspend fun importSingleFile(
        input: InputStream,
        fileName: String,
        displayName: String = "",
        sourceType: String = "FILE",
        sourceUrl: String = "",
    ): Result<CustomComponent> = withContext(Dispatchers.IO) {
        _opState.value = ComponentOpState.Working("正在导入组件文件...")
        rootDir.mkdirs()
        val safeFileName = sanitizeFileName(fileName.ifBlank { "component.bin" })
        val label = sanitizeDisplayName(displayName.ifBlank { safeFileName.substringBeforeLast('.') })
        val id = uniqueIdFor(label)
        val target = File(rootDir, id)
        target.deleteRecursively()
        target.mkdirs()
        try {
            val dest = SafePath.resolve(target, safeFileName)
                ?: throw SecurityException("非法文件名：$safeFileName")
            var written = 0L
            val buf = ByteArray(DEFAULT_BUFFER_SIZE)
            FileOutputStream(dest).use { out ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n <= 0) break
                    written += n
                    if (written > MAX_EXTRACT_BYTES) {
                        throw SecurityException("组件文件大小超出上限 (${MAX_EXTRACT_BYTES / (1024 * 1024)} MB)")
                    }
                    out.write(buf, 0, n)
                }
            }
            if (dest.length() <= 0L) {
                target.deleteRecursively()
                val err = IllegalArgumentException("导入的文件为空")
                _opState.value = ComponentOpState.Failed(err.message ?: "导入失败")
                return@withContext Result.failure(err)
            }
            val component = CustomComponent(
                id = id,
                name = label,
                version = "1.0.0",
                description = "单文件组件：$safeFileName",
                sourceType = sourceType,
                sourceUrl = sourceUrl,
                dirPath = target.absolutePath,
                sizeBytes = dest.length(),
                fileCount = 1,
                installedAtMs = System.currentTimeMillis(),
            )
            writeMetadata(target, component)
            refresh()
            _opState.value = ComponentOpState.Idle
            logEvent("COMPONENT_IMPORT", "imported file id=$id source=$sourceType file=$safeFileName bytes=${dest.length()}")
            Result.success(component)
        } catch (e: CancellationException) {
            target.deleteRecursively()
            _opState.value = ComponentOpState.Idle
            throw e
        } catch (t: Throwable) {
            target.deleteRecursively()
            Timber.e(t, "Failed to import single-file component")
            logEvent("COMPONENT_IMPORT_FAIL", "failed file import id=$id reason=${t.message ?: t.javaClass.simpleName}")
            _opState.value = ComponentOpState.Failed(t.message ?: t.javaClass.simpleName)
            Result.failure(t)
        }
    }

    /**
     * 通过第三方 URL 下载并导入组件：
     * - 若为 GitHub 地址且开启 [useDomesticMirror]，自动尝试国内加速镜像回退。
     * - 自动识别 ZIP 压缩包（按扩展名或 PK 文件头）并解压，否则按单文件入库。
     */
    suspend fun importFromUrl(
        url: String,
        customName: String = "",
        useDomesticMirror: Boolean = true,
    ): Result<CustomComponent> = withContext(Dispatchers.IO) {
        val candidates = DownloadMirrorResolver.expandSingleUrl(url, useDomesticMirror)
        if (candidates.isEmpty()) {
            val err = IllegalArgumentException("请输入有效的 http:// 或 https:// 下载地址")
            _opState.value = ComponentOpState.Failed(err.message!!)
            return@withContext Result.failure(err)
        }
        rootDir.mkdirs()
        val seq = downloadSeq.incrementAndGet()
        val tempFile = File(rootDir, "url_download_${System.currentTimeMillis()}_${seq}.part")
        var lastError: Throwable? = null
        var downloadedOk = false
        try {
            for ((index, candidate) in candidates.withIndex()) {
                currentCoroutineContext().ensureActive()
                _opState.value = ComponentOpState.Working(
                    message = "正在下载组件（线路 ${index + 1}/${candidates.size}）...",
                    bytes = 0L,
                    total = -1L,
                )
                try {
                    downloadToFile(candidate, tempFile) { bytes, total ->
                        _opState.value = ComponentOpState.Working(
                            message = "正在下载组件（线路 ${index + 1}/${candidates.size}）...",
                            bytes = bytes,
                            total = total,
                        )
                    }
                    downloadedOk = true
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    lastError = t
                    tempFile.delete()
                }
            }
            if (!downloadedOk) {
                val msg = lastError?.message ?: "所有下载线路均失败"
                _opState.value = ComponentOpState.Failed(msg)
                return@withContext Result.failure(lastError ?: IllegalStateException(msg))
            }

            val urlFileName = extractFileNameFromUrl(url)
            val isZip = urlFileName.endsWith(".zip", ignoreCase = true) || hasZipMagicHeader(tempFile)
            val display = customName.trim().ifBlank { urlFileName.substringBeforeLast('.').ifBlank { "url_component" } }
            tempFile.inputStream().use { stream ->
                if (isZip) {
                    importFromZip(
                        input = stream,
                        suggestedName = display,
                        sourceType = "URL_ZIP",
                        sourceUrl = url.trim(),
                    )
                } else {
                    importSingleFile(
                        input = stream,
                        fileName = urlFileName.ifBlank { "$display.bin" },
                        displayName = display,
                        sourceType = "URL_FILE",
                        sourceUrl = url.trim(),
                    )
                }
            }
        } finally {
            tempFile.delete()
        }
    }

    /** 将指定组件完整打包导出为 ZIP。 */
    suspend fun exportToZip(componentId: String, output: OutputStream): Result<Int> = withContext(Dispatchers.IO) {
        val dir = resolveComponentDir(componentId)
            ?: return@withContext Result.failure(IllegalArgumentException("非法组件 ID：$componentId"))
        if (!dir.isDirectory) {
            return@withContext Result.failure(IllegalArgumentException("组件目录不存在：$componentId"))
        }
        runCatching {
            var count = 0
            ZipOutputStream(output.buffered()).use { zos ->
                dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") }.forEach { file ->
                    val rel = file.toRelativeString(dir).replace('\\', '/')
                    val safe = SafePath.resolve(dir, rel)
                    if (safe == null) {
                        Timber.w("Skipping unsafe file during component export: %s", rel)
                        return@forEach
                    }
                    zos.putNextEntry(ZipEntry(rel))
                    try {
                        safe.inputStream().use { it.copyTo(zos) }
                    } finally {
                        zos.closeEntry()
                    }
                    count++
                }
            }
            count
        }
    }

    /** 校验并解析组件目录，拦截空 ID、路径分隔符与目录穿越。 */
    fun resolveComponentDir(componentId: String): File? {
        val clean = componentId.trim()
        if (clean.isEmpty() || clean == "." || clean == ".." || clean.contains('/') || clean.contains('\\')) {
            return null
        }
        val resolved = runCatching { SafePath.resolve(rootDir, clean) }.getOrNull() ?: return null
        return if (resolved.canonicalFile == rootDir.canonicalFile) null else resolved
    }

    /** 删除指定自定义组件并清理目录；不存在或非法 ID 返回 false，成功删除记录持久化日志。 */
    fun delete(componentId: String): Boolean {
        val dir = resolveComponentDir(componentId) ?: return false
        if (!dir.exists()) return false
        val ok = dir.deleteRecursively()
        if (ok) {
            logEvent("COMPONENT_DELETE", "deleted custom component id=${componentId.trim()}")
        } else {
            logEvent("COMPONENT_DELETE_FAIL", "failed to delete custom component id=${componentId.trim()}")
        }
        refresh()
        return ok
    }

    fun clearError() {
        if (_opState.value is ComponentOpState.Failed) {
            _opState.value = ComponentOpState.Idle
        }
    }

    private suspend fun downloadToFile(
        urlStr: String,
        dest: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        if (!DownloadMirrorResolver.isValidHttpUrl(urlStr)) {
            throw IllegalArgumentException("仅允许 http:// 或 https:// 组件下载地址")
        }
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 45_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MoonClicker/1.1")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val total = conn.contentLengthLong
            if (total > MAX_EXTRACT_BYTES) {
                throw SecurityException("远端组件体积超出上限 (${MAX_EXTRACT_BYTES / (1024 * 1024)} MB)")
            }
            var downloaded = 0L
            var lastEmit = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { out ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        downloaded += read
                        if (downloaded > MAX_EXTRACT_BYTES) {
                            throw SecurityException("组件下载体积超出上限 (${MAX_EXTRACT_BYTES / (1024 * 1024)} MB)")
                        }
                        out.write(buf, 0, read)
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 150L) {
                            lastEmit = now
                            onProgress(downloaded, total)
                        }
                    }
                    out.flush()
                }
            }
            onProgress(downloaded, total)
        } finally {
            conn.disconnect()
        }
    }

    private fun readComponent(dir: File): CustomComponent? {
        val metaFile = File(dir, METADATA_FILE)
        val (fileCount, sizeBytes) = measureDirectory(dir)
        if (metaFile.isFile) {
            val parsed = runCatching {
                json.decodeFromString<CustomComponent>(metaFile.readText(Charsets.UTF_8))
            }.onFailure { err ->
                Timber.w(err, "Failed to parse component metadata: %s", metaFile.absolutePath)
            }.getOrNull()
            if (parsed != null) {
                return parsed.copy(
                    id = dir.name,
                    dirPath = dir.absolutePath,
                    sizeBytes = sizeBytes,
                    fileCount = fileCount,
                )
            }
        }
        return CustomComponent(
            id = dir.name,
            name = dir.name,
            dirPath = dir.absolutePath,
            sizeBytes = sizeBytes,
            fileCount = fileCount,
            installedAtMs = dir.lastModified(),
        )
    }

    private fun writeMetadata(dir: File, component: CustomComponent) {
        val metaFile = File(dir, METADATA_FILE)
        val tmpFile = File(dir, "$METADATA_FILE.tmp")
        runCatching {
            val payload = json.encodeToString(component)
            tmpFile.writeText(payload, Charsets.UTF_8)
            if (!tmpFile.renameTo(metaFile)) {
                metaFile.writeText(payload, Charsets.UTF_8)
                tmpFile.delete()
            }
        }.onFailure { err ->
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            Timber.w(err, "Failed to persist component metadata: %s", metaFile.absolutePath)
        }
    }

    private data class ManifestMeta(val name: String? = null, val version: String? = null, val description: String? = null)

    private fun extractManifestMeta(dir: File): ManifestMeta {
        val candidates = listOf("manifest.json", "plugin.json", "component.json")
        val found = candidates.map { File(dir, it) }.firstOrNull { it.isFile }
            ?: dir.listFiles()?.firstOrNull { it.isDirectory }?.let { sub ->
                candidates.map { File(sub, it) }.firstOrNull { it.isFile }
            }
            ?: return ManifestMeta()
        if (found.length() <= 0L || found.length() > MAX_MANIFEST_BYTES) {
            Timber.w("Skipping component manifest with invalid size (%d bytes): %s", found.length(), found.name)
            return ManifestMeta()
        }
        return runCatching {
            val obj = json.parseToJsonElement(found.readText(Charsets.UTF_8)).jsonObject
            ManifestMeta(
                name = obj["name"]?.jsonPrimitive?.content,
                version = obj["version"]?.jsonPrimitive?.content,
                description = obj["description"]?.jsonPrimitive?.content,
            )
        }.onFailure { err ->
            Timber.w(err, "Failed to parse component manifest: %s", found.name)
        }.getOrDefault(ManifestMeta())
    }

    private fun measureDirectory(dir: File): Pair<Int, Long> {
        var count = 0
        var bytes = 0L
        dir.walkTopDown().filter { it.isFile && it.name != METADATA_FILE && !it.name.endsWith(".tmp") }.forEach {
            count++
            bytes += it.length()
        }
        return count to bytes
    }

    private fun uniqueIdFor(baseName: String): String {
        val slug = baseName.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\u4e00-\\u9fa5_-]+"), "_")
            .trim('_')
            .take(32)
            .ifBlank { "component" }
        var candidate = slug
        var seq = 2
        while (File(rootDir, candidate).exists()) {
            candidate = "${slug}_$seq"
            seq++
        }
        return candidate
    }

    private fun sanitizeDisplayName(raw: String): String =
        raw.trim().replace(Regex("[\\r\\n\\t]+"), " ").take(48).ifBlank { "自定义组件" }

    private fun sanitizeFileName(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            .ifBlank { "component.bin" }

    private fun extractFileNameFromUrl(url: String): String {
        val clean = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return clean.substringAfterLast('/').ifBlank { "component.bin" }
    }

    private fun hasZipMagicHeader(file: File): Boolean {
        if (file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val b = ByteArray(4)
                input.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte()
            }
        }.getOrDefault(false)
    }

    companion object {
        private const val METADATA_FILE = ".component_meta.json"
        internal const val MAX_MANIFEST_BYTES = 1L * 1024L * 1024L

        const val COMPONENT_LOG_ID = "_system_components"
        const val MAX_ZIP_ENTRIES = 1_000
        const val MAX_EXTRACT_BYTES = 256L * 1024L * 1024L

        fun forDirectory(dir: File, logStore: PersistentLogStore? = null): CustomComponentManager =
            CustomComponentManager(dir, logStore = logStore)
    }
}
