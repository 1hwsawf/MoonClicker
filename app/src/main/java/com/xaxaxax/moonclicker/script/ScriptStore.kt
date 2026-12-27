package com.xaxaxax.moonclicker.script

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 掃描腳本資料夾根目錄，就是全部。
 *
 * 根目錄選在**外部**私有目錄而不是 `filesDir`：兩者都不需要權限，但前者使用者用檔案管理員
 * 或接電腦看得到、改得動。既然沒有內建編輯器，外部編輯就是主要工作流程，路徑必須看得見。
 */
@Singleton
class ScriptStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    /** 使用者可以直接把資料夾丟進來的路徑。UI 會把它顯示出來。 */
    val root: File
        get() = File(context.getExternalFilesDir(null), ROOT_DIR_NAME).also { it.mkdirs() }

    private val writeLock = Any()

    private val _scripts = MutableStateFlow<List<Script>>(emptyList())
    val scripts: StateFlow<List<Script>> = _scripts.asStateFlow()

    private val _sourceRevision = MutableStateFlow(0L)
    val sourceRevision: StateFlow<Long> = _sourceRevision.asStateFlow()

    init {
        ScriptArchive.cleanupOrphanStagingDirs(root)
        refresh()
    }

    fun refresh() {
        _scripts.value = scan(root)
    }

    fun find(id: String): Script? = _scripts.value.firstOrNull { it.id == id }

    fun findByUniqueId(uniqueId: String): Script? =
        _scripts.value.firstOrNull { it.uniqueId == uniqueId }

    /** 讀 `main.lua`。讀不到就回 null——UI 需要能區分「空腳本」與「檔案不見了」。 */
    fun readSource(script: Script): String? {
        if (!script.mainFile.isFile) return null
        return readUtf8Bounded(script.mainFile, MAX_SOURCE_BYTES)
    }

    /** 原子寫回 `main.lua` 並通知觀察者重新讀取，避免異常中斷導致腳本截斷。 */
    fun writeSource(script: Script, content: String): Boolean = synchronized(writeLock) {
        runCatching {
            writeTextAtomically(script.mainFile, content)
            _sourceRevision.value += 1L
            true
        }.onFailure { Timber.w(it, "Could not write ${script.mainFile.path}") }.getOrDefault(false)
    }

    /** 外部（如 MCP 或統一倉儲層）修改 `main.lua` 後主動觸發 UI 重新載入。 */
    fun notifySourceChanged() {
        _sourceRevision.value += 1L
    }

    /** 腳本資料夾裡的圖片，也就是 `vision` 用得到的模板（防符號連結越界）。 */
    fun templates(script: Script): List<File> {
        if (!script.dir.isDirectory) return emptyList()
        val rootPath = runCatching { script.dir.canonicalFile.toPath() }
            .onFailure { Timber.w(it, "Could not resolve script dir %s", script.dir.path) }
            .getOrNull() ?: return emptyList()
        return script.dir.walkTopDown()
            .maxDepth(TEMPLATE_SCAN_DEPTH)
            .filter { file ->
                if (!file.isFile || file.extension.lowercase() !in IMAGE_EXTENSIONS) return@filter false
                runCatching { file.canonicalFile.toPath().startsWith(rootPath) }.getOrDefault(false)
            }
            .sortedBy { it.name }
            .toList()
    }

    fun delete(script: Script): Boolean {
        val deleted = safeDeleteScriptDir(root, script.dir)
        refresh()
        return deleted
    }

    companion object {
        const val ROOT_DIR_NAME = "scripts"
        const val MAX_SOURCE_BYTES: Long = 8L * 1024 * 1024
        const val MAX_META_BYTES: Long = 1L * 1024 * 1024
        private const val TMP_SUFFIX = ".tmp"
        private const val TEMPLATE_SCAN_DEPTH = 3
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

        /** 原子寫入 UTF-8 文本到目標檔案，失敗時自動清理殘留 `.tmp`。 */
        fun writeTextAtomically(target: File, content: String) {
            val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.path}")
            parent.mkdirs()
            val tmp = File(parent, "${target.name}$TMP_SUFFIX")
            try {
                tmp.writeText(content, Charsets.UTF_8)
                if (tmp.renameTo(target)) return
                if (target.exists() && !target.delete()) {
                    throw IOException("Failed to replace ${target.name}")
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    if (!tmp.delete()) {
                        Timber.w("Failed to delete tmp file after fallback copy: %s", tmp.name)
                    }
                }
            } catch (e: IOException) {
                if (tmp.exists() && !tmp.delete()) {
                    Timber.w("Failed to delete leftover tmp file: %s", tmp.name)
                }
                throw e
            }
        }

        /**
         * 經由 [SafePath] 驗證後安全刪除腳本目錄，防止異常路徑越界刪除 [root] 本身或外部目錄。
         */
        fun safeDeleteScriptDir(root: File, scriptDir: File): Boolean {
            val resolved = SafePath.resolve(root, scriptDir.name) ?: run {
                Timber.w("Refusing to delete script dir outside root: %s", scriptDir.path)
                return false
            }
            val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return false
            val targetCanonical = runCatching { scriptDir.canonicalFile }.getOrNull() ?: return false
            val resolvedCanonical = runCatching { resolved.canonicalFile }.getOrNull() ?: return false
            if (targetCanonical == rootCanonical || targetCanonical != resolvedCanonical) {
                Timber.w("Refusing to delete script dir failing boundary check: %s", scriptDir.path)
                return false
            }
            return targetCanonical.deleteRecursively()
        }

        /**
         * 純函式，好在 JVM 測試裡直接餵一個暫存目錄進來。
         *
         * 沒有 `main.lua` 的資料夾不算腳本——那多半是使用者放的素材或半成品，
         * 列出來只會讓「按下播放卻什麼都沒發生」。
         */
        fun scan(root: File): List<Script> {
            // "." 開頭的資料夾（例如 vision-test 用的 scratch 腳本）是內部用途，不當成
            // 使用者腳本列出來。
            val dirs = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: return emptyList()
            return dirs.mapNotNull { dir ->
                if (!File(dir, Script.MAIN_FILE).isFile) return@mapNotNull null
                val metaFile = File(dir, Script.META_FILE)
                val metaJson = if (metaFile.isFile) {
                    readUtf8Bounded(metaFile, MAX_META_BYTES)
                } else {
                    null
                }
                Script.from(dir, metaJson)
            }.sortedBy { it.name.lowercase() }
        }

        /** 有界读取 UTF-8 文本文件，超限时记录告警并返回 null，避免大文件 OOM。 */
        fun readUtf8Bounded(file: File, maxBytes: Long): String? {
            if (maxBytes <= 0L || !file.isFile) return null
            return runCatching {
                if (file.length() > maxBytes) {
                    Timber.w("Skipping oversized file %s (%d > %d bytes)", file.name, file.length(), maxBytes)
                    return@runCatching null
                }
                file.inputStream().use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            Timber.w("File %s exceeded %d byte limit while reading", file.name, maxBytes)
                            return@runCatching null
                        }
                        out.write(buf, 0, read)
                    }
                    out.toString(Charsets.UTF_8.name())
                }
            }.onFailure { Timber.w(it, "Could not read %s", file.path) }.getOrNull()
        }

        /** 对称清理脚本目录下可能因异常中断残留的 `.tmp` 临时文件，返回删除数量。 */
        fun cleanupOrphanTemps(scriptDir: File): Int {
            if (!scriptDir.isDirectory) return 0
            var removed = 0
            scriptDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(TMP_SUFFIX)) {
                    if (file.delete()) {
                        removed++
                    } else {
                        Timber.w("Failed to delete orphan script tmp file: %s", file.path)
                    }
                }
            }
            return removed
        }
    }
}
