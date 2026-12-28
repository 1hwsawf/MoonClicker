package com.xaxaxax.moonclicker.core

import android.content.Context
import com.xaxaxax.moonclicker.portal.PortalRepository
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.SafePath
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/** 已安装皮卡鱼 NNUE 权重的持久化元信息（与 `pikafish.nnue` 同目录）。 */
@Serializable
data class InstalledNnueMeta(
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    val sourceUrl: String = "",
    val verifiedAtMs: Long = 0L,
    val expectedMatched: Boolean = false,
)

/** 完整性校验结果报告。 */
data class PikafishIntegrityReport(
    val valid: Boolean,
    val actualSha256: String,
    val expectedSha256: String?,
    val sizeBytes: Long,
    val message: String,
)

/** 皮卡鱼 NNUE 权重文件的安装状态。 */
sealed interface PikafishNnueState {
    data object NotInstalled : PikafishNnueState
    data class Downloading(
        val bytes: Long,
        val total: Long,
        val mirrorIndex: Int = 1,
        val mirrorCount: Int = 1,
        val mirrorHost: String = "",
        val resumedFromBytes: Long = 0L,
    ) : PikafishNnueState

    data class Installed(
        val filePath: String,
        val sizeBytes: Long,
        val sha256: String = "",
        val verified: Boolean = false,
    ) : PikafishNnueState

    data class Failed(
        val reason: String,
        val partialBytes: Long = 0L,
    ) : PikafishNnueState
}

/**
 * 皮卡鱼（Pikafish）NNUE 权重文件下载与管理器：
 * - 支持多镜像源自动故障转移（自定义源 -> 国内加速镜像 -> GitHub 官方直链 -> Releases API 回退）。
 * - 支持 HTTP Range 断点续传（取消或断网保留 `.part` 与 `.meta.json`，下次自动续传，并提供对称清理）。
 * - 支持 SHA-256 完整性校验与持久化摘要记录，校验不通过绝不覆盖既有有效权重。
 * - 保存至 `getExternalFilesDir(null)/pikafish/pikafish.nnue`（UciEngineManager 最高优先级自动查找路径）。
 */
@Singleton
class PikafishNnueManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
    private val persistentLogStore: PersistentLogStore,
    private val portalRepository: PortalRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val downloader = ResumableMirrorDownloader()
    private val jobLock = Any()
    private var downloadJob: Job? = null

    val targetFile: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "pikafish/pikafish.nnue")

    private val partFile: File
        get() = File(targetFile.parentFile ?: context.filesDir, "pikafish.nnue.part")

    private val installedMetaFile: File
        get() = File(targetFile.parentFile ?: context.filesDir, "pikafish.nnue.meta.json")

    val hasNativeEngine: Boolean
        get() {
            val dir = context.applicationInfo?.nativeLibraryDir.orEmpty()
            return dir.isNotBlank() && File(dir, "libpikafish.so").isFile
        }

    private val _state = MutableStateFlow<PikafishNnueState>(detectInstalledState())
    val state: StateFlow<PikafishNnueState> = _state.asStateFlow()

    /** 返回当前可续传的 `.part` 缓存字节数（0 表示无断点缓存）。 */
    fun partialDownloadBytes(): Long = ResumableMirrorDownloader.existingPartialBytes(partFile)

    fun refresh() {
        val active = synchronized(jobLock) { downloadJob?.isActive == true }
        if (active) return
        _state.value = detectInstalledState()
    }

    fun download(overrideUrl: String? = null, expectedSha256Override: String? = null) {
        synchronized(jobLock) {
            if (downloadJob?.isActive == true) return
            downloadJob = scope.launch {
                val target = targetFile
                val part = partFile
                val existingPartial = ResumableMirrorDownloader.existingPartialBytes(part)
                _state.value = PikafishNnueState.Downloading(
                    bytes = existingPartial,
                    total = 0L,
                    resumedFromBytes = existingPartial,
                )
                try {
                    target.parentFile?.mkdirs()
                    val candidates = buildCandidateUrls(overrideUrl)
                    val configuredSha = (expectedSha256Override ?: appSettings.pikafishExpectedSha256.value)
                        .trim()
                        .takeIf { it.isNotEmpty() }
                    // 若下载物可能是 .zip，则先不在 downloader 阶段用 .nnue 的 SHA 拒绝，待解压后对 .nnue 严格校验；
                    // 对直链 .nnue 则直接在 downloader 阶段完成多镜像 SHA256 故障转移校验。
                    val zipCandidateLikely = candidates.any { it.substringBefore('?').endsWith(".zip", ignoreCase = true) }
                    val downloaderSha = if (zipCandidateLikely) null else configuredSha

                    persistentLogStore.appendSystem(
                        LOG_CHANNEL_ID,
                        "NNUE_DOWNLOAD",
                        "开始下载皮卡鱼权重（候选线路 ${candidates.size} 条，已有断点 ${existingPartial}B）",
                    )

                    val dlResult = downloader.download(
                        candidateUrls = candidates,
                        partFile = part,
                        expectedSha256 = downloaderSha,
                        onProgress = { p ->
                            _state.value = PikafishNnueState.Downloading(
                                bytes = p.bytes,
                                total = p.total,
                                mirrorIndex = p.mirrorIndex,
                                mirrorCount = p.mirrorCount,
                                mirrorHost = p.mirrorHost,
                                resumedFromBytes = p.resumedFromBytes,
                            )
                        },
                    )

                    val installed = finalizeWeightFile(
                        partFile = dlResult.partFile,
                        target = target,
                        sourceUrl = dlResult.sourceUrl,
                        expectedSha256 = configuredSha,
                        precomputedRawSha256 = dlResult.sha256,
                    )
                    _state.value = installed
                    persistentLogStore.appendSystem(
                        LOG_CHANNEL_ID,
                        "NNUE_DOWNLOAD",
                        "下载并安装完成（${installed.sizeBytes}B，SHA256=${installed.sha256.take(12)}…，来源=${ResumableMirrorDownloader.extractHost(dlResult.sourceUrl)}，续传=${dlResult.resumedFromBytes}B）",
                    )
                } catch (e: CancellationException) {
                    // 保留 .part 与 .meta.json 以支持下次继续断点续传
                    val savedBytes = ResumableMirrorDownloader.existingPartialBytes(part)
                    persistentLogStore.appendSystem(
                        LOG_CHANNEL_ID,
                        "NNUE_DOWNLOAD",
                        "下载已取消，保留断点缓存 ${savedBytes}B",
                    )
                    _state.value = detectInstalledState()
                    throw e
                } catch (t: Throwable) {
                    if (t is Sha256MismatchException) {
                        ResumableMirrorDownloader.clearPartial(part)
                    }
                    val savedBytes = ResumableMirrorDownloader.existingPartialBytes(part)
                    Timber.e(t, "Pikafish NNUE download failed")
                    persistentLogStore.appendSystem(
                        LOG_CHANNEL_ID,
                        "NNUE_FAIL",
                        "下载失败：${t.message ?: t.javaClass.simpleName}（保留断点 ${savedBytes}B）",
                    )
                    _state.value = PikafishNnueState.Failed(
                        reason = t.message ?: t.javaClass.simpleName,
                        partialBytes = savedBytes,
                    )
                }
            }
        }
    }

    /** 从本地文件流导入 pikafish.nnue（支持直接选 .nnue 或内含 .nnue 的 .zip 压缩包）。 */
    suspend fun importFromStream(input: InputStream): Result<PikafishNnueState.Installed> =
        withContext(Dispatchers.IO) {
            val target = targetFile
            val importPart = File(target.parentFile ?: context.filesDir, IMPORT_PART_NAME)
            try {
                target.parentFile?.mkdirs()
                FileOutputStream(importPart).use { out -> copyWithLimit(input, out, MAX_EXTRACT_BYTES) }
                val configuredSha = appSettings.pikafishExpectedSha256.value.trim().takeIf { it.isNotEmpty() }
                val installed = finalizeWeightFile(
                    partFile = importPart,
                    target = target,
                    sourceUrl = "local://import",
                    expectedSha256 = configuredSha,
                    precomputedRawSha256 = null,
                )
                _state.value = installed
                persistentLogStore.appendSystem(
                    LOG_CHANNEL_ID,
                    "NNUE_VERIFY",
                    "本地导入成功（${installed.sizeBytes}B，SHA256=${installed.sha256.take(12)}…）",
                )
                Result.success(installed)
            } catch (e: CancellationException) {
                importPart.delete()
                throw e
            } catch (t: Throwable) {
                importPart.delete()
                Timber.e(t, "Pikafish NNUE import failed")
                persistentLogStore.appendSystem(
                    LOG_CHANNEL_ID,
                    "NNUE_FAIL",
                    "本地导入失败：${t.message ?: t.javaClass.simpleName}",
                )
                Result.failure(t)
            }
        }

    /**
     * 从已下载的本地文件安装皮卡鱼 NNUE 权重：
     * 自动识别并解压 `.zip` / `.gz` 压缩包，或直接接管任意命名（如 `pikafish_1798465603_278d3349.nnue`），
     * 最终统一重命名并原子替换至 `pikafish/pikafish.nnue` 供引擎调用。
     */
    suspend fun installFromFile(
        sourceFile: File,
        sourceUrl: String = "portal://install",
        expectedSha256: String? = null,
    ): Result<PikafishNnueState.Installed> = withContext(Dispatchers.IO) {
        val target = targetFile
        val importPart = File(target.parentFile ?: context.filesDir, IMPORT_PART_NAME)
        try {
            target.parentFile?.mkdirs()
            sourceFile.inputStream().use { input ->
                FileOutputStream(importPart).use { out -> copyWithLimit(input, out, MAX_EXTRACT_BYTES) }
            }
            val installed = finalizeWeightFile(
                partFile = importPart,
                target = target,
                sourceUrl = sourceUrl,
                expectedSha256 = expectedSha256,
                precomputedRawSha256 = null,
            )
            _state.value = installed
            persistentLogStore.appendSystem(
                LOG_CHANNEL_ID,
                "NNUE_PORTAL_INSTALL",
                "已解压/重命名为 pikafish.nnue（${installed.sizeBytes}B，SHA256=${installed.sha256.take(12)}…，来源=$sourceUrl）",
            )
            Result.success(installed)
        } catch (e: CancellationException) {
            importPart.delete()
            throw e
        } catch (t: Throwable) {
            importPart.delete()
            Timber.e(t, "Pikafish NNUE installFromFile failed")
            persistentLogStore.appendSystem(
                LOG_CHANNEL_ID,
                "NNUE_FAIL",
                "资源站安装失败：${t.message ?: t.javaClass.simpleName}",
            )
            Result.failure(t)
        }
    }

    /** 导出已安装的 pikafish.nnue 到目标输出流。 */
    suspend fun exportToStream(output: OutputStream): Result<Long> = withContext(Dispatchers.IO) {
        val file = targetFile
        if (!file.isFile || file.length() < MIN_VALID_NNUE_BYTES) {
            return@withContext Result.failure(IllegalStateException("尚未安装有效的 pikafish.nnue 权重"))
        }
        runCatching {
            file.inputStream().use { input -> input.copyTo(output) }
        }
    }

    /** 主动校验已安装权重的 SHA-256 完整性，并回写持久化元数据。 */
    suspend fun verifyInstalledIntegrity(expectedSha256: String? = null): Result<PikafishIntegrityReport> =
        withContext(Dispatchers.IO) {
            val file = targetFile
            if (!file.isFile || file.length() < MIN_VALID_NNUE_BYTES) {
                return@withContext Result.failure(IllegalStateException("尚未安装有效的 pikafish.nnue 权重"))
            }
            runCatching {
                val actual = ResumableMirrorDownloader.computeSha256(file)
                val meta = readInstalledMeta()
                val rawExpected = expectedSha256?.takeIf { it.isNotBlank() }
                    ?: appSettings.pikafishExpectedSha256.value.takeIf { it.isNotBlank() }
                    ?: meta?.sha256?.takeIf { it.isNotBlank() }
                val normalizedExpected = if (rawExpected != null) {
                    ResumableMirrorDownloader.normalizeSha256(rawExpected)
                        ?: throw IllegalArgumentException("期望 SHA-256 格式无效（需 64 位十六进制）")
                } else {
                    null
                }
                val valid = normalizedExpected == null || actual.equals(normalizedExpected, ignoreCase = true)
                val updatedMeta = InstalledNnueMeta(
                    sha256 = actual,
                    sizeBytes = file.length(),
                    sourceUrl = meta?.sourceUrl.orEmpty(),
                    verifiedAtMs = System.currentTimeMillis(),
                    expectedMatched = valid && normalizedExpected != null,
                )
                if (valid) {
                    writeInstalledMeta(updatedMeta)
                    _state.value = PikafishNnueState.Installed(
                        filePath = file.absolutePath,
                        sizeBytes = file.length(),
                        sha256 = actual,
                        verified = true,
                    )
                }
                val msg = when {
                    !valid -> "SHA-256 不匹配：实际 ${actual.take(12)}… ≠ 期望 ${normalizedExpected?.take(12)}…"
                    normalizedExpected != null -> "SHA-256 校验通过（${actual.take(12)}…）"
                    else -> "已计算并记录 SHA-256（${actual.take(12)}…）"
                }
                persistentLogStore.appendSystem(LOG_CHANNEL_ID, "NNUE_VERIFY", msg)
                PikafishIntegrityReport(
                    valid = valid,
                    actualSha256 = actual,
                    expectedSha256 = normalizedExpected,
                    sizeBytes = file.length(),
                    message = msg,
                )
            }
        }

    fun cancelDownload() {
        synchronized(jobLock) {
            downloadJob?.cancel()
            downloadJob = null
        }
    }

    /** 清理中断遗留的临时文件（解压/导入暂存与未完成的元数据临时文件）。 */
    fun cleanupOrphanTemps(): Int {
        val dir = targetFile.parentFile ?: return 0
        var removed = 0
        for (name in ORPHAN_TEMP_NAMES) {
            val f = File(dir, name)
            if (f.exists() && f.delete()) {
                removed++
            }
        }
        if (removed > 0) {
            persistentLogStore.appendSystem(
                LOG_CHANNEL_ID,
                "NNUE_CLEANUP",
                "已清理 $removed 个中断遗留临时文件",
            )
        }
        return removed
    }

    /** 对称清理未完成的断点续传缓存（`.part` 与 `.part.meta.json`）及遗留临时文件。 */
    fun clearPartialDownload() {
        val active = synchronized(jobLock) { downloadJob?.isActive == true }
        if (active) return
        ResumableMirrorDownloader.clearPartial(partFile)
        cleanupOrphanTemps()
        _state.value = detectInstalledState()
    }

    fun uninstall() {
        cancelDownload()
        scope.launch {
            val hadTarget = targetFile.exists()
            runCatching { targetFile.delete() }
                .onFailure { Timber.w(it, "Failed to delete pikafish.nnue") }
            runCatching { installedMetaFile.delete() }
                .onFailure { Timber.w(it, "Failed to delete pikafish.nnue.meta.json") }
            ResumableMirrorDownloader.clearPartial(partFile)
            val cleaned = cleanupOrphanTemps()
            if (hadTarget || cleaned > 0) {
                persistentLogStore.appendSystem(
                    LOG_CHANNEL_ID,
                    "NNUE_UNINSTALL",
                    "已卸载皮卡鱼权重并清理 $cleaned 个临时文件",
                )
            }
            _state.value = detectInstalledState()
        }
    }

    private fun detectInstalledState(): PikafishNnueState {
        val file = targetFile
        return if (file.isFile && file.length() >= MIN_VALID_NNUE_BYTES) {
            val meta = readInstalledMeta()?.takeIf { it.sizeBytes == file.length() }
            PikafishNnueState.Installed(
                filePath = file.absolutePath,
                sizeBytes = file.length(),
                sha256 = meta?.sha256.orEmpty(),
                verified = meta?.sha256?.isNotBlank() == true,
            )
        } else {
            PikafishNnueState.NotInstalled
        }
    }

    private fun readInstalledMeta(): InstalledNnueMeta? {
        val f = installedMetaFile
        if (!f.isFile) return null
        return runCatching {
            json.decodeFromString<InstalledNnueMeta>(f.readText(Charsets.UTF_8))
        }.onFailure {
            Timber.w(it, "Failed to read pikafish NNUE metadata: %s", f.absolutePath)
        }.getOrNull()
    }

    private fun writeInstalledMeta(meta: InstalledNnueMeta) {
        val dir = installedMetaFile.parentFile ?: return
        val tmp = File(dir, META_TMP_NAME)
        runCatching {
            dir.mkdirs()
            tmp.writeText(json.encodeToString(meta), Charsets.UTF_8)
            if (!tmp.renameTo(installedMetaFile)) {
                tmp.copyTo(installedMetaFile, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            tmp.delete()
            Timber.w(it, "Failed to persist pikafish NNUE metadata")
            persistentLogStore.appendSystem(
                LOG_CHANNEL_ID,
                "NNUE_FAIL",
                "元数据落盘失败：${it.message ?: it.javaClass.simpleName}",
            )
        }
    }

    private suspend fun buildCandidateUrls(overrideUrl: String?): List<String> {
        val mode = appSettings.componentMirrorMode.value
        if (!overrideUrl.isNullOrBlank()) {
            return DownloadMirrorResolver.expandSingleUrl(
                url = overrideUrl,
                useMirrorForGitHub = mode != DownloadMirrorMode.DIRECT,
            )
        }
        val custom = appSettings.pikafishCustomDownloadUrl.value
        val portalExtra = buildList {
            if (mode != DownloadMirrorMode.DIRECT && mode != DownloadMirrorMode.CUSTOM) {
                val dynamicUrls = runCatching {
                    portalRepository.findMatchingExtensions(listOf("pikafish", ".nnue", "nnue"))
                        .map { it.downloadUrl }
                }.getOrDefault(emptyList())
                addAll(dynamicUrls)
                addAll(DownloadMirrorResolver.portalPikafishMirrorUrls(appSettings.portalBaseUrl.value))
            }
        }
        val baseList = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = DEFAULT_NNUE_RELEASE_URL,
            mode = mode,
            customUrl = custom,
            extraMirrorUrls = portalExtra,
        ).toMutableList()
        if (mode != DownloadMirrorMode.CUSTOM) {
            val apiFallback = runCatching { resolveFallbackApiUrl() }
                .onFailure { Timber.w(it, "Failed to query fallback Pikafish releases API") }
                .getOrNull()
            if (!apiFallback.isNullOrBlank() && apiFallback !in baseList) {
                baseList.addAll(
                    DownloadMirrorResolver.expandSingleUrl(
                        apiFallback,
                        useMirrorForGitHub = mode == DownloadMirrorMode.AUTO_MIRROR,
                    )
                )
            }
        }
        return baseList.distinct()
    }

    private fun finalizeWeightFile(
        partFile: File,
        target: File,
        sourceUrl: String,
        expectedSha256: String?,
        precomputedRawSha256: String?,
    ): PikafishNnueState.Installed {
        val isZip = hasZipMagic(partFile)
        val isGzip = !isZip && hasGzipMagic(partFile)
        val workingFile = when {
            isZip -> {
                val extracted = File(target.parentFile ?: context.filesDir, EXTRACTED_PART_NAME)
                extractNnueFromZip(partFile, extracted)
                ResumableMirrorDownloader.clearPartial(partFile)
                extracted
            }
            isGzip -> {
                val extracted = File(target.parentFile ?: context.filesDir, EXTRACTED_PART_NAME)
                extractNnueFromGzip(partFile, extracted)
                ResumableMirrorDownloader.clearPartial(partFile)
                extracted
            }
            else -> partFile
        }
        val size = workingFile.length()
        if (size < MIN_VALID_NNUE_BYTES) {
            ResumableMirrorDownloader.clearPartial(workingFile)
            throw IllegalStateException("文件过小（$size 字节），不是有效的 pikafish.nnue 权重")
        }
        val finalSha256 = if (!isZip && !isGzip && !precomputedRawSha256.isNullOrBlank()) {
            precomputedRawSha256
        } else {
            ResumableMirrorDownloader.computeSha256(workingFile)
        }
        val normalizedExpected = if (expectedSha256.isNullOrBlank()) {
            null
        } else {
            ResumableMirrorDownloader.normalizeSha256(expectedSha256)
                ?: throw IllegalArgumentException("期望 SHA-256 格式无效（需 64 位十六进制）")
        }
        if (normalizedExpected != null && !finalSha256.equals(normalizedExpected, ignoreCase = true)) {
            ResumableMirrorDownloader.clearPartial(workingFile)
            throw Sha256MismatchException(normalizedExpected, finalSha256)
        }

        replaceFileWithBackup(workingFile, target)
        ResumableMirrorDownloader.metaFileFor(partFile).delete()
        writeInstalledMeta(
            InstalledNnueMeta(
                sha256 = finalSha256,
                sizeBytes = target.length(),
                sourceUrl = sourceUrl,
                verifiedAtMs = System.currentTimeMillis(),
                expectedMatched = normalizedExpected != null,
            ),
        )
        return PikafishNnueState.Installed(
            filePath = target.absolutePath,
            sizeBytes = target.length(),
            sha256 = finalSha256,
            verified = true,
        )
    }

    // 解压实现已下沉至 companion object.extractNnueFromZip，便于安全契约单测直调。

    private fun hasZipMagic(file: File): Boolean {
        if (file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val b = ByteArray(4)
                input.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte()
            }
        }.getOrDefault(false)
    }

    private fun hasGzipMagic(file: File): Boolean {
        if (file.length() < 2L) return false
        return runCatching {
            file.inputStream().use { input ->
                val b = ByteArray(2)
                input.read(b) == 2 && b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()
            }
        }.getOrDefault(false)
    }

    private fun resolveFallbackApiUrl(): String? {
        val apiConn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", ResumableMirrorDownloader.DEFAULT_USER_AGENT)
            setRequestProperty("Accept", "application/vnd.github.v3+json")
        }
        return try {
            if (apiConn.responseCode !in 200..299) return null
            val body = apiConn.inputStream.use { readBoundedUtf8(it, MAX_API_RESPONSE_BYTES) }
            val releases = json.parseToJsonElement(body).jsonArray
            for (rel in releases) {
                val assets = rel.jsonObject["assets"]?.jsonArray ?: continue
                for (asset in assets) {
                    val obj = asset.jsonObject
                    val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                    val url = obj["browser_download_url"]?.jsonPrimitive?.content.orEmpty()
                    if (name.endsWith(".nnue", ignoreCase = true) && DownloadMirrorResolver.isValidHttpUrl(url)) {
                        return url
                    }
                }
            }
            null
        } finally {
            apiConn.disconnect()
        }
    }

    companion object {
        // 必须与内置 libpikafish.so（official-pikafish/Pikafish master）架构版本一致
        const val DEFAULT_NNUE_RELEASE_URL =
            "https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue"
        const val RELEASES_API_URL =
            "https://api.github.com/repos/1hwsawf/luaegg/releases"
        private const val MIN_VALID_NNUE_BYTES = 1_000_000L
        internal const val LOG_CHANNEL_ID = "_pikafish_nnue"
        internal const val MAX_ZIP_ENTRIES = 1_000
        internal const val MAX_EXTRACT_BYTES = 256L * 1024L * 1024L
        internal const val MAX_API_RESPONSE_BYTES = 2L * 1024L * 1024L
        internal const val IMPORT_PART_NAME = "pikafish_import.part"
        internal const val EXTRACTED_PART_NAME = "pikafish_extracted.part"
        internal const val META_TMP_NAME = "pikafish.nnue.meta.json.tmp"
        internal const val BACKUP_FILE_NAME = "pikafish.nnue.bak"
        private val ORPHAN_TEMP_NAMES = listOf(IMPORT_PART_NAME, EXTRACTED_PART_NAME, META_TMP_NAME, BACKUP_FILE_NAME)

        internal fun readBoundedUtf8(input: InputStream, maxBytes: Long): String {
            val out = ByteArrayOutputStream()
            copyWithLimit(input, out, maxBytes)
            return out.toString(Charsets.UTF_8.name())
        }

        internal fun replaceFileWithBackup(source: File, target: File) {
            val backup = File(target.parentFile ?: File("."), BACKUP_FILE_NAME)
            val hadExisting = target.exists()
            if (hadExisting) {
                if (backup.exists()) backup.delete()
                if (!target.renameTo(backup)) {
                    target.copyTo(backup, overwrite = true)
                    target.delete()
                }
            }
            try {
                if (!source.renameTo(target)) {
                    source.copyTo(target, overwrite = true)
                    source.delete()
                }
                if (backup.exists()) backup.delete()
            } catch (t: Throwable) {
                runCatching { if (target.exists()) target.delete() }
                if (hadExisting && backup.exists()) {
                    runCatching {
                        if (!backup.renameTo(target)) {
                            backup.copyTo(target, overwrite = true)
                            backup.delete()
                        }
                    }.onFailure { restoreErr ->
                        Timber.w(restoreErr, "Failed to restore pikafish backup after replacement error")
                    }
                }
                throw t
            }
        }

        internal fun copyWithLimit(input: InputStream, output: OutputStream, maxBytes: Long): Long {
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    throw SecurityException("文件体积超过安全上限（>$maxBytes 字节）")
                }
                output.write(buffer, 0, read)
            }
            return total
        }

        internal fun extractNnueFromZip(
            zipFile: File,
            outFile: File,
            maxEntries: Int = MAX_ZIP_ENTRIES,
            maxBytes: Long = MAX_EXTRACT_BYTES,
        ): String {
            val stagingDir = outFile.parentFile ?: File(".")
            var entryCount = 0
            var matchedEntryName: String? = null
            try {
                ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        try {
                            entryCount++
                            if (entryCount > maxEntries) {
                                throw SecurityException("压缩包条目数超过安全上限（>$maxEntries）")
                            }
                            if (entry.isDirectory) continue
                            val resolved = runCatching { SafePath.resolve(stagingDir, entry.name) }.getOrNull()
                            if (resolved == null) {
                                if (entry.name.endsWith(".nnue", ignoreCase = true)) {
                                    throw SecurityException("检测到非法压缩包路径：${entry.name}")
                                }
                                Timber.w("Skipping unsafe zip entry: %s", entry.name)
                                continue
                            }
                            if (entry.name.endsWith(".nnue", ignoreCase = true)) {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    copyWithLimit(zis, fos, maxBytes)
                                }
                                matchedEntryName = entry.name
                                break
                            }
                        } finally {
                            zis.closeEntry()
                        }
                    }
                }
            } catch (t: Throwable) {
                outFile.delete()
                throw t
            }
            return matchedEntryName ?: run {
                outFile.delete()
                throw IllegalStateException("压缩包中未找到 .nnue 权重文件")
            }
        }

        internal fun extractNnueFromGzip(
            gzipFile: File,
            outFile: File,
            maxBytes: Long = MAX_EXTRACT_BYTES,
        ) {
            try {
                outFile.parentFile?.mkdirs()
                GZIPInputStream(gzipFile.inputStream().buffered()).use { gis ->
                    FileOutputStream(outFile).use { fos ->
                        copyWithLimit(gis, fos, maxBytes)
                    }
                }
            } catch (t: Throwable) {
                outFile.delete()
                throw t
            }
        }

        /**
         * 判断下载产物是否为皮卡鱼 NNUE 权重（支持任意命名的 `.nnue`、`.nnue.gz`，如 `pikafish_1798465603_278d3349.nnue`，
         * 或内含 `.nnue` 条目的 `.zip` 压缩包）。
         */
        fun isPikafishNnuePayload(file: File, hintName: String = ""): Boolean {
            val lower = hintName.trim().lowercase()
            if (lower.endsWith(".nnue") || lower.endsWith(".nnue.gz")) return true
            if (file.length() >= 4L) {
                val isZip = runCatching {
                    file.inputStream().use { input ->
                        val b = ByteArray(4)
                        input.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte()
                    }
                }.getOrDefault(false)
                if (isZip) {
                    return runCatching {
                        ZipInputStream(file.inputStream().buffered()).use { zis ->
                            var count = 0
                            while (count < MAX_ZIP_ENTRIES) {
                                val entry = zis.nextEntry ?: break
                                count++
                                val match = !entry.isDirectory && entry.name.endsWith(".nnue", ignoreCase = true)
                                zis.closeEntry()
                                if (match) return@use true
                            }
                            false
                        }
                    }.getOrDefault(false)
                }
            }
            return lower.contains("pikafish") && lower.contains("nnue")
        }
    }
}
