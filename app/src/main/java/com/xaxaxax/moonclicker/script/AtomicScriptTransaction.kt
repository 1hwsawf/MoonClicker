package com.xaxaxax.moonclicker.script

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/**
 * 远程脚本下载包的断点完整性与内容校验工具。
 */
object DownloadPayloadVerifier {

    private val json = Json { ignoreUnknownKeys = true }

    const val DEFAULT_MAX_PAYLOAD_BYTES: Long = 64L * 1024L * 1024L
    const val MAX_MAIN_LUA_BYTES: Long = 16L * 1024L * 1024L
    const val MAX_META_JSON_BYTES: Long = 1L * 1024L * 1024L

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 校验下载负载的非空性、预期字节长度与可选 SHA-256 摘要，防止半包/截断/损坏包落盘。
     */
    fun verifyPayload(
        bytes: ByteArray,
        expectedSizeBytes: Long? = null,
        expectedSha256: String? = null,
        label: String = "payload",
        maxPayloadBytes: Long = DEFAULT_MAX_PAYLOAD_BYTES,
    ) {
        if (bytes.isEmpty()) {
            throw IOException("$label 校验失败: 内容为空")
        }
        if (maxPayloadBytes > 0L && bytes.size.toLong() > maxPayloadBytes) {
            throw IOException("$label 校验失败: 体积 ${bytes.size} 字节超过安全上限 ($maxPayloadBytes 字节)")
        }
        if (expectedSizeBytes != null && expectedSizeBytes >= 0L && bytes.size.toLong() != expectedSizeBytes) {
            throw IOException("$label 断点校验失败: 预期 $expectedSizeBytes 字节，实际 ${bytes.size} 字节")
        }
        val rawSha = expectedSha256?.trim()?.takeIf { it.isNotEmpty() }
        if (rawSha != null) {
            val cleanSha = if (rawSha.startsWith("sha256:", ignoreCase = true)) {
                rawSha.substring("sha256:".length).trim().lowercase()
            } else {
                rawSha.lowercase()
            }
            if (cleanSha.isEmpty()) {
                throw IOException("$label 摘要校验失败: SHA-256 声明为空")
            }
            val actual = sha256Hex(bytes)
            if (actual != cleanSha) {
                throw IOException("$label 摘要校验失败: 预期 SHA-256=$cleanSha，实际 $actual")
            }
        }
    }

    /**
     * 校验单个 `.lua` 脚本源码负载，拦截空文件、二进制 NUL 损坏或 CDN 返回的 HTML 错误页。
     */
    fun verifyLuaPayload(bytes: ByteArray, label: String = Script.MAIN_FILE) {
        if (bytes.isEmpty()) {
            throw IOException("$label 校验失败: 脚本内容为空")
        }
        if (bytes.size.toLong() > MAX_MAIN_LUA_BYTES) {
            throw IOException("$label 校验失败: 脚本体积超过安全上限 ($MAX_MAIN_LUA_BYTES 字节)")
        }
        if (bytes.any { it == 0.toByte() }) {
            throw IOException("$label 校验失败: 检测到二进制损坏字节 (NUL)")
        }
        val text = bytes.toString(Charsets.UTF_8)
        val trimmed = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.isEmpty()) {
            throw IOException("$label 校验失败: 脚本内容仅包含空白字符")
        }
        val lowerPrefix = trimmed.take(64).lowercase()
        if (lowerPrefix.startsWith("<!doctype html") ||
            lowerPrefix.startsWith("<html") ||
            lowerPrefix.startsWith("<head>") ||
            lowerPrefix.startsWith("<body>")
        ) {
            throw IOException("$label 校验失败: 远程返回了 HTML 页面而非 Lua 脚本")
        }
    }

    /**
     * 校验暂存脚本目录的基本完整性：`main.lua` 合法存在，且若包含 `script.json` 则可正常解析。
     */
    fun verifyStagingScriptDir(stagingDir: File) {
        val mainFile = File(stagingDir, Script.MAIN_FILE)
        if (!mainFile.isFile) {
            throw IOException("暂存包缺少 ${Script.MAIN_FILE}")
        }
        if (mainFile.length() > MAX_MAIN_LUA_BYTES) {
            throw IOException("${Script.MAIN_FILE} 体积 ${mainFile.length()} 字节超过安全上限 ($MAX_MAIN_LUA_BYTES 字节)")
        }
        verifyLuaPayload(mainFile.readBytes(), Script.MAIN_FILE)

        val metaFile = File(stagingDir, Script.META_FILE)
        if (metaFile.isFile) {
            if (metaFile.length() > MAX_META_JSON_BYTES) {
                throw IOException("${Script.META_FILE} 体积 ${metaFile.length()} 字节超过安全上限 ($MAX_META_JSON_BYTES 字节)")
            }
            val metaText = metaFile.readText(Charsets.UTF_8)
            if (metaText.isNotBlank()) {
                runCatching { json.parseToJsonElement(metaText) }.onFailure {
                    throw IOException("${Script.META_FILE} JSON 损坏: ${it.message}", it)
                }
            }
        }
    }
}

@Serializable
data class ScriptSwapJournal(
    val targetDirName: String,
    val backupDirName: String,
    val stagingDirName: String,
    val createdAtMs: Long,
)

data class AtomicCommitResult(
    val dir: File,
    val hadPreviousVersion: Boolean,
)

data class TransactionRecoveryRecord(
    val targetDirName: String,
    val restored: Boolean,
    val detail: String,
)

class ScriptUpdateRolledBackException(
    val scriptId: String,
    val rolledBack: Boolean,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/**
 * 面向脚本目录的原子事务替换与崩溃恢复器：
 * 1. 先校验暂存目录完整性，损坏包直接丢弃且不触碰现有脚本；
 * 2. 覆盖既有脚本前先备份至 `.sub-backup-*` 并落盘事务日志 `.sub-tx-*.json`；
 * 3. 切换阶段若发生任意异常，自动删除残缺目标并原子回滚至备份版本；
 * 4. 进程强杀重启后调用 [recoverInterruptedTransactions]，可依据事务日志自动恢复中断的脚本目录并清理残余目录。
 */
object AtomicScriptTransaction {

    const val STAGING_PREFIX = ".sub-"
    const val BACKUP_PREFIX = ".sub-backup-"
    const val JOURNAL_PREFIX = ".sub-tx-"
    const val JOURNAL_SUFFIX = ".json"
    const val MCBACKUP_IMPORT_PREFIX = ".mcbackup-import-"
    private const val MAX_JOURNAL_BYTES = 256L * 1024L

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun isInternalDirName(name: String): Boolean =
        name.startsWith(STAGING_PREFIX) ||
            name.startsWith(BACKUP_PREFIX) ||
            name.startsWith(JOURNAL_PREFIX) ||
            name.startsWith(".import-") ||
            name.startsWith(MCBACKUP_IMPORT_PREFIX)

    fun commitStagingDir(
        root: File,
        targetDirName: String,
        stagingDir: File,
        overwrite: Boolean,
        beforeCommitHook: (() -> Unit)? = null,
    ): AtomicCommitResult {
        val targetDir = SafePath.resolve(root, targetDirName)
            ?: run {
                stagingDir.deleteRecursively()
                throw IOException("非法脚本目录名: $targetDirName")
            }

        try {
            DownloadPayloadVerifier.verifyStagingScriptDir(stagingDir)
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }

        val hadPrevious = targetDir.exists()
        if (hadPrevious && !overwrite) {
            stagingDir.deleteRecursively()
            throw IllegalStateException("脚本 $targetDirName 已存在")
        }

        val txId = UUID.randomUUID().toString()
        val backupDir = File(root, "$BACKUP_PREFIX$targetDirName-$txId")
        val journalFile = File(root, "$JOURNAL_PREFIX$txId$JOURNAL_SUFFIX")

        var backupCreated = false
        try {
            if (hadPrevious) {
                moveOrCopyDir(targetDir, backupDir)
                backupCreated = true
                writeJournalAtomic(
                    journalFile,
                    ScriptSwapJournal(
                        targetDirName = targetDirName,
                        backupDirName = backupDir.name,
                        stagingDirName = stagingDir.name,
                        createdAtMs = System.currentTimeMillis(),
                    ),
                )
            }

            beforeCommitHook?.invoke()
            moveOrCopyDir(stagingDir, targetDir)

            if (!File(targetDir, Script.MAIN_FILE).isFile) {
                throw IOException("原子提交后缺少 ${Script.MAIN_FILE}")
            }

            // 新版本已落盘且校验通过，清理备份与事务日志
            if (backupCreated) {
                backupDir.deleteRecursively()
                journalFile.delete()
            }
            stagingDir.deleteRecursively()
            return AtomicCommitResult(dir = targetDir, hadPreviousVersion = hadPrevious)
        } catch (t: Throwable) {
            // 发生异常时立即回滚至备份版本
            var rolledBack = false
            if (backupCreated && backupDir.isDirectory) {
                runCatching {
                    targetDir.deleteRecursively()
                    moveOrCopyDir(backupDir, targetDir)
                    rolledBack = File(targetDir, Script.MAIN_FILE).isFile
                }.onFailure { rbErr ->
                    Timber.w(rbErr, "Failed to rollback script %s from %s", targetDirName, backupDir.name)
                }
            }
            stagingDir.deleteRecursively()
            if (rolledBack) {
                backupDir.deleteRecursively()
                journalFile.delete()
            }
            throw ScriptUpdateRolledBackException(
                scriptId = targetDirName,
                rolledBack = rolledBack,
                message = buildString {
                    append(t.message ?: "更新提交失败")
                    if (rolledBack) append("（已自动回滚至上一可用版本）")
                },
                cause = t,
            )
        }
    }

    /**
     * 扫描并恢复上次进程异常中断遗留的事务日志与孤儿备份/暂存目录。
     */
    fun recoverInterruptedTransactions(root: File): List<TransactionRecoveryRecord> {
        if (!root.isDirectory) return emptyList()
        val records = mutableListOf<TransactionRecoveryRecord>()
        val preservedBackups = mutableSetOf<String>()

        val journalFiles = root.listFiles { f ->
            f.isFile && f.name.startsWith(JOURNAL_PREFIX) && f.name.endsWith(JOURNAL_SUFFIX)
        }.orEmpty()

        for (journalFile in journalFiles) {
            val journal = if (journalFile.length() > MAX_JOURNAL_BYTES) {
                Timber.w("Swap journal %s exceeds size cap (%d bytes)", journalFile.name, journalFile.length())
                null
            } else {
                runCatching {
                    json.decodeFromString<ScriptSwapJournal>(journalFile.readText(Charsets.UTF_8))
                }.onFailure { err ->
                    Timber.w(err, "Failed to parse swap journal %s", journalFile.name)
                }.getOrNull()
            }
            if (journal == null) {
                journalFile.delete()
                records += TransactionRecoveryRecord(
                    targetDirName = journalFile.name,
                    restored = false,
                    detail = "清理损坏的事务日志 ${journalFile.name}",
                )
                continue
            }

            val targetDir = SafePath.resolve(root, journal.targetDirName)
            val backupDir = SafePath.resolve(root, journal.backupDirName)
            val stagingDir = SafePath.resolve(root, journal.stagingDirName)

            var restored = false
            var preserveBackupOnFailure = false
            val detail = if (targetDir != null && backupDir != null && backupDir.isDirectory) {
                val targetIntact = targetDir.isDirectory && File(targetDir, Script.MAIN_FILE).isFile
                if (!targetIntact) {
                    runCatching {
                        targetDir.deleteRecursively()
                        moveOrCopyDir(backupDir, targetDir)
                        restored = File(targetDir, Script.MAIN_FILE).isFile
                    }.onFailure { err ->
                        Timber.w(err, "Failed to recover interrupted transaction for %s", journal.targetDirName)
                    }
                    if (restored) {
                        "检测到中断更新，已从备份原子恢复 ${journal.targetDirName}"
                    } else {
                        preserveBackupOnFailure = backupDir.isDirectory
                        "尝试恢复 ${journal.targetDirName} 失败（已保留备份与事务日志供重试）"
                    }
                } else {
                    "目标脚本 ${journal.targetDirName} 已完整，清理残留备份"
                }
            } else {
                "清理失效事务日志 ${journal.targetDirName}"
            }

            stagingDir?.deleteRecursively()
            if (preserveBackupOnFailure) {
                preservedBackups.add(backupDir!!.name)
            } else {
                backupDir?.deleteRecursively()
                journalFile.delete()
            }
            records += TransactionRecoveryRecord(
                targetDirName = journal.targetDirName,
                restored = restored,
                detail = detail,
            )
        }

        // 清理无事务日志的残留暂存/临时目录及 .sub-tx-*.json.tmp
        root.listFiles { f ->
            (f.isDirectory && (
                f.name.startsWith(STAGING_PREFIX) ||
                    f.name.startsWith(BACKUP_PREFIX) ||
                    f.name.startsWith(MCBACKUP_IMPORT_PREFIX)
                )) || (f.isFile && f.name.startsWith(JOURNAL_PREFIX) && f.name.endsWith("$JOURNAL_SUFFIX.tmp"))
        }.orEmpty().forEach { staleEntry ->
            if (staleEntry.name in preservedBackups) return@forEach
            val deleted = if (staleEntry.isDirectory) staleEntry.deleteRecursively() else staleEntry.delete()
            if (!deleted) {
                Timber.w("Failed to clean stale transaction entry: %s", staleEntry.name)
            }
            records += TransactionRecoveryRecord(
                targetDirName = staleEntry.name,
                restored = false,
                detail = "清理遗留临时条目 ${staleEntry.name}",
            )
        }

        return records
    }

    private fun writeJournalAtomic(journalFile: File, journal: ScriptSwapJournal) {
        ScriptStore.writeTextAtomically(journalFile, json.encodeToString(journal))
    }

    private fun moveOrCopyDir(source: File, destination: File) {
        if (destination.exists()) {
            destination.deleteRecursively()
        }
        if (source.renameTo(destination)) return
        val copied = runCatching { source.copyRecursively(destination, overwrite = true) }.getOrElse { err ->
            destination.deleteRecursively()
            throw IOException("无法复制目录 ${source.name} -> ${destination.name}: ${err.message}", err)
        }
        if (!copied) {
            destination.deleteRecursively()
            throw IOException("无法复制目录 ${source.name} -> ${destination.name}")
        }
        source.deleteRecursively()
    }
}
