package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.xaxaxax.moonclicker.overlay.StaticFrameDetector
import org.junit.Test
import java.util.Calendar

class ScriptVariableRuleTest {

    @Test
    fun parseAndApplyPreservesScriptBodyAndUpdatesRules() {
        val src = """
            -- 象棋自动脚本
            -- @var move_time number min=100 max=5000 step=100 label="思考时间(ms)"
            local move_time = 1000
            -- @var side select options="auto,red,black" label="执子阵营"
            local side = "auto"
            local auto_shot = true

            function main()
                log("move=" .. move_time)
            end
        """.trimIndent()

        val parsed = ScriptVariableRule.parse(src)
        assertEquals(3, parsed.size)
        assertEquals("move_time", parsed[0].name)
        assertEquals(VarRuleType.NUMBER, parsed[0].type)
        assertEquals(100.0, parsed[0].min)
        assertEquals(5000.0, parsed[0].max)
        assertEquals("side", parsed[1].name)
        assertEquals(listOf("auto", "red", "black"), parsed[1].options)
        assertEquals("auto_shot", parsed[2].name)
        assertEquals(VarRuleType.BOOLEAN, parsed[2].type)

        val edited = listOf(
            parsed[0].copy(value = "1500"),
            parsed[1].copy(value = "red"),
            parsed[2].copy(value = "false"),
            ScriptVariable(name = "max_moves", type = VarRuleType.NUMBER, value = "200", min = 10.0, max = 300.0, label = "最大步数"),
        )
        edited.forEach { assertNull(ScriptVariableRule.validate(it)) }

        val updated = ScriptVariableRule.apply(src, edited)
        assertTrue(updated.contains("local move_time = 1500"))
        assertTrue(updated.contains("local side = \"red\""))
        assertTrue(updated.contains("local auto_shot = false"))
        assertTrue(updated.contains("local max_moves = 200"))
        assertTrue(updated.contains("function main()"))
    }

    @Test
    fun validateRejectsOutOfRangeAndInvalidSelect() {
        val numVar = ScriptVariable("x", VarRuleType.NUMBER, "9999", min = 10.0, max = 500.0)
        assertNotNull(ScriptVariableRule.validate(numVar))

        val selVar = ScriptVariable("side", VarRuleType.SELECT, "green", options = listOf("red", "black"))
        assertNotNull(ScriptVariableRule.validate(selVar))
    }

    @Test
    fun removeAndApplyDeletedVariablesRemovesDeclarationsCleanly() {
        val src = """
            -- 象棋自动脚本
            -- @var move_time number min=100 max=5000 step=100 label="思考时间(ms)"
            local move_time = 1000
            -- @var side select options="auto,red,black" label="执子阵营"
            local side = "auto"
            local auto_shot = true

            function main()
                log("ok")
            end
        """.trimIndent()

        // 删除带 @var 注释的变量
        val afterRemoveAnnotated = ScriptVariableRule.remove(src, "move_time")
        assertTrue(!afterRemoveAnnotated.contains("move_time"))
        assertTrue(afterRemoveAnnotated.contains("local side = \"auto\""))
        assertTrue(afterRemoveAnnotated.contains("local auto_shot = true"))
        assertEquals(2, ScriptVariableRule.parse(afterRemoveAnnotated).size)

        // 删除未带注释的自动识别变量
        val afterRemovePlain = ScriptVariableRule.remove(afterRemoveAnnotated, "auto_shot")
        assertTrue(!afterRemovePlain.contains("auto_shot"))
        assertTrue(afterRemovePlain.contains("function main()"))
        assertEquals(listOf("side"), ScriptVariableRule.parse(afterRemovePlain).map { it.name })
    }

    @Test
    fun schedulerComputesNextIntervalAndDailyTime() {
        val now = 1_700_000_000_000L
        val intervalSched = ScriptSchedule("s1", enabled = true, mode = ScheduleMode.INTERVAL, intervalMinutes = 15)
        assertEquals(now + 15 * 60_000L, ScriptScheduler.computeNextTriggerAtMs(intervalSched, now))

        val dailySched = ScriptSchedule("s2", enabled = true, mode = ScheduleMode.DAILY_TIME, hour = 9, minute = 30)
        val next = ScriptScheduler.computeNextTriggerAtMs(dailySched, now)
        assertTrue(next > now)
        assertTrue(next - now <= 24 * 60 * 60_000L)
    }

    @Test
    fun cronExpressionParsesAndComputesNextTrigger() {
        val base = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 22, 8, 10, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val every15 = CronExpression.parse("*/15 * * * *").getOrThrow()
        val next15 = every15.nextTriggerAfter(base)!!
        val cal15 = Calendar.getInstance().apply { timeInMillis = next15 }
        assertEquals(8, cal15.get(Calendar.HOUR_OF_DAY))
        assertEquals(15, cal15.get(Calendar.MINUTE))

        val daily = CronExpression.parse("0 8 * * *").getOrThrow()
        val nextDaily = daily.nextTriggerAfter(base)!!
        val calDaily = Calendar.getInstance().apply { timeInMillis = nextDaily }
        assertEquals(23, calDaily.get(Calendar.DAY_OF_MONTH))
        assertEquals(8, calDaily.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, calDaily.get(Calendar.MINUTE))

        assertTrue(CronExpression.parse("bad cron").isFailure)
        assertTrue(CronExpression.parse("65 * * * *").isFailure)
    }

    @Test
    fun staticFrameDetectorComputesDiffPercentAccurately() {
        val black = IntArray(16) { 0xFF000000.toInt() }
        val white = IntArray(16) { 0xFFFFFFFF.toInt() }
        assertEquals(0f, StaticFrameDetector.diffPercent(black, black), 0.01f)
        assertTrue(StaticFrameDetector.diffPercent(black, white) > 99f)
    }
}
