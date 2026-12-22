package com.xaxaxax.moonclicker.backend

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * 常驻交互式 Shell 会话（默认 `su`，单元测试可注入 `/bin/sh`）：
 * 复用单个持久进程并通过唯一哨兵帧标记提取每条命令的完整输出与真实退出码，
 * 消除每次 `input tap` / `input swipe` / `keyevent` 重复 fork `su -c` 带来的 50~150ms 开销。
 * 命令超时或管道异常时自动强杀并重建会话，防止管道污染或永久卡死。
 */
class PersistentShellSession(
    private val shellCommand: List<String> = listOf("su"),
    private val readerExecutor: ExecutorService = defaultReaderExecutor,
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
        synchronized(execLock) {
            if (!ensureStartedLocked()) {
                return -1 to "shell start failed"
            }
            val w = writer ?: return -1 to "shell writer unavailable"
            val r = reader ?: return -1 to "shell reader unavailable"

            val marker = "__MC_EOF_${seq.incrementAndGet()}_${UUID.randomUUID().toString().replace("-", "")}__"
            val markerPrefix = "$marker:"

            return try {
                // 使用獨立行包裹命令，避免命令末尾未換行或含註釋干擾哨兵輸出
                w.write(command)
                w.newLine()
                w.write("__mc_rc=\$?; printf '%s%d\\n' '$markerPrefix' \"\$__mc_rc\"")
                w.newLine()
                w.flush()

                val future = readerExecutor.submit<Pair<Int, String>> {
                    val out = StringBuilder()
                    var exitCode = -1
                    while (true) {
                        val line = r.readLine() ?: break
                        val idx = line.indexOf(markerPrefix)
                        if (idx >= 0) {
                            if (idx > 0) {
                                if (out.isNotEmpty()) out.append('\n')
                                out.append(line, 0, idx)
                            }
                            exitCode = line.substring(idx + markerPrefix.length).trim().toIntOrNull() ?: -1
                            return@submit exitCode to out.toString()
                        }
                        if (out.isNotEmpty()) out.append('\n')
                        out.append(line)
                    }
                    -1 to out.toString()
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
                } catch (e: InterruptedException) {
                    future.cancel(true)
                    destroyProcessLocked()
                    Thread.currentThread().interrupt()
                    -1 to "interrupted"
                } catch (t: Throwable) {
                    future.cancel(true)
                    destroyProcessLocked()
                    -1 to (t.message ?: "shell read failed")
                }
            } catch (t: Throwable) {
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
            }
            destroyProcessLocked()
        }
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
            destroyProcessLocked()
            false
        }
    }

    private fun destroyProcessLocked() {
        runCatching { writer?.close() }
        runCatching { reader?.close() }
        runCatching {
            process?.let { proc ->
                if (proc.isAlive) proc.destroyForcibly()
            }
        }
        writer = null
        reader = null
        process = null
    }

    companion object {
        private val defaultReaderExecutor: ExecutorService = Executors.newCachedThreadPool { r ->
            Thread(r, "PersistentShellReader").apply { isDaemon = true }
        }
    }
}
