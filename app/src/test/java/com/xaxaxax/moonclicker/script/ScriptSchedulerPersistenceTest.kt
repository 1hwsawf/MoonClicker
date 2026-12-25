package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptSchedulerPersistenceTest {

    @Test
    fun encodeAndParseSchedulesJson_roundTripsAllFieldsAndRejectsTraversalScriptIds() {
        val original = ScriptSchedule(
            scriptId = "daily_sign",
            enabled = true,
            mode = ScheduleMode.CRON,
            cronExpression = "30 8 * * 1-5",
            hour = 8,
            minute = 30,
            intervalMinutes = 45,
            repeat = true,
            nextTriggerAtMs = 1_700_000_000_000L,
            stopEnabled = true,
            stopCronExpression = "0 22 * * *",
            nextStopAtMs = 1_700_050_000_000L,
            maxDurationMinutes = 90,
            autoStopAtMs = 1_700_010_000_000L,
            conflictPolicy = ScheduleConflictPolicy.QUEUE,
            queuedAtMs = 1_699_999_000_000L,
            queueTimeoutMinutes = 20,
            triggerOnWifiConnected = true,
            triggerOnBluetoothConnected = false,
            triggerOnPowerConnected = true,
            requireCharging = true,
            requireWifi = true,
            maxRetryCount = 3,
            retryDelaySeconds = 45,
            notifyOnResult = true,
            pendingRetryCount = 1,
            nextRetryAtMs = 1_700_000_045_000L,
        )

        val encoded = ScriptScheduler.encodeSchedulesJson(listOf(original))
        val parsed = ScriptScheduler.parseSchedulesJson(encoded)
        assertEquals(1, parsed.size)
        assertEquals(original, parsed["daily_sign"])

        // Malicious traversal / blank scriptIds are filtered out; valid entries survive
        val mixedRaw = """
            [
              {"scriptId": "../escape", "enabled": true},
              {"scriptId": "sub/nested", "enabled": true},
              {"scriptId": "win\\path", "enabled": true},
              {"scriptId": "   ", "enabled": true},
              {"scriptId": "safe_script", "enabled": true, "mode": "INTERVAL", "intervalMinutes": 15, "conflictPolicy": "RESTART"}
            ]
        """.trimIndent()
        val filtered = ScriptScheduler.parseSchedulesJson(mixedRaw)
        assertEquals(setOf("safe_script"), filtered.keys)
        assertEquals(ScheduleMode.INTERVAL, filtered["safe_script"]!!.mode)
        assertEquals(15, filtered["safe_script"]!!.intervalMinutes)
        assertEquals(ScheduleConflictPolicy.RESTART, filtered["safe_script"]!!.conflictPolicy)

        // Corrupted JSON degrades safely to empty map
        assertTrue(ScriptScheduler.parseSchedulesJson("{ corrupted json !!!").isEmpty())
        assertTrue(ScriptScheduler.parseSchedulesJson("").isEmpty())
    }

    @Test
    fun mergeImportedSchedules_respectsOverwriteModeAndResetsTransientRuntimeState() {
        val nowMs = 1_700_000_000_000L
        val existing = mapOf(
            "keep_me" to ScriptSchedule(scriptId = "keep_me", enabled = true, cronExpression = "0 9 * * *"),
        )
        val incomingRaw = ScriptScheduler.encodeSchedulesJson(
            listOf(
                ScriptSchedule(
                    scriptId = "keep_me",
                    enabled = true,
                    cronExpression = "0 12 * * *",
                    queuedAtMs = 1234L,
                    pendingRetryCount = 2,
                    nextRetryAtMs = 5678L,
                    autoStopAtMs = 9999L,
                ),
                ScriptSchedule(
                    scriptId = "new_script",
                    enabled = true,
                    cronExpression = "15 10 * * *",
                    queuedAtMs = 1111L,
                    pendingRetryCount = 1,
                    nextRetryAtMs = 2222L,
                    autoStopAtMs = 3333L,
                ),
            ),
        )

        // Merge mode (overwrite = false) keeps existing "keep_me" and adds "new_script" with reset transients
        val (merged, mergedApplied) = ScriptScheduler.mergeImportedSchedules(
            existing = existing,
            rawJson = incomingRaw,
            overwrite = false,
            nowMs = nowMs,
        )
        assertEquals(1, mergedApplied)
        assertEquals("0 9 * * *", merged["keep_me"]!!.cronExpression)
        val added = merged["new_script"]!!
        assertEquals("15 10 * * *", added.cronExpression)
        assertEquals(0L, added.queuedAtMs)
        assertEquals(0, added.pendingRetryCount)
        assertEquals(0L, added.nextRetryAtMs)
        assertEquals(0L, added.autoStopAtMs)
        assertTrue(added.nextTriggerAtMs > nowMs)

        // Overwrite mode replaces both and resets transients
        val (overwritten, overwriteApplied) = ScriptScheduler.mergeImportedSchedules(
            existing = existing,
            rawJson = incomingRaw,
            overwrite = true,
            nowMs = nowMs,
        )
        assertEquals(2, overwriteApplied)
        assertEquals("0 12 * * *", overwritten["keep_me"]!!.cronExpression)
        assertEquals(0L, overwritten["keep_me"]!!.queuedAtMs)
        assertEquals(0, overwritten["keep_me"]!!.pendingRetryCount)
    }

    @Test
    fun pruneOrphanSchedules_removesDeletedScriptsAndPreservesActiveOnes() {
        val existing = mapOf(
            "active_1" to ScriptSchedule(scriptId = "active_1", enabled = true),
            "deleted_ghost" to ScriptSchedule(scriptId = "deleted_ghost", enabled = true),
            "active_2" to ScriptSchedule(scriptId = "active_2", enabled = false),
        )

        val (kept, removed) = ScriptScheduler.pruneOrphanSchedules(existing, setOf("active_1", "active_2"))
        assertEquals(listOf("deleted_ghost"), removed)
        assertEquals(setOf("active_1", "active_2"), kept.keys)
        assertFalse(kept.containsKey("deleted_ghost"))
        assertTrue(ScriptScheduler.pruneOrphanSchedules(kept, setOf("active_1", "active_2")).second.isEmpty())
    }
}
