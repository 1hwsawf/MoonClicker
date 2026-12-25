package com.xaxaxax.moonclicker.backend

import timber.log.Timber
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * 常驻交互式 Shell 会话（默认 `su`，单元测试可注入 `/bin/sh`）：
 * 复用单个持久进程并通过唯一哨兵帧标记提取每条命令的完整输出与真实退出码，
 * 消除每次 `input tap` / `input swipe` / `keyevent` 重复 fork `su -c` 带来的 50~150ms 开销。
 * 命令超时或管道异常时自动强杀并重建会话，防止管道污染或永久卡死；
 * 输出受 [maxOutputChars] 上限保护以防止刷屏命令导致 OOM，同时完整排空管道直至哨兵帧。
 */
class PersistentShellSession(
    private val shellCommand: List<String> = listOf("su"),
    private val readerExecutor: ExecutorService = defaultReaderExecutor,
    private val maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
) : Closeable {

    private val execLock = Any()
    private val seq = AtomicLong(0L)
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null

    /** 返回当前底层常驻进程是否存活。 */
    fun isAlive(): Boolean = synchronized(execLock) {
        process?.isAlive == true
    }

    /**
     * 在常驻 Shell 中同步执行一条命令，返回 `(exitCode, stdoutAndStderr)`。
     * 超时返回 `(-1, "timeout")` 并自动销毁重建会话。
     */
    fun exec(command: String, timeoutMs: Long = 5_000L): Pair<Int, String> {
        if (command.indexOf('\u0000') >= 0) {
            return -1 to "invalid command (contains NUL)"
        }
        val outputCap = maxOutputChars.coerceAtLeast(64)
        synchronized(execLock) {
            if (!ensureStartedLocked()) {
                return -1 to "shell start failed"
            }
            val w = writer ?: return -1 to "shell writer unavailable"
            val r = reader ?: return -1 to "shell reader unavailable"

            val marker = "__MC_EOF_${seq.incrementAndGet()}_${UUID.randomUUID().toString().replace("-", "")}__"
            val markerPrefix = "$marker:"

            return try {
                // 使用独立行包裹命令，避免命令末尾未换行或含注释干扰哨兵输出
                w.write(command)
                w.newLine()
                w.write("__mc_rc=\$?; printf '%s%d\\n' '$markerPrefix' \"\$__mc_rc\"")
                w.newLine()
                w.flush()

                val future = try {
                    readerExecutor.submit<Pair<Int, String>> {
                        val out = StringBuilder()
                        var truncated = false
                        var exitCode = -1
                        while (true) {
                            val line = r.readLine() ?: break
                            val idx = line.indexOf(markerPrefix)
                            if (idx >= 0) {
                                if (idx > 0 && !truncated) {
                                    appendBounded(out, line.substring(0, idx), outputCap)
                                }
                                exitCode = line.substring(idx + markerPrefix.length).trim().toIntOrNull() ?: -1
                                return@submit exitCode to out.toString()
                            }
                            if (!truncated) {
                                truncated = !appendBounded(out, line, outputCap)
                            }
                        }
                        -1 to out.toString()
                    }
                } catch (e: RejectedExecutionException) {
                    Timber.w(e, "PersistentShellSession reader executor saturated")
                    destroyProcessLocked()
                    return -1 to "shell reader busy"
                }

                try {
                    val result = future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                    if (result.first == -1 && process?.isAlive != true) {
                        destroyProcessLocked()
                    }
                    result
                } catch (_: TimeoutException) {
                    future.cancel(true)
                    destroyProcessLocked()
                    -1 to "timeout"
                } catch (_: InterruptedException) {
                    future.cancel(true)
                    destroyProcessLocked()
                    Thread.currentThread().interrupt()
                    -1 to "interrupted"
                } catch (t: Throwable) {
                    Timber.w(t, "PersistentShellSession read failed")
                    future.cancel(true)
                    destroyProcessLocked()
                    -1 to (t.message ?: "shell read failed")
                }
            } catch (t: Throwable) {
                Timber.w(t, "PersistentShellSession write failed")
                destroyProcessLocked()
                -1 to (t.message ?: "shell write failed")
            }
        }
    }

    override fun close() {
        synchronized(execLock) {
            runCatching {
                writer?.apply {
                    write("exit\n")
                    flush()
                }
            }.onFailure { Timber.w(it, "PersistentShellSession graceful exit write failed") }
            destroyProcessLocked()
        }
    }

    private fun appendBounded(out: StringBuilder, line: String, cap: Int): Boolean {
        val sepLen = if (out.isNotEmpty()) 1 else 0
        val remaining = cap - out.length - sepLen
        if (remaining <= 0) {
            out.append(TRUNCATED_SUFFIX)
            return false
        }
        if (sepLen > 0) out.append('\n')
        if (line.length <= remaining) {
            out.append(line)
            return true
        }
        out.append(line, 0, remaining)
        out.append(TRUNCATED_SUFFIX)
        return false
    }

    private fun ensureStartedLocked(): Boolean {
        if (process?.isAlive == true && writer != null && reader != null) {
            return true
        }
        destroyProcessLocked()
        return runCatching {
            val proc = ProcessBuilder(shellCommand)
                .redirectErrorStream(true)
                .start()
            process = proc
            writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
            reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            true
        }.getOrElse {
            Timber.w(it, "PersistentShellSession failed to start: %s", shellCommand.firstOrNull())
            destroyProcessLocked()
            false
        }
    }

    private fun destroyProcessLocked() {
        runCatching { writer?.close() }
            .onFailure { Timber.w(it, "PersistentShellSession close writer failed") }
        runCatching { reader?.close() }
            .onFailure { Timber.w(it, "PersistentShellSession close reader failed") }
        runCatching {
            process?.let { proc ->
                if (proc.isAlive) {
                    proc.destroyForcibly()
                    runCatching { proc.waitFor(200L, TimeUnit.MILLISECONDS) }
                }
            }
        }.onFailure { Timber.w(it, "PersistentShellSession destroy process failed") }
        writer = null
        reader = null
        process = null
    }

    companion object {
        const val DEFAULT_MAX_OUTPUT_CHARS = 1024 * 1024
        private const val TRUNCATED_SUFFIX = "\n...[output truncated]"
        private const val MAX_READER_THREADS = 16

        private val defaultReaderExecutor: ExecutorService = ThreadPoolExecutor(
            0,
            MAX_READER_THREADS,
            60L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
        ) { r ->
            Thread(r, "PersistentShellReader").apply { isDaemon = true }
        }
    }
}
