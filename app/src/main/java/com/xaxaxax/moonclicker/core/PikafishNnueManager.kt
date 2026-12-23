package com.xaxaxax.moonclicker.core

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/** 皮卡鱼 NNUE 权重文件的安装状态。 */
sealed interface PikafishNnueState {
    data object NotInstalled : PikafishNnueState
    data class Downloading(val bytes: Long, val total: Long) : PikafishNnueState
    data class Installed(val filePath: String, val sizeBytes: Long) : PikafishNnueState
    data class Failed(val reason: String) : PikafishNnueState
}

/**
 * 皮卡鱼（Pikafish）NNUE 权重文件下载与管理器：
 * - 支持国内 GitHub 加速镜像自动回退、第三方自定义直链（.nnue 或 .zip）、本地导入与导出备份。
 * - 保存至 `getExternalFilesDir(null)/pikafish/pikafish.nnue`（UciEngineManager 最高优先级自动查找路径）。
 */
@Singleton
class PikafishNnueManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private var downloadJob: Job? = null

    val targetFile: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "pikafish/pikafish.nnue")

    val hasNativeEngine: Boolean
        get() {
            val dir = context.applicationInfo?.nativeLibraryDir.orEmpty()
            return dir.isNotBlank() && File(dir, "libpikafish.so").isFile
        }

    private val _state = MutableStateFlow<PikafishNnueState>(detectInstalledState())
    val state: StateFlow<PikafishNnueState> = _state.asStateFlow()

    fun refresh() {
        if (downloadJob?.isActive == true) return
        _state.value = detectInstalledState()
    }

    fun download(overrideUrl: String? = null) {
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            _state.value = PikafishNnueState.Downloading(0L, 0L)
            val target = targetFile
            val partFile = File(target.parentFile ?: context.filesDir, "pikafish.nnue.part")
            try {
                target.parentFile?.mkdirs()
                val candidates = buildCandidateUrls(overrideUrl)
                var lastErr: Throwable? = null
                var downloaded = false
                for (url in candidates) {
                    currentCoroutineContext().ensureActive()
                    partFile.delete()
                    try {
                        streamDownload(url, partFile)
                        downloaded = true
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        lastErr = t
                        Timber.w(t, "Pikafish NNUE mirror failed: %s", url)
                    }
                }
                if (!downloaded) {
                    throw (lastErr ?: IllegalStateException("所有下载地址均不可达"))
                }
                val installed = finalizeWeightFile(partFile, target)
                _state.value = installed
            } catch (e: CancellationException) {
                partFile.delete()
                _state.value = detectInstalledState()
                throw e
            } catch (t: Throwable) {
                partFile.delete()
                Timber.e(t, "Pikafish NNUE download failed")
                _state.value = PikafishNnueState.Failed(t.message ?: t.javaClass.simpleName)
            }
        }
    }

    /** 从本地文件流导入 pikafish.nnue（支持直接选 .nnue 或内含 .nnue 的 .zip 压缩包）。 */
    suspend fun importFromStream(input: InputStream): Result<PikafishNnueState.Installed> =
        withContext(Dispatchers.IO) {
            val target = targetFile
            val partFile = File(target.parentFile ?: context.filesDir, "pikafish_import.part")
            try {
                target.parentFile?.mkdirs()
                FileOutputStream(partFile).use { out -> input.copyTo(out) }
                val installed = finalizeWeightFile(partFile, target)
                _state.value = installed
                Result.success(installed)
            } catch (t: Throwable) {
                partFile.delete()
                Timber.e(t, "Pikafish NNUE import failed")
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

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    fun uninstall() {
        cancelDownload()
        scope.launch {
            runCatching { targetFile.delete() }
            runCatching { File(targetFile.parentFile, "pikafish.nnue.part").delete() }
            _state.value = detectInstalledState()
        }
    }

    private fun detectInstalledState(): PikafishNnueState {
        val file = targetFile
        return if (file.isFile && file.length() >= MIN_VALID_NNUE_BYTES) {
            PikafishNnueState.Installed(file.absolutePath, file.length())
        } else {
            PikafishNnueState.NotInstalled
        }
    }

    private fun buildCandidateUrls(overrideUrl: String?): List<String> {
        val mode = appSettings.componentMirrorMode.value
        if (!overrideUrl.isNullOrBlank()) {
            return DownloadMirrorResolver.expandSingleUrl(
                url = overrideUrl,
                useMirrorForGitHub = mode != DownloadMirrorMode.DIRECT,
            )
        }
        val custom = appSettings.pikafishCustomDownloadUrl.value
        val baseList = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = DEFAULT_NNUE_RELEASE_URL,
            mode = mode,
            customUrl = custom,
        ).toMutableList()
        if (mode != DownloadMirrorMode.CUSTOM) {
            val apiFallback = runCatching { resolveFallbackApiUrl() }.getOrNull()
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

    private fun finalizeWeightFile(partFile: File, target: File): PikafishNnueState.Installed {
        val workingFile = if (hasZipMagic(partFile)) {
            val extracted = File(target.parentFile ?: context.filesDir, "pikafish_extracted.part")
            extractNnueFromZip(partFile, extracted)
            partFile.delete()
            extracted
        } else {
            partFile
        }
        val size = workingFile.length()
        if (size < MIN_VALID_NNUE_BYTES) {
            workingFile.delete()
            throw IllegalStateException("文件过小（$size 字节），不是有效的 pikafish.nnue 权重")
        }
        if (target.exists()) target.delete()
        if (!workingFile.renameTo(target)) {
            workingFile.copyTo(target, overwrite = true)
            workingFile.delete()
        }
        return PikafishNnueState.Installed(target.absolutePath, target.length())
    }

    private fun extractNnueFromZip(zipFile: File, outFile: File) {
        var found = false
        ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (!entry.isDirectory && entry.name.endsWith(".nnue", ignoreCase = true)) {
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                    found = true
                    break
                }
            }
        }
        if (!found) {
            outFile.delete()
            throw IllegalStateException("压缩包中未找到 .nnue 权重文件")
        }
    }

    private fun hasZipMagic(file: File): Boolean {
        if (file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val b = ByteArray(4)
                input.read(b) == 4 && b[0] == 0x50.toByte() && b[1] == 0x4B.toByte()
            }
        }.getOrDefault(false)
    }

    private fun resolveFallbackApiUrl(): String? {
        val apiConn = openConnection(RELEASES_API_URL, accept = "application/vnd.github.v3+json")
        return try {
            if (apiConn.responseCode !in 200..299) return null
            val body = apiConn.inputStream.bufferedReader().use { it.readText() }
            val releases = json.parseToJsonElement(body).jsonArray
            for (rel in releases) {
                val assets = rel.jsonObject["assets"]?.jsonArray ?: continue
                for (asset in assets) {
                    val obj = asset.jsonObject
                    val name = obj["name"]?.jsonPrimitive?.content.orEmpty()
                    val url = obj["browser_download_url"]?.jsonPrimitive?.content.orEmpty()
                    if (name.endsWith(".nnue", ignoreCase = true) && url.isNotBlank()) {
                        return url
                    }
                }
            }
            null
        } finally {
            apiConn.disconnect()
        }
    }

    private suspend fun streamDownload(urlStr: String, destFile: File) {
        val conn = openConnection(urlStr)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val total = conn.contentLengthLong.coerceAtLeast(0L)
            var downloaded = 0L
            var lastEmitBytes = 0L
            var lastEmitTime = 0L
            val buffer = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (downloaded - lastEmitBytes >= 128 * 1024 || now - lastEmitTime >= 150L) {
                            lastEmitBytes = downloaded
                            lastEmitTime = now
                            _state.value = PikafishNnueState.Downloading(downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
            _state.value = PikafishNnueState.Downloading(downloaded, total)
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(
        urlStr: String,
        method: String = "GET",
        accept: String = "*/*",
    ): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MoonClicker-XQ/1.1.51")
            setRequestProperty("Accept", accept)
        }
    }

    companion object {
        // 必须与内置 libpikafish.so（official-pikafish/Pikafish master）架构版本一致
        const val DEFAULT_NNUE_RELEASE_URL =
            "https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue"
        const val RELEASES_API_URL =
            "https://api.github.com/repos/1hwsawf/luaegg/releases"
        private const val MIN_VALID_NNUE_BYTES = 1_000_000L
    }
}
