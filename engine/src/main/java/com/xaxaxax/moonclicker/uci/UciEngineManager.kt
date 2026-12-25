package com.xaxaxax.moonclicker.uci

import com.xaxaxax.moonclicker.uci.UciJson.hasKey
import com.xaxaxax.moonclicker.uci.UciJson.optDouble
import com.xaxaxax.moonclicker.uci.UciJson.optInt
import com.xaxaxax.moonclicker.uci.UciJson.optLong
import com.xaxaxax.moonclicker.uci.UciJson.optObject
import com.xaxaxax.moonclicker.uci.UciJson.optString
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
 * 避免僵尸进程与内存泄漏。所有输出行通过独立守护读线程写入有界阻塞队列，确保超时与内存严格可控；
 * 严格拦截 UCI 命令/FEN/选项换行符注入并限制最大并发引擎实例数。
 */
class UciEngineManager(
    private val nativeLibDir: String = "",
    private val externalFilesDir: File? = null,
    private val maxSessions: Int = DEFAULT_MAX_SESSIONS,
    private val maxQueuedLines: Int = DEFAULT_MAX_QUEUED_LINES,
) : AutoCloseable {

    private class EngineSession(
        val handle: String,
        val process: Process,
        val writer: BufferedWriter,
        val lines: LinkedBlockingQueue<String>,
        val readerThread: Thread,
        @Volatile var name: String = "UCI Engine",
        @Volatile var evalFile: String = "",
        @Volatile var multiPv: Int = 1,
        @Volatile var bookFile: String = "",
        @Volatile var tablebasePath: String = "",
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
                "configure" -> handleConfigure(arg1.orEmpty(), arg2)
                "command" -> handleCommand(arg1.orEmpty(), arg2.orEmpty(), arg3)
                "stop" -> handleStop(arg1)
                else -> errorJson("unknown uci action: $action")
            }
        } catch (t: Throwable) {
            Timber.w(t, "UciEngineManager.%s failed", action)
            errorJson(t.message ?: t.javaClass.simpleName)
        }
        return UciJson.encode(json).toByteArray(Charsets.UTF_8)
    }

    private fun handleInfo(): Map<String, Any?> {
        pruneDeadSessions()
        val pika = defaultPikafishFile()
        val nnueDir = defaultNnueDir()
        val nnue = resolveNnueFile(null)
        val handles = sessions.keys.sorted()
        return UciJson.obj(
            "ok" to true,
            "pikafish_path" to pika?.absolutePath.orEmpty(),
            "pikafish_exists" to (pika?.isFile == true),
            "nnue_dir" to nnueDir?.absolutePath.orEmpty(),
            "nnue_path" to nnue?.absolutePath.orEmpty(),
            "nnue_exists" to (nnue != null),
            "active_handles" to handles,
        )
    }

    private fun handleStart(optsJson: String?): Map<String, Any?> {
        pruneDeadSessions()
        val opts = parseJsonObject(optsJson)
        val handle = opts.optString("id", "").ifBlank { "uci_${idCounter.getAndIncrement()}" }
        if (!sessions.containsKey(handle) && sessions.size >= maxSessions) {
            return errorJson("UCI 引擎并发实例数已达上限（$maxSessions），请先调用 stop 释放闲置实例")
        }

        val customBinary = opts.optString("binary", "")
        val binFile = if (customBinary.isNotBlank()) File(customBinary) else defaultPikafishFile()
            ?: return errorJson("nativeLibraryDir unavailable; specify opts.binary")
        if (!binFile.isFile) {
            return errorJson("UCI engine binary not found: ${binFile.absolutePath}")
        }

        // 预先校验 extra options 不含换行符注入，避免启动进程后才失败
        val extraOpts = opts.optObject("options")
        val validatedExtraOpts = ArrayList<Pair<String, String>>()
        if (extraOpts != null) {
            for ((k, elem) in extraOpts) {
                val v = elem?.toString() ?: continue
                if (containsLineBreak(k) || containsLineBreak(v)) {
                    return errorJson("非法 UCI option 键值（包含换行符）: $k")
                }
                validatedExtraOpts += k to v
            }
        }

        // 若同名实例已存在，先关闭旧实例
        sessions.remove(handle)?.closeQuietly()

        val pb = ProcessBuilder(binFile.absolutePath)
        pb.redirectErrorStream(true)
        binFile.parentFile?.let { pb.directory(it) }
        val process = pb.start()
        val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
        val queueCapacity = maxQueuedLines.coerceAtLeast(64)
        val queue = LinkedBlockingQueue<String>(queueCapacity)
        val readerThread = Thread({
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    while (!Thread.currentThread().isInterrupted) {
                        val line = reader.readLine() ?: break
                        offerBounded(queue, line)
                    }
                }
            } catch (t: Throwable) {
                if (process.isAlive) {
                    Timber.w(t, "UciEngineManager reader interrupted for %s", handle)
                }
            } finally {
                offerBounded(queue, EOF_SENTINEL)
            }
        }, "MoonClicker-UCI-$handle").apply {
            isDaemon = true
            start()
        }

        val session = EngineSession(handle, process, writer, queue, readerThread)
        val initTimeoutMs = opts.optLong("timeout_ms", 25_000L).coerceIn(1000L, 60_000L)

        try {
            synchronized(session.lock) {
                session.sendLine("uci")
                val uciRes = readUntilPrefix(session, "uciok", initTimeoutMs)
                if (!uciRes.matched) {
                    throw IllegalStateException("UCI uciok 握手失败: ${uciRes.describeFailure(process)}")
                }
                uciRes.lines.firstOrNull { it.startsWith("id name ") }?.let {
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

                if (opts.hasKey("skill_level")) {
                    session.sendLine("setoption name Skill Level value ${opts.optInt("skill_level")}")
                }
                if (opts.hasKey("move_overhead")) {
                    session.sendLine("setoption name Move Overhead value ${opts.optInt("move_overhead")}")
                }
                if (opts.hasKey("multipv")) {
                    val mpv = UciMultiPvSupport.clampMultiPv(opts.optInt("multipv", 1))
                    session.multiPv = mpv
                    if (mpv > 1) {
                        session.sendLine("setoption name MultiPV value $mpv")
                    }
                }
                val initBook = if (opts.hasKey("book_file")) opts.optString("book_file", "") else null
                val initTb = when {
                    opts.hasKey("tb_path") -> opts.optString("tb_path", "")
                    opts.hasKey("tablebase_path") -> opts.optString("tablebase_path", "")
                    else -> null
                }
                if (initBook != null && UciMultiPvSupport.sanitizeOptionPath(initBook) == null) {
                    throw IllegalArgumentException("非法开局库路径: $initBook")
                }
                if (initTb != null && UciMultiPvSupport.sanitizeOptionPath(initTb) == null) {
                    throw IllegalArgumentException("非法残局库路径: $initTb")
                }
                val hotSwapCmds = UciMultiPvSupport.buildHotSwapCommands(
                    bookFile = initBook,
                    tablebasePath = initTb,
                )
                hotSwapCmds.forEach { session.sendLine(it) }
                if (initBook != null) session.bookFile = UciMultiPvSupport.sanitizeOptionPath(initBook).orEmpty()
                if (initTb != null) session.tablebasePath = UciMultiPvSupport.sanitizeOptionPath(initTb).orEmpty()
                validatedExtraOpts.forEach { (k, v) ->
                    session.sendLine("setoption name $k value $v")
                }

                session.sendLine("isready")
                val readyRes = readUntilPrefix(session, "readyok", initTimeoutMs)
                if (!readyRes.matched) {
                    throw IllegalStateException("UCI readyok 失败: ${readyRes.describeFailure(process)}")
                }
                // 预热一次 1 节点搜索，迫使 Pikafish 在启动阶段完成 48MB ZSTD pikafish.nnue 解压加载，
                // 避免首次实战走棋时因解压耗时触发 bestmove 超时
                session.lines.clear()
                session.sendLine("position startpos")
                session.sendLine("go nodes 1")
                val warmRes = readUntilPrefix(session, "bestmove ", initTimeoutMs)
                if (!warmRes.matched) {
                    throw IllegalStateException("UCI 预热加载权重失败: ${warmRes.describeFailure(process)}")
                }
            }
        } catch (t: Throwable) {
            session.closeQuietly()
            return errorJson(t.message ?: t.javaClass.simpleName)
        }

        sessions[handle] = session
        return UciJson.obj(
            "ok" to true,
            "handle" to handle,
            "name" to session.name,
            "eval_file" to session.evalFile,
            "multipv" to session.multiPv,
            "book_file" to session.bookFile,
            "tb_path" to session.tablebasePath,
        )
    }

    private fun handleBestMove(handle: String, fen: String, optsJson: String?): Map<String, Any?> {
        val session = sessions[handle] ?: return errorJson("UCI handle not found: $handle")
        if (fen.isBlank()) return errorJson("FEN must not be empty")
        if (containsLineBreak(fen)) return errorJson("非法 FEN（包含换行符）")
        val opts = parseJsonObject(optsJson)

        val moves = opts.optString("moves", "").trim()
        if (containsLineBreak(moves)) return errorJson("非法 moves 序列（包含换行符）")
        val depth = opts.optInt("depth", 0)
        val nodes = opts.optLong("nodes", 0L)
        val explicitMoveTime = opts.optLong("movetime", 0L)
        val remainingMs = opts.optLong("remaining_ms", 0L)
        val movetime = when {
            explicitMoveTime > 0L -> explicitMoveTime
            depth <= 0 && nodes <= 0L && remainingMs > 0L -> UciMultiPvSupport.computeDynamicMoveTimeMs(
                UciThinkBudgetInput(
                    explicitMoveTimeMs = 0L,
                    remainingMs = remainingMs,
                    incrementMs = opts.optLong("increment_ms", 0L),
                    movesToGo = opts.optInt("moves_to_go", 0),
                    ply = opts.optInt("ply", 0),
                    minMoveTimeMs = opts.optLong("min_movetime_ms", 150L),
                    maxMoveTimeMs = opts.optLong("max_movetime_ms", 15_000L),
                    overheadMs = opts.optLong("overhead_ms", 80L),
                    urgencyFactor = opts.optDouble("urgency_factor", 1.0),
                    defaultMoveTimeMs = opts.optLong("default_movetime_ms", 1000L),
                ),
            )
            depth <= 0 && nodes <= 0L -> 1000L
            else -> 0L
        }
        val requestedMultiPv = if (opts.hasKey("multipv")) {
            UciMultiPvSupport.clampMultiPv(opts.optInt("multipv", session.multiPv))
        } else {
            session.multiPv
        }
        val timeoutMs = opts.optLong(
            "timeout_ms",
            (if (movetime > 0L) movetime + 5000L else 15_000L),
        ).coerceIn(500L, 120_000L)

        synchronized(session.lock) {
            if (requestedMultiPv != session.multiPv) {
                session.lines.clear()
                session.sendLine("setoption name MultiPV value $requestedMultiPv")
                session.sendLine("isready")
                val readyRes = readUntilPrefix(session, "readyok", timeoutMs.coerceAtMost(10_000L))
                if (!readyRes.matched) {
                    if (readyRes.eof) {
                        sessions.remove(handle, session)
                        session.closeQuietly()
                    }
                    return errorJson("UCI MultiPV 切换失败: ${readyRes.describeFailure(session.process)}")
                }
                session.multiPv = requestedMultiPv
            }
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

            val bmRes = readUntilPrefix(session, "bestmove ", timeoutMs)
            if (!bmRes.matched) {
                runCatching { session.sendLine("stop") }
                if (bmRes.eof) {
                    sessions.remove(handle, session)
                    session.closeQuietly()
                }
                return errorJson("UCI bestmove 失败(${timeoutMs}ms): ${bmRes.describeFailure(session.process)}")
            }
            val lines = bmRes.lines

            val bestLine = lines.lastOrNull { it.startsWith("bestmove ") }.orEmpty()
            val tokens = bestLine.split(Regex("\\s+"))
            val bestmove = tokens.getOrNull(1).orEmpty()
            val ponderIdx = tokens.indexOf("ponder")
            val ponder = if (ponderIdx >= 0) tokens.getOrNull(ponderIdx + 1).orEmpty() else ""

            // 解析全部 MultiPV 候选走法，并保持既有顶层字段 100% 向后兼容
            val candidates = UciMultiPvSupport.parseCandidates(lines)
            val primary = candidates.firstOrNull { it.multipv == 1 } ?: candidates.firstOrNull()
            var lastDepth = primary?.depth ?: 0
            var scoreCp: Int? = primary?.scoreCp
            var scoreMate: Int? = primary?.scoreMate
            var pv = primary?.pv.orEmpty()
            if (primary == null) {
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
            }

            val candidatesJson = candidates.map { c ->
                LinkedHashMap<String, Any?>().apply {
                    put("multipv", c.multipv)
                    put("move", c.move)
                    put("pv", c.pv)
                    put("depth", c.depth)
                    put("seldepth", c.selDepth)
                    if (c.scoreCp != null) put("score_cp", c.scoreCp)
                    if (c.scoreMate != null) put("score_mate", c.scoreMate)
                    if (c.nodes > 0L) put("nodes", c.nodes)
                    if (c.nps > 0L) put("nps", c.nps)
                    if (c.wdlWin != null && c.wdlDraw != null && c.wdlLoss != null) {
                        put("wdl", listOf(c.wdlWin, c.wdlDraw, c.wdlLoss))
                    }
                }
            }

            return LinkedHashMap<String, Any?>().apply {
                put("ok", bestmove.isNotEmpty() && bestmove != "(none)")
                put("bestmove", bestmove)
                put("ponder", ponder)
                put("depth", lastDepth)
                if (scoreCp != null) put("score_cp", scoreCp)
                if (scoreMate != null) put("score_mate", scoreMate)
                put("pv", pv)
                put("multipv", session.multiPv)
                if (movetime > 0L) put("allocated_movetime_ms", movetime)
                put("candidates", candidatesJson)
            }
        }
    }

    /**
     * 运行期热切换引擎参数：支持 MultiPV、开局库（传空串对称卸载）、残局库（传空串对称卸载）、
     * EvalFile、线程/哈希与自定义 options，并在 `isready`/`readyok` 同步屏障完成后返回。
     */
    private fun handleConfigure(handle: String, optsJson: String?): Map<String, Any?> {
        val session = sessions[handle] ?: return errorJson("UCI handle not found: $handle")
        val opts = parseJsonObject(optsJson)
        val timeoutMs = opts.optLong("timeout_ms", 15_000L).coerceIn(500L, 60_000L)

        val rawBook = if (opts.hasKey("book_file")) opts.optString("book_file", "") else null
        val rawTb = when {
            opts.hasKey("tb_path") -> opts.optString("tb_path", "")
            opts.hasKey("tablebase_path") -> opts.optString("tablebase_path", "")
            else -> null
        }
        val rawEval = if (opts.hasKey("eval_file")) opts.optString("eval_file", "") else null

        if (rawBook != null && UciMultiPvSupport.sanitizeOptionPath(rawBook) == null) {
            return errorJson("非法开局库路径: $rawBook")
        }
        if (rawTb != null && UciMultiPvSupport.sanitizeOptionPath(rawTb) == null) {
            return errorJson("非法残局库路径: $rawTb")
        }
        if (rawEval != null && UciMultiPvSupport.sanitizeOptionPath(rawEval) == null) {
            return errorJson("非法权重文件路径: $rawEval")
        }

        val commands = ArrayList<String>()
        var nextMultiPv = session.multiPv
        if (opts.hasKey("multipv")) {
            nextMultiPv = UciMultiPvSupport.clampMultiPv(opts.optInt("multipv", 1))
            commands += "setoption name MultiPV value $nextMultiPv"
        }
        if (opts.hasKey("threads")) {
            val threads = opts.optInt("threads", 1).coerceIn(1, 16)
            commands += "setoption name Threads value $threads"
        }
        if (opts.hasKey("hash")) {
            val hashMb = opts.optInt("hash", 16).coerceIn(1, 512)
            commands += "setoption name Hash value $hashMb"
        }
        if (opts.hasKey("skill_level")) {
            commands += "setoption name Skill Level value ${opts.optInt("skill_level")}"
        }
        if (opts.hasKey("move_overhead")) {
            commands += "setoption name Move Overhead value ${opts.optInt("move_overhead")}"
        }
        commands += UciMultiPvSupport.buildHotSwapCommands(
            bookFile = rawBook,
            tablebasePath = rawTb,
            evalFile = rawEval,
        )
        val extraOpts = opts.optObject("options")
        if (extraOpts != null) {
            for ((k, elem) in extraOpts) {
                val v = elem?.toString() ?: continue
                if (containsLineBreak(k) || containsLineBreak(v)) {
                    return errorJson("非法 UCI option 键值: $k")
                }
                commands += "setoption name $k value $v"
            }
        }

        synchronized(session.lock) {
            session.lines.clear()
            commands.forEach { session.sendLine(it) }
            session.sendLine("isready")
            val readyRes = readUntilPrefix(session, "readyok", timeoutMs)
            if (!readyRes.matched) {
                if (readyRes.eof) {
                    sessions.remove(handle, session)
                    session.closeQuietly()
                }
                return errorJson("UCI configure 等待 readyok 失败: ${readyRes.describeFailure(session.process)}")
            }
            session.multiPv = nextMultiPv
            if (rawBook != null) session.bookFile = UciMultiPvSupport.sanitizeOptionPath(rawBook).orEmpty()
            if (rawTb != null) session.tablebasePath = UciMultiPvSupport.sanitizeOptionPath(rawTb).orEmpty()
            if (rawEval != null) {
                val safeEval = UciMultiPvSupport.sanitizeOptionPath(rawEval).orEmpty()
                if (safeEval.isNotEmpty()) session.evalFile = safeEval
            }
            return UciJson.obj(
                "ok" to true,
                "handle" to handle,
                "multipv" to session.multiPv,
                "book_file" to session.bookFile,
                "tb_path" to session.tablebasePath,
                "eval_file" to session.evalFile,
                "applied_commands" to commands,
            )
        }
    }

    private fun handleCommand(handle: String, cmd: String, optsJson: String?): Map<String, Any?> {
        val session = sessions[handle] ?: return errorJson("UCI handle not found: $handle")
        if (cmd.isBlank() || containsLineBreak(cmd)) {
            return errorJson("非法 UCI 命令（为空或包含换行符）")
        }
        val opts = parseJsonObject(optsJson)
        val waitFor = opts.optString("wait_for", "")
        val timeoutMs = opts.optLong("timeout_ms", 5000L).coerceIn(200L, 60_000L)

        synchronized(session.lock) {
            session.lines.clear()
            session.sendLine(cmd)
            val collected = if (waitFor.isNotEmpty()) {
                val cmdRes = readUntilPrefix(session, waitFor, timeoutMs)
                if (!cmdRes.matched) {
                    if (cmdRes.eof) {
                        sessions.remove(handle, session)
                        session.closeQuietly()
                    }
                    return errorJson("UCI command 等待 '$waitFor' 失败: ${cmdRes.describeFailure(session.process)}")
                }
                cmdRes.lines
            } else {
                // 短暂收集立即可读行
                val out = ArrayList<String>()
                val first = session.lines.poll(100, TimeUnit.MILLISECONDS)
                if (first != null && first != EOF_SENTINEL) {
                    out.add(first)
                    val drained = ArrayList<String>()
                    session.lines.drainTo(drained)
                    drained.filterTo(out) { it != EOF_SENTINEL }
                }
                out
            }
            return UciJson.obj(
                "ok" to true,
                "lines" to collected,
            )
        }
    }

    private fun handleStop(handle: String?): Map<String, Any?> {
        if (handle.isNullOrBlank()) {
            close()
            return UciJson.obj("ok" to true)
        }
        val removed = sessions.remove(handle)
        removed?.closeQuietly()
        return UciJson.obj("ok" to (removed != null))
    }

    private fun pruneDeadSessions() {
        val dead = sessions.entries.filter { !it.value.process.isAlive }
        dead.forEach { (k, s) ->
            if (sessions.remove(k, s)) {
                s.closeQuietly()
            }
        }
    }

    private fun offerBounded(queue: LinkedBlockingQueue<String>, line: String) {
        if (!queue.offer(line)) {
            queue.poll()
            queue.offer(line)
        }
    }

    private fun containsLineBreak(s: String): Boolean = '\n' in s || '\r' in s

    private data class ReadResult(
        val matched: Boolean,
        val lines: List<String>,
        val eof: Boolean = false,
    ) {
        fun describeFailure(process: Process): String {
            val tail = lines.takeLast(4).joinToString(" | ").ifBlank { "无引擎输出" }
            val state = if (eof || !process.isAlive) {
                val code = runCatching { process.exitValue() }.getOrNull()
                "引擎进程已退出(code=${code ?: "?"})"
            } else {
                "超时"
            }
            return "$state: $tail"
        }
    }

    private fun readUntilPrefix(session: EngineSession, prefix: String, timeoutMs: Long): ReadResult {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val collected = ArrayList<String>()
        while (true) {
            val remainingNs = deadline - System.nanoTime()
            if (remainingNs <= 0L) return ReadResult(matched = false, lines = collected, eof = false)
            val line = session.lines.poll(remainingNs, TimeUnit.NANOSECONDS)
                ?: return ReadResult(matched = false, lines = collected, eof = false)
            if (line == EOF_SENTINEL) {
                return ReadResult(matched = false, lines = collected, eof = true)
            }
            collected.add(line)
            if (line.startsWith(prefix)) return ReadResult(matched = true, lines = collected, eof = false)
        }
    }

    override fun close() {
        val all = sessions.values.toList()
        sessions.clear()
        all.forEach { it.closeQuietly() }
    }

    private fun parseJsonObject(raw: String?): Map<String, Any?> = UciJson.parseObject(raw)

    private fun errorJson(msg: String): Map<String, Any?> = UciJson.obj(
        "ok" to false,
        "error" to msg,
    )

    companion object {
        const val DEFAULT_MAX_SESSIONS = 4
        const val DEFAULT_MAX_QUEUED_LINES = 8192
        private const val EOF_SENTINEL = "\u0000__UCI_EOF__"
    }
}
