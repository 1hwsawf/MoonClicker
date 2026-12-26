package com.xaxaxax.moonclicker.ocr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.coroutines.cancellation.CancellationException

sealed interface OcrPackState {
    /** 這個行程的 ABI 沒有套件。 */
    data class Unsupported(val abi: String) : OcrPackState
    data object NotInstalled : OcrPackState
    /** [total] 為 -1 表示伺服器沒給長度。 */
    data class Downloading(val bytes: Long, val total: Long) : OcrPackState
    data object Verifying : OcrPackState
    data class Installed(val version: Int, val dir: File) : OcrPackState
    data class Failed(val reason: String) : OcrPackState
}

/** 一次下載：內容串流與長度（-1 表示未知）。 */
class PackDownload(val stream: InputStream, val length: Long)

/**
 * 下載、驗證並安裝 OCR 套件（ADR-0018）。
 *
 * 套件解壓到 [root]`/v<版本>/`。[root] 必須在 app 的 `filesDir` 底下：`libonnxruntime.so` 放在
 * 外部儲存會被 linker namespace 拒絕。解壓先寫進 `v<版本>.tmp/`、逐檔驗完雜湊才以 `.bak` 保護回滾式替換，
 * 中斷或損壞不會留下半套或毀損既有可用套件。
 *
 * @param pack 這個行程 ABI 的套件；`null` 表示不支援。
 * @param open 開啟下載串流；預設走 HTTPS，測試時換掉。
 */
class OcrPackInstaller(
    private val root: File,
    private val downloadDir: File,
    private val pack: OcrPack?,
    private val unsupportedAbi: String,
    private val open: (url: String) -> PackDownload = ::httpDownload,
    maxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
) {
    private val effectiveMaxDownloadBytes: Long = maxDownloadBytes.coerceAtLeast(1L)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(installedState())
    val state: StateFlow<OcrPackState> = _state.asStateFlow()

    /** 已安裝的套件目錄；未安裝回傳 `null`。 */
    val installedDir: File?
        get() = (_state.value as? OcrPackState.Installed)?.dir

    /** 套件保存根目錄（供 UI 展示安裝路徑）。 */
    val storageRoot: File
        get() = root

    /** 官方預設下載 URL；不支援的 ABI 回傳 `null`。 */
    val officialUrl: String?
        get() = pack?.url

    /** 下載並安裝，支援多組候選 URL（如國內加速鏡像、第三方直鏈）自動回退。 */
    suspend fun download(candidateUrls: List<String> = emptyList()) = mutex.withLock {
        val pack = pack ?: return@withLock
        val urls = candidateUrls.filter { it.isNotBlank() }.ifEmpty { listOf(pack.url) }
        withContext(Dispatchers.IO) {
            downloadDir.mkdirs()
            val part = File(downloadDir, "ocr-pack-${pack.abi}.zip.part")
            var lastError: Throwable? = null
            try {
                for (url in urls) {
                    currentCoroutineContext().ensureActive()
                    part.delete()
                    try {
                        open(url).let { download ->
                            download.stream.use { input ->
                                if (download.length > effectiveMaxDownloadBytes) {
                                    throw IOException("OCR 套件声明体积超过安全上限（${download.length} > $effectiveMaxDownloadBytes 字节）")
                                }
                                part.outputStream().use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var bytes = 0L
                                    _state.value = OcrPackState.Downloading(0, download.length)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val read = input.read(buffer)
                                        if (read < 0) break
                                        bytes += read
                                        if (bytes > effectiveMaxDownloadBytes) {
                                            throw IOException("OCR 套件下载超过安全上限（$effectiveMaxDownloadBytes 字节）")
                                        }
                                        output.write(buffer, 0, read)
                                        _state.value = OcrPackState.Downloading(bytes, download.length)
                                    }
                                }
                            }
                        }
                        install(pack, part)
                        return@withContext
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        Timber.w(e, "OcrPackInstaller mirror failed: %s", url)
                        lastError = e
                    } catch (e: IllegalArgumentException) {
                        Timber.w(e, "OcrPackInstaller invalid url: %s", url)
                        lastError = e
                    }
                }
                _state.value = OcrPackState.Failed(lastError?.message ?: "所有下载源均失败")
            } catch (e: CancellationException) {
                _state.value = installedState()
                throw e
            } finally {
                part.delete()
            }
        }
    }

    /** 將已安裝的 OCR 套件檔案打包匯出為標準 ZIP，方便離線備份與跨機導入。 */
    suspend fun exportToZip(output: OutputStream): Boolean = mutex.withLock {
        val dir = installedDir ?: return@withLock false
        val pack = pack ?: return@withLock false
        withContext(Dispatchers.IO) {
            ZipOutputStream(output.buffered()).use { zos ->
                for (name in pack.files.keys) {
                    val file = File(dir, name)
                    if (!file.isFile) return@withContext false
                    zos.putNextEntry(ZipEntry(name))
                    try {
                        file.inputStream().use { it.copyTo(zos) }
                    } finally {
                        runCatching { zos.closeEntry() }
                    }
                }
            }
            true
        }
    }

    /** 從本機的 zip 安裝，驗證方式與下載相同。給測試與手動側載用。 */
    suspend fun installFromZip(zip: File) = mutex.withLock {
        val pack = pack ?: return@withLock
        withContext(Dispatchers.IO) {
            try {
                install(pack, zip)
            } catch (e: IOException) {
                Timber.w(e, "OcrPackInstaller installFromZip failed: %s", zip.absolutePath)
                _state.value = OcrPackState.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    suspend fun uninstall() = mutex.withLock {
        withContext(Dispatchers.IO) { root.deleteRecursively() }
        _state.value = installedState()
    }

    /** 對稱清理因安裝/下載異常殘留的 `.tmp`、`.bak` 與 `.zip.part` 暫存檔案。 */
    fun cleanupOrphanTemps(): Int {
        var removed = 0
        root.takeIf { it.isDirectory }?.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp") || f.name.endsWith(".bak")) {
                if (f.deleteRecursively()) removed++
            }
        }
        downloadDir.takeIf { it.isDirectory }?.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith("ocr-pack-") && f.name.endsWith(".zip.part")) {
                if (f.delete()) removed++
            }
        }
        return removed
    }

    private fun install(pack: OcrPack, zip: File) {
        _state.value = OcrPackState.Verifying
        root.mkdirs()
        val staging = File(root, "v${pack.version}.tmp")
        staging.deleteRecursively()
        staging.mkdirs()

        val seen = mutableSetOf<String>()
        var totalExtractedBytes = 0L
        try {
            ZipInputStream(zip.inputStream().buffered()).use { entries ->
                while (true) {
                    val entry = entries.nextEntry ?: break
                    try {
                        // 只取釘了雜湊的檔案，其他（授權、pack.json）不落地；名稱是白名單，也就不會有路徑穿越。
                        val expected = pack.files[entry.name] ?: continue
                        val digest = MessageDigest.getInstance("SHA-256")
                        File(staging, entry.name).outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = entries.read(buffer)
                                if (read < 0) break
                                totalExtractedBytes += read
                                if (totalExtractedBytes > effectiveMaxDownloadBytes) {
                                    throw IOException("OCR 套件解压体积超过安全上限（$effectiveMaxDownloadBytes 字节）")
                                }
                                digest.update(buffer, 0, read)
                                output.write(buffer, 0, read)
                            }
                        }
                        val actual = digest.digest().joinToString("") { "%02x".format(it) }
                        if (actual != expected) {
                            throw IOException("${entry.name} failed verification (SHA-256 $actual)")
                        }
                        seen += entry.name
                    } finally {
                        runCatching { entries.closeEntry() }
                    }
                }
            }
            val missing = pack.files.keys - seen
            if (missing.isNotEmpty()) {
                throw IOException("OCR pack is missing ${missing.sorted().joinToString()}")
            }

            val target = File(root, "v${pack.version}")
            val backup = File(root, "v${pack.version}.bak")
            backup.deleteRecursively()
            val hadExisting = target.exists()
            if (hadExisting && !target.renameTo(backup)) {
                throw IOException("cannot backup existing OCR pack at $target")
            }
            if (!staging.renameTo(target)) {
                if (hadExisting && backup.exists()) {
                    backup.renameTo(target)
                }
                throw IOException("cannot move OCR pack into $target")
            }
            backup.deleteRecursively()
            root.listFiles()?.filter { it != target }?.forEach { it.deleteRecursively() }
            _state.value = OcrPackState.Installed(pack.version, target)
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    private fun installedState(): OcrPackState {
        val pack = pack ?: return OcrPackState.Unsupported(unsupportedAbi)
        val dir = File(root, "v${pack.version}")
        return if (dir.isDirectory) OcrPackState.Installed(pack.version, dir) else OcrPackState.NotInstalled
    }

    /** 校验指定版本目录是否包含全部必需非空模型文件（与既有目录存在判定解耦，保持 100% 向后兼容）。 */
    fun hasCompleteFiles(dir: File): Boolean {
        val p = pack ?: return false
        return dir.isDirectory && p.files.keys.all { name ->
            val f = File(dir, name)
            f.isFile && f.length() > 0L
        }
    }

    companion object {
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L
    }
}

private fun httpDownload(url: String): PackDownload {
    val parsed = URL(url)
    val scheme = parsed.protocol.lowercase()
    if (scheme != "http" && scheme != "https") {
        throw IllegalArgumentException("仅支持 http/https OCR 下载源: $url")
    }
    val connection = parsed.openConnection() as HttpURLConnection
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    val code = connection.responseCode
    if (code != HttpURLConnection.HTTP_OK) {
        connection.disconnect()
        throw IOException("HTTP $code from $url")
    }
    val guardedStream = object : FilterInputStream(connection.inputStream) {
        override fun close() {
            try {
                super.close()
            } finally {
                connection.disconnect()
            }
        }
    }
    return PackDownload(guardedStream, connection.contentLengthLong)
}
