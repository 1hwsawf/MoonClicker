package com.xaxaxax.moonclicker.core

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class CrashLogEntry(
    val fileName: String,
    val lastModifiedMs: Long,
    val sizeBytes: Long,
    val summary: String,
)

/**
 * 全局未捕获异常崩溃日志持久化管理器。
 *
 * 将 JVM/Kotlin 未捕获异常连同设备型号、系统版本、App 版本与线程上下文原子落盘至
 * `files/crash_logs/`，并按最新 20 份自动滚动清理，方便真机离线排错与一键复制。
 */
class CrashLogManager(
    private val crashDir: File,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    fun writeCrash(
        threadName: String,
        throwable: Throwable,
        appVersionName: String,
        appVersionCode: Int,
        deviceSummary: String = defaultDeviceSummary(),
        nowMs: Long = System.currentTimeMillis(),
    ): File? = runCatching {
        if (!crashDir.exists()) crashDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
        val readableTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(nowMs))
        val outFile = File(crashDir, "crash_${stamp}.log")
        val content = buildString {
            appendLine("=== MoonClicker Crash Report ===")
            appendLine("Time: $readableTime")
            appendLine("App: $appVersionName ($appVersionCode)")
            appendLine("Device: $deviceSummary")
            appendLine("Thread: $threadName")
            appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message.orEmpty()}")
            appendLine("--- StackTrace ---")
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            append(sw.toString())
        }
        val tmp = File(crashDir, "${outFile.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(outFile)) {
            outFile.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
        outFile.setLastModified(nowMs)
        pruneOldFiles()
        outFile
    }.getOrNull()

    fun listCrashLogs(): List<CrashLogEntry> {
        if (!crashDir.isDirectory) return emptyList()
        return crashDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?.map { file ->
                val summary = runCatching {
                    file.useLines(Charsets.UTF_8) { seq ->
                        seq.firstOrNull { it.startsWith("Exception:") }
                            ?.removePrefix("Exception:")
                            ?.trim()
                            ?.ifBlank { file.name }
                            ?: file.name
                    }
                }.getOrDefault(file.name)
                CrashLogEntry(
                    fileName = file.name,
                    lastModifiedMs = file.lastModified(),
                    sizeBytes = file.length(),
                    summary = summary,
                )
            }
            ?: emptyList()
    }

    fun readCrashLog(fileName: String): String? {
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        val target = File(crashDir, fileName)
        if (!target.isFile) return null
        val canonicalDir = runCatching { crashDir.canonicalPath }.getOrNull() ?: return null
        val canonicalFile = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!canonicalFile.startsWith(canonicalDir + File.separator)) return null
        return runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun clearAll(): Int {
        if (!crashDir.isDirectory) return 0
        var removed = 0
        crashDir.listFiles { f -> f.isFile && (f.name.endsWith(".log") || f.name.endsWith(".tmp")) }
            ?.forEach { if (it.delete()) removed++ }
        return removed
    }

    private fun pruneOldFiles() {
        val files = crashDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: return
        if (files.size > maxFiles) {
            files.drop(maxFiles).forEach { it.delete() }
        }
    }

    companion object {
        const val CRASH_DIR_NAME = "crash_logs"
        const val DEFAULT_MAX_FILES = 20

        @Volatile
        private var installed = false

        fun crashDirectory(context: Context): File {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            return File(base, CRASH_DIR_NAME)
        }

        fun forContext(context: Context): CrashLogManager = CrashLogManager(crashDirectory(context))

        fun installGlobalHandler(
            context: Context,
            appVersionName: String,
            appVersionCode: Int,
        ) {
            if (installed) return
            synchronized(this) {
                if (installed) return
                val manager = forContext(context.applicationContext)
                val previous = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                    try {
                        manager.writeCrash(
                            threadName = "${thread.name} (id=${thread.id})",
                            throwable = throwable,
                            appVersionName = appVersionName,
                            appVersionCode = appVersionCode,
                        )
                    } catch (_: Throwable) {
                        // 崩溃收尾绝不二次抛出
                    } finally {
                        previous?.uncaughtException(thread, throwable)
                    }
                }
                installed = true
            }
        }

        internal fun defaultDeviceSummary(): String {
            val abi = runCatching { Build.SUPPORTED_ABIS?.firstOrNull().orEmpty() }.getOrDefault("")
            val brand = runCatching { Build.BRAND.orEmpty() }.getOrDefault("")
            val model = runCatching { Build.MODEL.orEmpty() }.getOrDefault("")
            val release = runCatching { Build.VERSION.RELEASE.orEmpty() }.getOrDefault("")
            val sdk = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
            return "$brand $model / Android $release (API $sdk) / $abi".trim()
        }
    }
}
