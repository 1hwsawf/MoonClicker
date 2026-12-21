package com.xaxaxax.moonclicker.uci

import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 原生 UCI 象棋引擎（如内置 arm64-v8a 皮卡鱼 libpikafish.so）多实例进程管理器。
 *
 * 每个 [ScriptHost] 持有独立实例，脚本结束时 [close] 自动向所有引擎发送 `quit` 并回收子进程，
 * 避免僵尸进程与内存泄漏。所有输出行通过独立守护读线程写入阻塞队列，确保超时严格可控。
 */
internal class UciEngineManager(
    private val nativeLibDir: String = "",
    private val externalFilesDir: File? = null,
) : AutoCloseable {

    private class EngineSession(
        val handle: String,
        val process: Process,
        val writer: BufferedWriter,
        val lines: LinkedBlockingQueue<String>,
        val readerThread: Thread,
        @Volatile var name: String = "UCI Engine",
        @Volatile var evalFile: String = "",
    ) {
        val lock = Any()

        fun sendLine(cmd: String) {
            writer.write(cmd)
            writer.newLine()
            writer.flush()
        }

        fun closeQuietly() {
            runCatching { sendLine("stop") }
            runCatching { sendLine("quit") }
            runCatching { writer.close() }
            runCatching {
                if (!process.waitFor(400, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                }
            }.onFailure {
                runCatching { process.destroyForcibly() }
            }
            readerThread.interrupt()
        }
    }

    private val sessions = ConcurrentHashMap<String, EngineSession>()
    private val idCounter = AtomicInteger(1)

    fun defaultPikafishFile(): File? {
        if (nativeLibDir.isBlank()) return null
        return File(nativeLibDir, "libpikafish.so")
    }

    fun defaultNnueDir(): File? = externalFilesDir?.let { File(it, "pikafish").apply { mkdirs() } }

    fun resolveNnueFile(explicitPath: String?): File? {
        val candidates = buildList {
            if (!explicitPath.isNullOrBlank()) add(File(explicitPath))
            externalFilesDir?.let { ext ->
                add(File(ext, "pikafish/pikafish.nnue"))
                add(File(ext, "pikafish.nnue"))
            }
            add(File("/sdcard/Download/pikafish.nnue"))
            add(File("/sdcard/pikafish.nnue"))
        }
        return candidates.firstOrNull { it.isFile && it.canRead() && it.length() > 0L }
    }

    fun dispatch(action: String, arg1: String?, arg2: String?, arg3: String?): ByteArray {
        val json = try {
            when (action) {
                "info" -> handleInfo()
                "start" -> handleStart(arg1)
                "bestmove" -> handleBestMove(arg1.orEmpty(), arg2.orEmpty(), arg3)
                "command" -> handleCommand(arg1.orEmpty(), arg2.orEmpty(), arg3)
                "stop" -> handleStop(arg1)
                else -> errorJson("unknown uci action: $action")
            }
        } catch (t: Throwable) {
            Timber.w(t, "UciEngineManager.%s failed", action)
            errorJson(t.message ?: t.javaClass.simpleName)
        }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    private fun handleInfo(): JSONObject {
        val pika = defaultPikafishFile()
        val nnueDir = defaultNnueDir()
        val nnue = resolveNnueFile(null)
        val handles = JSONArray().apply { sessions.keys.sorted().forEach { put(it) } }
        return JSONObject().apply {
            put("ok", true)
            put("pikafish_path", pika?.absolutePath.orEmpty())
            put("pikafish_exists", pika?.isFile == true)
            put("nnue_dir", nnueDir?.absolutePath.orEmpty())
            put("nnue_path", nnue?.absolutePath.orEmpty())
            put("nnue_exists", nnue != null)
            put("active_handles", handles)
        }
    }

    private fun handleStart(optsJson: String?): JSONObject {
        val opts = parseJsonObject(optsJson)
        val handle = opts.optString("id", "").ifBlank { "uci_${idCounter.getAndIncrement()}" }
        val customBinary = opts.optString("binary", "")
        val binFile = if (customBinary.isNotBlank()) File(customBinary) else defaultPikafishFile()
            ?: return errorJson("nativeLibraryDir unavailable; specify opts.binary")
        if (!binFile.isFile) {
            return errorJson("UCI engine binary not found: ${binFile.absolutePath}")
        }

        // 若同名实例已存在，先关闭旧实例
        sessions.remove(handle)?.closeQuietly()

        val pb = ProcessBuilder(binFile.absolutePath)
        pb.redirectErrorStream(true)
        binFile.parentFile?.let { pb.directory(it) }
        val process = pb.start()
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
        val queue = LinkedBlockingQueue<String>()
        val readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    while (!Thread.currentThread().isInterrupted) {
                        val line = reader.readLine() ?: break
                        queue.offer(line)
                    }
                }
            } catch (_: Throwable) {
                // 进程退出或线程中断
            }
        }, "MoonClicker-UCI-$handle").apply {
            isDaemon = true
            start()
        }

        val session = EngineSession(handle, process, writer, queue, readerThread)
        val initTimeoutMs = opts.optLong("timeout_ms", 10_000L).coerceIn(1000L, 60_000L)

        try {
            synchronized(session.lock) {
                session.sendLine("uci")
                val uciLines = readUntilPrefix(session, "uciok", initTimeoutMs)
                    ?: throw IllegalStateException("UCI handshake timeout waiting for uciok")
                uciLines.firstOrNull { it.startsWith("id name ") }?.let {
                    session.name = it.removePrefix("id name ").trim()
                }

                // 设置外部 NNUE 权重（若存在）
                val nnueFile = resolveNnueFile(opts.optString("eval_file", "").ifBlank { null })
                if (nnueFile != null) {
                    session.evalFile = nnueFile.absolutePath
                    session.sendLine("setoption name EvalFile value ${nnueFile.absolutePath}")
                }

                val threads = opts.optInt("threads", 1).coerceIn(1, 16)
                val hashMb = opts.optInt("hash", 16).coerceIn(1, 512)
                session.sendLine("setoption name Threads value $threads")
                session.sendLine("setoption name Hash value $hashMb")

                if (opts.has("skill_level")) {
                    session.sendLine("setoption name Skill Level value ${opts.optInt("skill_level")}")
                }
                if (opts.has("move_overhead")) {
                    session.sendLine("setoption name Move Overhead value ${opts.optInt("move_overhead")}")
                }
                val extraOpts = opts.optJSONObject("options")
                if (extraOpts != null) {
                    val keys = extraOpts.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = extraOpts.opt(k)?.toString() ?: continue
                        session.sendLine("setoption name $k value $v")
                    }
                }

                session.sendLine("isready")
                readUntilPrefix(session, "readyok", initTimeoutMs)
                    ?: throw IllegalStateException("UCI engine timeout waiting for readyok (check EvalFile)")
            }
        } catch (t: Throwable) {
            session.closeQuietly()
            return errorJson(t.message ?: t.javaClass.simpleName)
        }

        sessions[handle] = session
        return JSONObject().apply {
            put("ok", true)
            put("handle", handle)
            put("name", session.name)
            put("eval_file", session.evalFile)
        }
    }

    private fun handleBestMove(handle: String, fen: String, optsJson: String?): JSONObject {
        val session = sessions[handle] ?: return errorJson("UCI handle not found: $handle")
        if (fen.isBlank()) return errorJson("FEN must not be empty")
        val opts = parseJsonObject(optsJson)

        val moves = opts.optString("moves", "").trim()
        val depth = opts.optInt("depth", 0)
        val nodes = opts.optLong("nodes", 0L)
        val movetime = opts.optLong("movetime", if (depth <= 0 && nodes <= 0L) 1000L else 0L)
        val timeoutMs = opts.optLong(
            "timeout_ms",
            (if (movetime > 0L) movetime + 5000L else 15_000L),
        ).coerceIn(500L, 120_000L)

        synchronized(session.lock) {
            session.lines.clear()
            val posCmd = buildString {
                if (fen.equals("startpos", ignoreCase = true)) {
                    append("position startpos")
                } else {
                    append("position fen ").append(fen.trim())
                }
                if (moves.isNotEmpty()) {
                    append(" moves ").append(moves)
                }
            }
            session.sendLine(posCmd)

            val goCmd = buildString {
                append("go")
                if (movetime > 0L) append(" movetime ").append(movetime)
                if (depth > 0) append(" depth ").append(depth)
                if (nodes > 0L) append(" nodes ").append(nodes)
            }
            session.sendLine(goCmd)

            val lines = readUntilPrefix(session, "bestmove ", timeoutMs)
            if (lines == null) {
                runCatching { session.sendLine("stop") }
                return errorJson("UCI bestmove timeout after ${timeoutMs}ms")
            }

            val bestLine = lines.lastOrNull { it.startsWith("bestmove ") }.orEmpty()
            val tokens = bestLine.split(Regex("\\s+"))
            val bestmove = tokens.getOrNull(1).orEmpty()
            val ponderIdx = tokens.indexOf("ponder")
            val ponder = if (ponderIdx >= 0) tokens.getOrNull(ponderIdx + 1).orEmpty() else ""

            // 解析最后一条包含 score 的 info 行
            var lastDepth = 0
            var scoreCp: Int? = null
            var scoreMate: Int? = null
            var pv = ""
            lines.lastOrNull { it.startsWith("info ") && it.contains(" score ") }?.let { info ->
                val parts = info.split(Regex("\\s+"))
                val dIdx = parts.indexOf("depth")
                if (dIdx >= 0) lastDepth = parts.getOrNull(dIdx + 1)?.toIntOrNull() ?: 0
                val sIdx = parts.indexOf("score")
                if (sIdx >= 0 && sIdx + 2 < parts.size) {
                    when (parts[sIdx + 1]) {
                        "cp" -> scoreCp = parts[sIdx + 2].toIntOrNull()
                        "mate" -> scoreMate = parts[sIdx + 2].toIntOrNull()
                    }
                }
                val pvIdx = parts.indexOf("pv")
                if (pvIdx >= 0 && pvIdx + 1 < parts.size) {
                    pv = parts.subList(pvIdx + 1, parts.size).joinToString(" ")
                }
            }

            return JSONObject().apply {
                put("ok", bestmove.isNotEmpty() && bestmove != "(none)")
                put("bestmove", bestmove)
                put("ponder", ponder)
                put("depth", lastDepth)
                if (scoreCp != null) put("score_cp", scoreCp)
                if (scoreMate != null) put("score_mate", scoreMate)
                put("pv", pv)
            }
        }
    }

    private fun handleCommand(handle: String, cmd: String, optsJson: String?): JSONObject {
        val session = sessions[handle] ?: return errorJson("UCI handle not found: $handle")
        val opts = parseJsonObject(optsJson)
        val waitFor = opts.optString("wait_for", "")
        val timeoutMs = opts.optLong("timeout_ms", 5000L).coerceIn(200L, 60_000L)

        synchronized(session.lock) {
            session.lines.clear()
            session.sendLine(cmd)
            val collected = if (waitFor.isNotEmpty()) {
                readUntilPrefix(session, waitFor, timeoutMs)
                    ?: return errorJson("UCI command timeout waiting for '$waitFor'")
            } else {
                // 短暂收集立即可读行
                val out = ArrayList<String>()
                val first = session.lines.poll(100, TimeUnit.MILLISECONDS)
                if (first != null) {
                    out.add(first)
                    session.lines.drainTo(out)
                }
                out
            }
            return JSONObject().apply {
                put("ok", true)
                put("lines", JSONArray(collected))
            }
        }
    }

    private fun handleStop(handle: String?): JSONObject {
        if (handle.isNullOrBlank()) {
            close()
            return JSONObject().put("ok", true)
        }
        val removed = sessions.remove(handle)
        removed?.closeQuietly()
        return JSONObject().put("ok", removed != null)
    }

    private fun readUntilPrefix(session: EngineSession, prefix: String, timeoutMs: Long): List<String>? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val collected = ArrayList<String>()
        while (true) {
            val remainingNs = deadline - System.nanoTime()
            if (remainingNs <= 0L) return null
            val line = session.lines.poll(remainingNs, TimeUnit.NANOSECONDS) ?: return null
            collected.add(line)
            if (line.startsWith(prefix)) return collected
        }
    }

    override fun close() {
        val all = sessions.values.toList()
        sessions.clear()
        all.forEach { it.closeQuietly() }
    }

    private fun parseJsonObject(raw: String?): JSONObject =
        if (raw.isNullOrBlank()) JSONObject()
        else runCatching { JSONObject(raw) }.getOrDefault(JSONObject())

    private fun errorJson(msg: String): JSONObject = JSONObject().apply {
        put("ok", false)
        put("error", msg)
    }
}
