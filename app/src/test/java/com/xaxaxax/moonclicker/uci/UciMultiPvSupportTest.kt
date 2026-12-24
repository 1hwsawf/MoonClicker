package com.xaxaxax.moonclicker.uci

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UciMultiPvSupportTest {

    @Test
    fun parseCandidates_keepsDeepestPerMultiPvRankInAscendingOrder() {
        val lines = listOf(
            "info depth 10 seldepth 14 multipv 1 score cp 25 nodes 12000 nps 120000 pv h2e2 h9g7",
            "info depth 10 seldepth 13 multipv 2 score cp 10 nodes 12000 nps 120000 pv b0c2 h9g7",
            "info depth 12 seldepth 18 multipv 2 score cp 18 nodes 35000 nps 150000 wdl 410 500 90 pv b0c2 b9c7 c3c4",
            "info depth 12 seldepth 19 multipv 1 score cp 42 nodes 35000 nps 150000 wdl 520 420 60 pv h2e2 b9c7 h0g2",
            "info depth 12 seldepth 16 multipv 3 score mate 4 nodes 35000 nps 150000 pv c3c4 c6c5",
            "info string debug ignore me",
            "bestmove h2e2 ponder b9c7",
        )

        val candidates = UciMultiPvSupport.parseCandidates(lines)
        assertEquals(3, candidates.size)

        assertEquals(1, candidates[0].multipv)
        assertEquals("h2e2", candidates[0].move)
        assertEquals(12, candidates[0].depth)
        assertEquals(19, candidates[0].selDepth)
        assertEquals(42, candidates[0].scoreCp)
        assertNull(candidates[0].scoreMate)
        assertEquals(520, candidates[0].wdlWin)
        assertEquals(420, candidates[0].wdlDraw)
        assertEquals(60, candidates[0].wdlLoss)
        assertEquals("h2e2 b9c7 h0g2", candidates[0].pv)

        assertEquals(2, candidates[1].multipv)
        assertEquals("b0c2", candidates[1].move)
        assertEquals(18, candidates[1].scoreCp)

        assertEquals(3, candidates[2].multipv)
        assertEquals("c3c4", candidates[2].move)
        assertNull(candidates[2].scoreCp)
        assertEquals(4, candidates[2].scoreMate)
    }

    @Test
    fun parseCandidates_defaultsSinglePvToRank1AndIgnoresMalformedLines() {
        val lines = listOf(
            "info depth 8 score cp notanumber pv h2e2",
            "info depth 8 score cp 15",
            "info depth 9 score cp -30 pv b2e2 h9g7",
        )

        val candidates = UciMultiPvSupport.parseCandidates(lines)
        assertEquals(1, candidates.size)
        assertEquals(1, candidates[0].multipv)
        assertEquals("b2e2", candidates[0].move)
        assertEquals(-30, candidates[0].scoreCp)
        assertEquals(9, candidates[0].depth)
    }

    @Test
    fun computeDynamicMoveTimeMs_respectsExplicitMoveTimeAndClocks() {
        val explicit = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(explicitMoveTimeMs = 2500L, remainingMs = 60_000L),
        )
        assertEquals(2500L, explicit)

        val fallback = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(remainingMs = 0L, defaultMoveTimeMs = 1200L),
        )
        assertEquals(1200L, fallback)

        val opening = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(remainingMs = 60_000L, incrementMs = 1000L, ply = 6),
        )
        val endgame = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(remainingMs = 60_000L, incrementMs = 1000L, ply = 50),
        )
        assertTrue("终局阶段单步分配应大于开局阶段: opening=$opening endgame=$endgame", endgame > opening)

        val lowClock = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(
                remainingMs = 600L,
                incrementMs = 0L,
                overheadMs = 100L,
                minMoveTimeMs = 150L,
                maxMoveTimeMs = 10_000L,
            ),
        )
        assertTrue("残余时间极少时不得超过安全上限: $lowClock", lowClock in 150L..325L)
    }

    @Test
    fun hotSwapCommands_supportsLoadAndSymmetricUnloadAndBlocksPathTraversal() {
        val loadCmds = UciMultiPvSupport.buildHotSwapCommands(
            bookFile = "/sdcard/pikafish/opening.bin",
            tablebasePath = "/sdcard/pikafish/syzygy",
            evalFile = "/sdcard/pikafish/pikafish.nnue",
        )
        assertEquals(
            listOf(
                "setoption name BookFile value /sdcard/pikafish/opening.bin",
                "setoption name OwnBook value true",
                "setoption name SyzygyPath value /sdcard/pikafish/syzygy",
                "setoption name EvalFile value /sdcard/pikafish/pikafish.nnue",
            ),
            loadCmds,
        )

        val unloadCmds = UciMultiPvSupport.buildHotSwapCommands(
            bookFile = "",
            tablebasePath = "",
        )
        assertEquals(
            listOf(
                "setoption name OwnBook value false",
                "setoption name BookFile value <empty>",
                "setoption name SyzygyPath value <empty>",
            ),
            unloadCmds,
        )

        assertNull(UciMultiPvSupport.sanitizeOptionPath("/sdcard/../../etc/passwd"))
        assertNull(UciMultiPvSupport.sanitizeOptionPath("/sdcard/book.bin\nquit"))
        assertEquals("", UciMultiPvSupport.sanitizeOptionPath("   "))
        assertEquals(1, UciMultiPvSupport.clampMultiPv(-3))
        assertEquals(UciMultiPvSupport.MAX_MULTI_PV, UciMultiPvSupport.clampMultiPv(99))
    }
}
