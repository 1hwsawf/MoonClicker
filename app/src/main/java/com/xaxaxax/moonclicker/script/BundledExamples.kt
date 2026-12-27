package com.xaxaxax.moonclicker.script

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 打包在 APK 裡的範例腳本（`assets/examples/<名稱>.zip`，由 `:app:bundleExamples` 從 repo 的
 * `examples/` 產生）。安裝走 [ScriptArchive.import]，與使用者匯入 zip 是同一條路。
 */
@Singleton
class BundledExamples @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    data class Example(
        /** asset 檔名去掉 `.zip`，也是安裝時建議的資料夾名。 */
        val assetName: String,
        val name: String,
        val description: String?,
        val uniqueId: String?,
    )

    fun list(): List<Example> {
        val names = runCatching { context.assets.list(ASSET_DIR) }
            .onFailure { Timber.w(it, "failed to list bundled examples asset directory") }
            .getOrNull()
            .orEmpty()
        return names.filter { it.endsWith(".zip") }.sorted().mapNotNull { file ->
            val assetName = file.removeSuffix(".zip")
            if (!isValidAssetName(assetName)) {
                Timber.w("ignored bundled example with unsafe name: %s", file)
                return@mapNotNull null
            }
            runCatching {
                context.assets.open("$ASSET_DIR/$file").use { read(assetName, it) }
            }.onFailure { Timber.e(it, "failed to read bundled example %s", file) }.getOrNull()
        }
    }

    fun install(example: Example, root: File): ScriptArchive.ImportResult {
        require(isValidAssetName(example.assetName)) { "非法示例名称: ${example.assetName}" }
        return context.assets.open("$ASSET_DIR/${example.assetName}.zip").use { input ->
            ScriptArchive.import(input, root, example.assetName)
        }
    }

    companion object {
        private const val ASSET_DIR = "examples"
        const val MAX_META_BYTES = 1024 * 1024
        const val MAX_SCAN_ENTRIES = 1000
        private val json = Json { ignoreUnknownKeys = true }

        /** 校驗範例 asset 名稱不含路徑分隔符、父目錄引用或控制字元。 */
        fun isValidAssetName(name: String): Boolean {
            if (name.isBlank() || name == "." || name == "..") return false
            if (name.contains('/') || name.contains('\\') || name.contains("..")) return false
            if (name.any { it.code < 0x20 || it.code == 0x7F }) return false
            return true
        }

        /** 從 zip 根目錄的 `script.json` 讀出名稱與說明（帶條目數與體積上限）；沒有或損壞就用 [assetName]。 */
        fun read(assetName: String, zip: InputStream): Example {
            var meta: ScriptMeta? = null
            ZipInputStream(zip).use { stream ->
                var scanned = 0
                while (scanned < MAX_SCAN_ENTRIES) {
                    val entry = stream.nextEntry ?: break
                    scanned++
                    try {
                        if (!entry.isDirectory && entry.name == Script.META_FILE) {
                            val raw = readBoundedUtf8(stream, MAX_META_BYTES)
                            if (raw != null) {
                                meta = runCatching { json.decodeFromString<ScriptMeta>(raw) }
                                    .onFailure { Timber.w(it, "failed to parse script.json for bundled example %s", assetName) }
                                    .getOrNull()
                            } else {
                                Timber.w("bundled example %s script.json exceeded %d bytes", assetName, MAX_META_BYTES)
                            }
                            break
                        }
                    } finally {
                        runCatching { stream.closeEntry() }
                            .onFailure { Timber.w(it, "failed to close zip entry for bundled example %s", assetName) }
                    }
                }
            }
            return Example(
                assetName = assetName,
                name = meta?.name ?: assetName,
                description = meta?.description,
                uniqueId = meta?.uniqueId,
            )
        }

        private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
