package com.xaxaxax.moonclicker.script

import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 面向 Lua `fs.*` 的沙盒文件读写模块（M3-10）：
 * - 严格基于规范路径校验（与 `SafePath` 同源防穿越规则），所有读写、列目录、哈希与 ZIP 压缩/解压均锁定在脚本目录内；
 * - 拒绝绝对路径、`..` 目录逃逸、越界符号链接、空字节注入、删除沙盒根目录、自重命名/自拷贝毁损及 Zip-Slip / Zip-Bomb 攻击；
 * - 全纯 Kotlin 实现（内置 Base64 与 JSON 序列化），零外部依赖，JVM 单测与 Android 运行时行为 100% 一致。
 */
class ScriptFileSystem(
    private val scriptDir: File?,
    maxReadBytes: Long = DEFAULT_MAX_READ_BYTES,
    maxWriteBytes: Long = DEFAULT_MAX_WRITE_BYTES,
    maxZipEntries: Int = DEFAULT_MAX_ZIP_ENTRIES,
    maxUnzipBytes: Long = DEFAULT_MAX_UNZIP_BYTES,
) {
    private val effectiveMaxReadBytes: Long = maxReadBytes.coerceAtLeast(1L)
    private val effectiveMaxWriteBytes: Long = maxWriteBytes.coerceAtLeast(1L)
    private val effectiveMaxZipEntries: Int = maxZipEntries.coerceAtLeast(1)
    private val effectiveMaxUnzipBytes: Long = maxUnzipBytes.coerceAtLeast(1L)

    fun dispatch(
        action: String,
        path: String?,
        arg1: String? = null,
        arg2: String? = null,
        cancellationToken: ScriptCancellationToken? = null,
    ): ByteArray {
        val resp = when (action) {
            "read_text" -> handleReadText(path)
            "write_text" -> handleWriteText(path, arg1.orEmpty(), append = arg2.equals("append", ignoreCase = true) || arg2.equals("true", ignoreCase = true))
            "append_text" -> handleWriteText(path, arg1.orEmpty(), append = true)
            "read_bytes" -> handleReadBytes(path)
            "write_bytes" -> handleWriteBytes(path, arg1.orEmpty())
            "exists" -> handleExists(path)
            "stat" -> handleStat(path)
            "list" -> handleList(path)
            "mkdir" -> handleMkdir(path)
            "delete", "remove" -> handleDelete(path, recursive = arg1.equals("true", ignoreCase = true) || arg1.equals("recursive", ignoreCase = true))
            "rename", "move" -> handleRename(path, arg1)
            "copy" -> handleCopy(path, arg1)
            "hash" -> handleHash(path, arg1)
            "unzip" -> handleUnzip(path, arg1, cancellationToken)
            "zip" -> handleZip(path, arg1, cancellationToken)
            else -> errorJson("unknown fs action: $action")
        }
        return resp.toByteArray(Charsets.UTF_8)
    }

    /** 清理脚本沙盒目录内因中断残留的 `.*.tmp` 临时文件（仅限沙盒规范边界内）。 */
    fun cleanupOrphanTemps(): Int {
        val root = scriptDir ?: return 0
        if (!root.isDirectory) return 0
        val rootCanonical = runCatching { root.canonicalFile }.getOrNull() ?: return 0
        val rootPrefix = canonicalPrefix(rootCanonical)
        var removed = 0
        runCatching {
            rootCanonical.walkTopDown().forEach { f ->
                if (f.isFile && f.name.startsWith(".") && f.name.endsWith(".tmp")) {
                    val c = runCatching { f.canonicalPath }.getOrNull()
                    if (c != null && c.startsWith(rootPrefix) && f.delete()) {
                        removed++
                    }
                }
            }
        }.onFailure { t ->
            Timber.w(t, "ScriptFileSystem cleanupOrphanTemps failed under %s", rootCanonical.path)
        }
        return removed
    }

    private fun canonicalPrefix(dir: File): String =
        if (dir.path.endsWith(File.separator)) dir.path else dir.path + File.separator

    private fun resolveInsideSandbox(relativePath: String?, allowRoot: Boolean = false): Result<File> {
        val root = scriptDir
            ?: return Result.failure(IllegalStateException("script sandbox directory unavailable"))
        val raw = relativePath?.trim().orEmpty()
        if (raw.indexOf('\u0000') >= 0) {
            return Result.failure(SecurityException("invalid path: contains null byte"))
        }
        if (raw.startsWith("/") || raw.startsWith("\\") || (raw.length >= 2 && raw[1] == ':')) {
            return Result.failure(SecurityException("absolute path blocked outside sandbox: $raw"))
        }
        if (raw.isEmpty() || raw == ".") {
            return if (allowRoot) {
                Result.success(root)
            } else {
                Result.failure(IllegalArgumentException("relative file path required"))
            }
        }
        val normalized = raw.replace('\\', '/')
        return runCatching {
            val rootCanonical = root.canonicalFile
            val rootPrefix = canonicalPrefix(rootCanonical)
            val target = File(rootCanonical, normalized)
            val targetCanonical = target.canonicalFile
            if (targetCanonical.path != rootCanonical.path && !targetCanonical.path.startsWith(rootPrefix)) {
                throw SecurityException("path traversal blocked: $raw")
            }
            if (!allowRoot && targetCanonical.path == rootCanonical.path) {
                throw SecurityException("operation not allowed on sandbox root")
            }
            targetCanonical
        }
    }

    private fun isInsideRoot(file: File, rootPrefix: String): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        return canonical.startsWith(rootPrefix)
    }

    private fun handleReadText(path: String?): String {
        val file = resolveInsideSandbox(path).getOrElse { return errorJson(it.message ?: "invalid path") }
        if (!file.exists() || !file.isFile) return errorJson("file not found: ${path.orEmpty()}")
        val len = file.length()
        if (len > effectiveMaxReadBytes) return errorJson("file exceeds max read size ($effectiveMaxReadBytes bytes)")
        return runCatching {
            val content = file.readText(Charsets.UTF_8)
            """{"ok":true,"content":${escapeJson(content)},"size":$len}"""
        }.getOrElse {
            Timber.w(it, "ScriptFileSystem read_text failed: %s", path)
            errorJson(it.message ?: "read_text failed")
        }
    }

    private fun handleWriteText(path: String?, content: String, append: Boolean): String {
        val file = resolveInsideSandbox(path).getOrElse { return errorJson(it.message ?: "invalid path") }
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size.toLong() > effectiveMaxWriteBytes) {
            return errorJson("content exceeds max write size ($effectiveMaxWriteBytes bytes)")
        }
        if (append && file.isFile) {
            val existingLen = file.length()
            if (existingLen > effectiveMaxWriteBytes - bytes.size.toLong()) {
                return errorJson("appended file exceeds max write size ($effectiveMaxWriteBytes bytes)")
            }
        }
        return writeBytesInternal(file, bytes, append)
    }

    private fun handleReadBytes(path: String?): String {
        val file = resolveInsideSandbox(path).getOrElse { return errorJson(it.message ?: "invalid path") }
        if (!file.exists() || !file.isFile) return errorJson("file not found: ${path.orEmpty()}")
        val len = file.length()
        if (len > effectiveMaxReadBytes) return errorJson("file exceeds max read size ($effectiveMaxReadBytes bytes)")
        return runCatching {
            val bytes = file.readBytes()
            val encoded = encodeBase64(bytes)
            """{"ok":true,"base64":${escapeJson(encoded)},"size":${bytes.size}}"""
        }.getOrElse {
            Timber.w(it, "ScriptFileSystem read_bytes failed: %s", path)
            errorJson(it.message ?: "read_bytes failed")
        }
    }

    private fun handleWriteBytes(path: String?, base64Content: String): String {
        val file = resolveInsideSandbox(path).getOrElse { return errorJson(it.message ?: "invalid path") }
        val bytes = decodeBase64(base64Content)
            ?: return errorJson("invalid base64 payload")
        if (bytes.size.toLong() > effectiveMaxWriteBytes) {
            return errorJson("content exceeds max write size ($effectiveMaxWriteBytes bytes)")
        }
        return writeBytesInternal(file, bytes, append = false)
    }

    private fun writeBytesInternal(file: File, bytes: ByteArray, append: Boolean): String = runCatching {
        file.parentFile?.mkdirs()
        if (append) {
            FileOutputStream(file, true).use { it.write(bytes) }
        } else {
            val tmp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
            try {
                FileOutputStream(tmp).use { it.write(bytes) }
                if (!tmp.renameTo(file)) {
                    // 某些文件系统不支持跨目标覆盖 renameTo，降级为直接写入
                    FileOutputStream(file, false).use { it.write(bytes) }
                    tmp.delete()
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
        """{"ok":true,"size":${file.length()},"written":${bytes.size}}"""
    }.getOrElse {
        Timber.w(it, "ScriptFileSystem write failed: %s", file.name)
        errorJson(it.message ?: "write failed")
    }

    private fun handleExists(path: String?): String {
        val file = resolveInsideSandbox(path, allowRoot = true).getOrElse { return errorJson(it.message ?: "invalid path") }
        return """{"ok":true,"exists":${file.exists()},"is_file":${file.isFile},"is_dir":${file.isDirectory}}"""
    }

    private fun handleStat(path: String?): String {
        val file = resolveInsideSandbox(path, allowRoot = true).getOrElse { return errorJson(it.message ?: "invalid path") }
        if (!file.exists()) {
            return """{"ok":true,"exists":false,"is_file":false,"is_dir":false,"size":0,"modified_ms":0}"""
        }
        return """{"ok":true,"exists":true,"is_file":${file.isFile},"is_dir":${file.isDirectory},"size":${file.length()},"modified_ms":${file.lastModified()}}"""
    }

    private fun handleList(path: String?): String {
        val dir = resolveInsideSandbox(path, allowRoot = true).getOrElse { return errorJson(it.message ?: "invalid path") }
        if (!dir.exists() || !dir.isDirectory) return errorJson("directory not found: ${path.orEmpty()}")
        val rootCanonical = scriptDir!!.canonicalFile
        val rootPath = rootCanonical.path
        val rootPrefix = canonicalPrefix(rootCanonical)
        val entries = dir.listFiles().orEmpty()
            .filter { f ->
                !(f.isFile && f.name.startsWith(".") && f.name.endsWith(".tmp")) &&
                    isInsideRoot(f, rootPrefix)
            }
            .sortedBy { it.name.lowercase(Locale.US) }
        val sb = StringBuilder("""{"ok":true,"entries":[""")
        entries.forEachIndexed { idx, f ->
            if (idx > 0) sb.append(',')
            val rel = f.canonicalFile.path.removePrefix(rootPath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
            sb.append("""{"name":${escapeJson(f.name)},"path":${escapeJson(rel)},"is_dir":${f.isDirectory},"size":${if (f.isFile) f.length() else 0L},"modified_ms":${f.lastModified()}}""")
        }
        sb.append("""],"count":${entries.size}}""")
        return sb.toString()
    }

    private fun handleMkdir(path: String?): String {
        val dir = resolveInsideSandbox(path).getOrElse { return errorJson(it.message ?: "invalid path") }
        val ok = dir.exists() && dir.isDirectory || dir.mkdirs()
        return if (ok) """{"ok":true}""" else errorJson("failed to create directory")
    }

    private fun handleDelete(path: String?, recursive: Boolean): String {
        val target = resolveInsideSandbox(path, allowRoot = false).getOrElse { return errorJson(it.message ?: "invalid path") }
        if (!target.exists()) return """{"ok":true,"deleted":false}"""
        val deleted = if (target.isDirectory) {
            if (recursive) target.deleteRecursively() else target.delete()
        } else {
            target.delete()
        }
        return if (deleted) {
            """{"ok":true,"deleted":true}"""
        } else {
            errorJson("failed to delete (directory may not be empty; pass recursive=true)")
        }
    }

    private fun handleRename(srcPath: String?, dstPath: String?): String {
        val src = resolveInsideSandbox(srcPath).getOrElse { return errorJson(it.message ?: "invalid src path") }
        val dst = resolveInsideSandbox(dstPath).getOrElse { return errorJson(it.message ?: "invalid dst path") }
        if (!src.exists()) return errorJson("source not found: ${srcPath.orEmpty()}")
        if (src.canonicalPath == dst.canonicalPath) {
            return """{"ok":true}"""
        }
        if (src.isDirectory && dst.canonicalPath.startsWith(canonicalPrefix(src.canonicalFile))) {
            return errorJson("cannot move directory into itself")
        }
        dst.parentFile?.mkdirs()
        var backup: File? = null
        if (dst.exists() && dst.isFile) {
            val bak = File(dst.parentFile, ".${dst.name}.${System.nanoTime()}.bak.tmp")
            if (dst.renameTo(bak)) {
                backup = bak
            } else {
                return errorJson("rename failed: cannot backup existing destination")
            }
        }
        val ok = src.renameTo(dst)
        return if (ok) {
            if (backup != null && backup.exists()) {
                runCatching { backup.delete() }
            }
            """{"ok":true}"""
        } else {
            if (backup != null && backup.exists() && !dst.exists()) {
                runCatching { backup.renameTo(dst) }
                    .onFailure { Timber.w(it, "ScriptFileSystem failed to restore backup after rename failure") }
            }
            errorJson("rename failed")
        }
    }

    private fun handleCopy(srcPath: String?, dstPath: String?): String {
        val src = resolveInsideSandbox(srcPath).getOrElse { return errorJson(it.message ?: "invalid src path") }
        val dst = resolveInsideSandbox(dstPath).getOrElse { return errorJson(it.message ?: "invalid dst path") }
        if (!src.exists() || !src.isFile) return errorJson("source file not found: ${srcPath.orEmpty()}")
        if (src.length() > effectiveMaxWriteBytes) return errorJson("source exceeds max copy size ($effectiveMaxWriteBytes bytes)")
        if (src.canonicalPath == dst.canonicalPath) {
            return """{"ok":true,"size":${src.length()}}"""
        }
        return runCatching {
            dst.parentFile?.mkdirs()
            val tmp = File(dst.parentFile, ".${dst.name}.${System.nanoTime()}.tmp")
            try {
                src.copyTo(tmp, overwrite = true)
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            """{"ok":true,"size":${dst.length()}}"""
        }.getOrElse {
            Timber.w(it, "ScriptFileSystem copy failed: %s -> %s", srcPath, dstPath)
            errorJson(it.message ?: "copy failed")
        }
    }

    private fun handleHash(path: String?, algoArg: String?): String {
        val file = resolveInsideSandbox(path).getOrElse { return errorJson(it.message ?: "invalid path") }
        if (!file.exists() || !file.isFile) return errorJson("file not found: ${path.orEmpty()}")
        val algoName = when (algoArg?.trim()?.lowercase(Locale.US)) {
            "md5" -> "MD5"
            "sha1", "sha-1" -> "SHA-1"
            "sha512", "sha-512" -> "SHA-512"
            "", "sha256", "sha-256" -> "SHA-256"
            else -> return errorJson("unsupported hash algorithm: ${algoArg.orEmpty()}")
        }
        return runCatching {
            val md = MessageDigest.getInstance(algoName)
            val buf = ByteArray(8192)
            FileInputStream(file).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val hex = md.digest().joinToString("") { "%02x".format(Locale.US, it) }
            """{"ok":true,"algorithm":${escapeJson(algoName.lowercase(Locale.US))},"hash":${escapeJson(hex)},"size":${file.length()}}"""
        }.getOrElse {
            Timber.w(it, "ScriptFileSystem hash failed: %s", path)
            errorJson(it.message ?: "hash failed")
        }
    }

    private fun handleUnzip(
        zipPath: String?,
        destDirArg: String?,
        cancellationToken: ScriptCancellationToken?,
    ): String {
        val zipFile = resolveInsideSandbox(zipPath).getOrElse { return errorJson(it.message ?: "invalid zip path") }
        if (!zipFile.exists() || !zipFile.isFile) return errorJson("zip file not found: ${zipPath.orEmpty()}")
        val destDir = resolveInsideSandbox(destDirArg, allowRoot = true)
            .getOrElse { return errorJson(it.message ?: "invalid dest directory") }
        destDir.mkdirs()
        val destCanonical = destDir.canonicalFile
        val destPrefix = canonicalPrefix(destCanonical)

        var entryCount = 0
        var totalBytes = 0L
        val extractedFiles = mutableListOf<String>()
        val rootPath = scriptDir!!.canonicalFile.path

        return runCatching {
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                val buf = ByteArray(8192)
                while (true) {
                    if (cancellationToken?.isCancelled == true) {
                        return """{"ok":false,"error":"script stopped","cancelled":true}"""
                    }
                    val entry = zis.nextEntry ?: break
                    try {
                        entryCount++
                        if (entryCount > effectiveMaxZipEntries) {
                            return errorJson("zip exceeds max entry limit ($effectiveMaxZipEntries)")
                        }
                        val entryName = entry.name.replace('\\', '/')
                        if (entryName.indexOf('\u0000') >= 0 || entryName.startsWith("/")) {
                            return errorJson("zip slip blocked: $entryName")
                        }
                        val outFile = File(destCanonical, entryName).canonicalFile
                        if (outFile.path != destCanonical.path && !outFile.path.startsWith(destPrefix)) {
                            return errorJson("zip slip blocked: $entryName")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            var completedEntry = false
                            try {
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        if (cancellationToken?.isCancelled == true) {
                                            return """{"ok":false,"error":"script stopped","cancelled":true}"""
                                        }
                                        val n = zis.read(buf)
                                        if (n <= 0) break
                                        totalBytes += n
                                        if (totalBytes > effectiveMaxUnzipBytes) {
                                            return errorJson("unzip exceeds max total size ($effectiveMaxUnzipBytes bytes)")
                                        }
                                        fos.write(buf, 0, n)
                                    }
                                }
                                completedEntry = true
                            } finally {
                                if (!completedEntry && outFile.exists()) {
                                    runCatching { outFile.delete() }
                                }
                            }
                            val rel = outFile.path.removePrefix(rootPath).trimStart(File.separatorChar).replace(File.separatorChar, '/')
                            extractedFiles += rel
                        }
                    } finally {
                        runCatching { zis.closeEntry() }
                    }
                }
            }
            val filesJson = extractedFiles.joinToString(",") { escapeJson(it) }
            """{"ok":true,"count":${extractedFiles.size},"bytes":$totalBytes,"files":[$filesJson]}"""
        }.getOrElse {
            Timber.w(it, "ScriptFileSystem unzip failed: %s", zipPath)
            errorJson(it.message ?: "unzip failed")
        }
    }

    private fun handleZip(
        srcPath: String?,
        zipPath: String?,
        cancellationToken: ScriptCancellationToken?,
    ): String {
        val src = resolveInsideSandbox(srcPath).getOrElse { return errorJson(it.message ?: "invalid src path") }
        val dst = resolveInsideSandbox(zipPath).getOrElse { return errorJson(it.message ?: "invalid zip path") }
        if (!src.exists()) return errorJson("source not found: ${srcPath.orEmpty()}")
        dst.parentFile?.mkdirs()

        val rootPrefix = canonicalPrefix(scriptDir!!.canonicalFile)
        var fileCount = 0
        var totalBytes = 0L
        return runCatching {
            val tmp = File(dst.parentFile, ".${dst.name}.${System.nanoTime()}.tmp")
            try {
                ZipOutputStream(FileOutputStream(tmp)).use { zos ->
                    fun addRec(file: File, baseName: String) {
                        if (cancellationToken?.isCancelled == true) throw InterruptedException("cancelled")
                        if (!isInsideRoot(file, rootPrefix)) return
                        if (file.canonicalPath == dst.canonicalPath || file.canonicalPath == tmp.canonicalPath) return
                        if (file.isFile && file.name.startsWith(".") && file.name.endsWith(".tmp")) return
                        if (file.isDirectory) {
                            val children = file.listFiles().orEmpty().sortedBy { it.name }
                            if (children.isEmpty()) {
                                zos.putNextEntry(ZipEntry("$baseName/"))
                                zos.closeEntry()
                            } else {
                                children.forEach { child ->
                                    addRec(child, "$baseName/${child.name}")
                                }
                            }
                        } else {
                            fileCount++
                            if (fileCount > effectiveMaxZipEntries) {
                                throw IllegalStateException("zip exceeds max entry limit ($effectiveMaxZipEntries)")
                            }
                            zos.putNextEntry(ZipEntry(baseName))
                            try {
                                val buf = ByteArray(8192)
                                FileInputStream(file).use { fis ->
                                    while (true) {
                                        if (cancellationToken?.isCancelled == true) throw InterruptedException("cancelled")
                                        val n = fis.read(buf)
                                        if (n <= 0) break
                                        totalBytes += n
                                        if (totalBytes > effectiveMaxUnzipBytes) {
                                            throw IllegalStateException("zip exceeds max total size ($effectiveMaxUnzipBytes bytes)")
                                        }
                                        zos.write(buf, 0, n)
                                    }
                                }
                            } finally {
                                runCatching { zos.closeEntry() }
                            }
                        }
                    }
                    addRec(src, src.name)
                }
                if (!tmp.renameTo(dst)) {
                    tmp.copyTo(dst, overwrite = true)
                    tmp.delete()
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            """{"ok":true,"count":$fileCount,"size":${dst.length()}}"""
        }.getOrElse { err ->
            if (err is InterruptedException || cancellationToken?.isCancelled == true) {
                """{"ok":false,"error":"script stopped","cancelled":true}"""
            } else {
                Timber.w(err, "ScriptFileSystem zip failed: %s -> %s", srcPath, zipPath)
                errorJson(err.message ?: "zip failed")
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_READ_BYTES = 8L * 1024 * 1024
        const val DEFAULT_MAX_WRITE_BYTES = 16L * 1024 * 1024
        const val DEFAULT_MAX_ZIP_ENTRIES = 1000
        const val DEFAULT_MAX_UNZIP_BYTES = 64L * 1024 * 1024

        private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

        fun encodeBase64(data: ByteArray): String {
            if (data.isEmpty()) return ""
            val sb = StringBuilder(((data.size + 2) / 3) * 4)
            var i = 0
            while (i < data.size) {
                val b0 = data[i].toInt() and 0xFF
                val hasB1 = i + 1 < data.size
                val hasB2 = i + 2 < data.size
                val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
                val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0

                sb.append(B64_ALPHABET[(b0 ushr 2) and 0x3F])
                sb.append(B64_ALPHABET[((b0 shl 4) or (b1 ushr 4)) and 0x3F])
                sb.append(if (hasB1) B64_ALPHABET[((b1 shl 2) or (b2 ushr 6)) and 0x3F] else '=')
                sb.append(if (hasB2) B64_ALPHABET[b2 and 0x3F] else '=')
                i += 3
            }
            return sb.toString()
        }

        fun decodeBase64(raw: String): ByteArray? {
            val cleaned = buildString(raw.length) {
                for (c in raw) {
                    if (!c.isWhitespace()) append(c)
                }
            }
            if (cleaned.isEmpty()) return ByteArray(0)
            if (cleaned.length % 4 != 0) return null
            val out = ByteArrayOutputStream((cleaned.length / 4) * 3)
            var i = 0
            while (i < cleaned.length) {
                val c0 = b64Val(cleaned[i])
                val c1 = b64Val(cleaned[i + 1])
                val ch2 = cleaned[i + 2]
                val ch3 = cleaned[i + 3]
                if (c0 < 0 || c1 < 0) return null
                val c2 = if (ch2 == '=') -2 else b64Val(ch2)
                val c3 = if (ch3 == '=') -2 else b64Val(ch3)
                if (c2 == -1 || c3 == -1) return null
                if (c2 == -2 && c3 != -2) return null
                val hasPadding = (c2 == -2 || c3 == -2)
                if (hasPadding && i + 4 < cleaned.length) return null

                out.write(((c0 shl 2) or (c1 ushr 4)) and 0xFF)
                if (c2 >= 0) {
                    out.write(((c1 shl 4) or (c2 ushr 2)) and 0xFF)
                    if (c3 >= 0) {
                        out.write(((c2 shl 6) or c3) and 0xFF)
                    }
                }
                i += 4
            }
            return out.toByteArray()
        }

        private fun b64Val(c: Char): Int = when (c) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '+' -> 62
            '/' -> 63
            else -> -1
        }

        private fun errorJson(msg: String): String = """{"ok":false,"error":${escapeJson(msg)}}"""

        private fun escapeJson(value: String): String = ScriptKvStore.escapeJsonString(value)
    }
}
