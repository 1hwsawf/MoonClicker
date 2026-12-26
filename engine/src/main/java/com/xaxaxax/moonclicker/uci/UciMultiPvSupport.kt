package com.xaxaxax.moonclicker.uci

import kotlin.math.roundToLong

/**
 * UCI 搜索返回的单条候选走法（MultiPV 维度）。
 */
data class UciCandidateMove(
    val multipv: Int,
    val move: String,
    val pv: String,
    val depth: Int,
    val selDepth: Int = 0,
    val scoreCp: Int? = null,
    val scoreMate: Int? = null,
    val nodes: Long = 0L,
    val nps: Long = 0L,
    val wdlWin: Int? = null,
    val wdlDraw: Int? = null,
    val wdlLoss: Int? = null,
)

/**
 * 动态思考时间预算入参。
 */
data class UciThinkBudgetInput(
    val explicitMoveTimeMs: Long = 0L,
    val remainingMs: Long = 0L,
    val incrementMs: Long = 0L,
    val movesToGo: Int = 0,
    val ply: Int = 0,
    val minMoveTimeMs: Long = 150L,
    val maxMoveTimeMs: Long = 15_000L,
    val overheadMs: Long = 80L,
    val urgencyFactor: Double = 1.0,
    val defaultMoveTimeMs: Long = 1000L,
)

/**
 * M6-5 UCI MultiPV 候选走法解析、动态思考预算与开局库/残局库热切换指令构造器（纯 JVM 可测）。
 */
object UciMultiPvSupport {
    const val MIN_MULTI_PV = 1
    const val MAX_MULTI_PV = 10

    fun clampMultiPv(value: Int): Int = value.coerceIn(MIN_MULTI_PV, MAX_MULTI_PV)

    /**
     * 解析 UCI 搜索阶段输出的全部 `info` 行，按 `multipv` 序号（缺省为 1）保留各候选分支最新/最深一条，
     * 并按 `multipv` 升序返回。
     */
    fun parseCandidates(lines: List<String>): List<UciCandidateMove> {
        val byRank = LinkedHashMap<Int, UciCandidateMove>()
        for (raw in lines) {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("info ")) continue
            val parts = trimmed.split(Regex("\\s+"))
            // UCI 规范：info string 为自由调试文本，不得误解析为候选走法
            if (parts.getOrNull(1) == "string") continue
            val scoreIdx = parts.indexOf("score")
            val pvIdx = parts.indexOf("pv")
            if (scoreIdx < 0 || pvIdx < 0 || pvIdx + 1 >= parts.size) continue

            val scoreType = parts.getOrNull(scoreIdx + 1) ?: continue
            val scoreVal = parts.getOrNull(scoreIdx + 2)?.toIntOrNull() ?: continue
            val scoreCp = if (scoreType == "cp") scoreVal else null
            val scoreMate = if (scoreType == "mate") scoreVal else null
            if (scoreCp == null && scoreMate == null) continue

            val mpvIdx = parts.indexOf("multipv")
            val multipv = if (mpvIdx >= 0) {
                (parts.getOrNull(mpvIdx + 1)?.toIntOrNull() ?: 1).coerceAtLeast(1)
            } else {
                1
            }

            val depthIdx = parts.indexOf("depth")
            val depth = if (depthIdx >= 0) parts.getOrNull(depthIdx + 1)?.toIntOrNull() ?: 0 else 0

            val selDepthIdx = parts.indexOf("seldepth")
            val selDepth = if (selDepthIdx >= 0) parts.getOrNull(selDepthIdx + 1)?.toIntOrNull() ?: 0 else 0

            val nodesIdx = parts.indexOf("nodes")
            val nodes = if (nodesIdx >= 0) parts.getOrNull(nodesIdx + 1)?.toLongOrNull() ?: 0L else 0L

            val npsIdx = parts.indexOf("nps")
            val nps = if (npsIdx >= 0) parts.getOrNull(npsIdx + 1)?.toLongOrNull() ?: 0L else 0L

            val wdlIdx = parts.indexOf("wdl")
            val wdlW = if (wdlIdx >= 0) parts.getOrNull(wdlIdx + 1)?.toIntOrNull() else null
            val wdlD = if (wdlIdx >= 0) parts.getOrNull(wdlIdx + 2)?.toIntOrNull() else null
            val wdlL = if (wdlIdx >= 0) parts.getOrNull(wdlIdx + 3)?.toIntOrNull() else null

            val pvMoves = parts.subList(pvIdx + 1, parts.size)
            val firstMove = pvMoves.firstOrNull().orEmpty()
            if (firstMove.isEmpty()) continue

            val candidate = UciCandidateMove(
                multipv = multipv,
                move = firstMove,
                pv = pvMoves.joinToString(" "),
                depth = depth,
                selDepth = selDepth,
                scoreCp = scoreCp,
                scoreMate = scoreMate,
                nodes = nodes,
                nps = nps,
                wdlWin = wdlW,
                wdlDraw = wdlD,
                wdlLoss = wdlL,
            )

            val prev = byRank[multipv]
            if (prev == null || candidate.depth >= prev.depth) {
                byRank[multipv] = candidate
            }
        }
        return byRank.values.sortedBy { it.multipv }
    }

    /**
     * 根据剩余时间、每步加秒、阶段回合数与安全余量动态分配本步思考预算（毫秒）。
     */
    fun computeDynamicMoveTimeMs(input: UciThinkBudgetInput): Long {
        if (input.explicitMoveTimeMs > 0L) {
            return input.explicitMoveTimeMs.coerceAtLeast(50L)
        }
        if (input.remainingMs <= 0L) {
            return input.defaultMoveTimeMs.coerceAtLeast(50L)
        }

        val overhead = input.overheadMs.coerceIn(0L, 2_000L)
        val usableRemaining = (input.remainingMs - overhead).coerceAtLeast(50L)
        val effectiveMovesToGo = when {
            input.movesToGo > 0 -> input.movesToGo.coerceIn(1, 80)
            input.ply < 16 -> 36
            input.ply < 40 -> 28
            else -> 20
        }

        val urgency = if (input.urgencyFactor.isFinite()) {
            input.urgencyFactor.coerceIn(0.4, 2.0)
        } else {
            1.0
        }
        val baseShare = usableRemaining.toDouble() / effectiveMovesToGo.toDouble()
        val incBonus = input.incrementMs.coerceAtLeast(0L).toDouble() * 0.75
        val rawBudget = ((baseShare + incBonus) * urgency).roundToLong()

        val safeMin = input.minMoveTimeMs.coerceAtLeast(50L).coerceAtMost(usableRemaining)
        val hardCap = minOf(
            input.maxMoveTimeMs.coerceAtLeast(safeMin),
            (usableRemaining * 0.65).roundToLong().coerceAtLeast(safeMin),
        )
        return rawBudget.coerceIn(safeMin, hardCap)
    }

    /**
     * 校验开局库/残局库文件路径安全性（禁止 ASCII 控制字符、换行注入与 `..` 路径穿越）。
     */
    fun sanitizeOptionPath(rawPath: String?): String? {
        if (rawPath == null) return null
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
        val segments = trimmed.split('/', '\\')
        if (segments.any { it == ".." }) return null
        return trimmed
    }

    /**
     * 生成开局库/残局库热切换的对称 UCI `setoption` 指令序列：
     * - 传入非空安全路径时启用并加载；
     * - 传入空串 `""` 时对称卸载并关闭对应库。
     */
    fun buildHotSwapCommands(
        bookFile: String? = null,
        tablebasePath: String? = null,
        evalFile: String? = null,
    ): List<String> {
        val cmds = ArrayList<String>()
        if (bookFile != null) {
            val safe = sanitizeOptionPath(bookFile)
            if (safe != null) {
                if (safe.isEmpty()) {
                    cmds += "setoption name OwnBook value false"
                    cmds += "setoption name BookFile value <empty>"
                } else {
                    cmds += "setoption name BookFile value $safe"
                    cmds += "setoption name OwnBook value true"
                }
            }
        }
        if (tablebasePath != null) {
            val safe = sanitizeOptionPath(tablebasePath)
            if (safe != null) {
                cmds += if (safe.isEmpty()) {
                    "setoption name SyzygyPath value <empty>"
                } else {
                    "setoption name SyzygyPath value $safe"
                }
            }
        }
        if (evalFile != null) {
            val safe = sanitizeOptionPath(evalFile)
            if (safe != null && safe.isNotEmpty()) {
                cmds += "setoption name EvalFile value $safe"
            }
        }
        return cmds
    }
}
