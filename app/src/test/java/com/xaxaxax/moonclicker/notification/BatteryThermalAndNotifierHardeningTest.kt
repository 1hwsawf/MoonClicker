package com.xaxaxax.moonclicker.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * AUD-B34 电池温控保护与通知 ID 分配加固契约测试：
 * 1. 自动暂停期间风险原因演变（如低电量接电后转过热、叠加双重风险）实时同步 autoPausedReason，不重复触发 AutoPause；
 * 2. GuardConfig.safeOverheatTempC 钳制非法阈值并在 AutoPause 摘要中与生效阈值一致；
 * 3. BatteryThermalSample 支持 0.0°C 有效低温（<0 视为未知）及 fromRawExtras 越界电量安全钳制；
 * 4. ScriptNotificationIdAllocator 在高并发与超大容量下严格隔离常驻区/保护告警/消息环形区/定时结果区，杜绝碰撞。
 */
class BatteryThermalAndNotifierHardeningTest {

    @Test
    fun `auto paused reason escalates and transitions accurately without re-emitting pause`() {
        val guard = BatteryThermalGuard()
        val config = GuardConfig(enabled = true, lowBatteryPercent = 15, overheatTempC = 45)

        // 1. 低电量触发自动暂停
        val first = guard.evaluate(
            config = config,
            sample = BatteryThermalSample(batteryPercent = 12, isCharging = false, tempTenthsC = 350),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
            nowMs = 1_000L,
        )
        assertTrue(first is GuardDecision.AutoPause)
        assertEquals(ProtectionReason.LOW_BATTERY, guard.autoPausedReason)
        assertEquals(1_000L, guard.latestSnapshot.lastUpdatedAtMs)

        // 2. 仍低电量且温度飙升至过热 -> 升级为双重原因，但不重复发送 AutoPause
        val escalated = guard.evaluate(
            config = config,
            sample = BatteryThermalSample(batteryPercent = 12, isCharging = false, tempTenthsC = 465),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
            nowMs = 2_000L,
        )
        assertEquals(GuardDecision.None, escalated)
        assertEquals(ProtectionReason.LOW_BATTERY_AND_OVERHEAT, guard.autoPausedReason)
        assertEquals(ProtectionReason.LOW_BATTERY_AND_OVERHEAT, guard.latestSnapshot.autoPausedReason)

        // 3. 插上快充但仍处于过热 -> 切换为纯 OVERHEAT，不能提前恢复
        val chargingButHot = guard.evaluate(
            config = config,
            sample = BatteryThermalSample(batteryPercent = 16, isCharging = true, tempTenthsC = 460),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
            nowMs = 3_000L,
        )
        assertEquals(GuardDecision.None, chargingButHot)
        assertEquals(ProtectionReason.OVERHEAT, guard.autoPausedReason)

        // 4. 降温至 42.0°C 回差以下且充电中 -> 自动恢复
        val resumed = guard.evaluate(
            config = config,
            sample = BatteryThermalSample(batteryPercent = 25, isCharging = true, tempTenthsC = 420),
            isAnyScriptRunning = true,
            isAnyScriptPaused = true,
            nowMs = 4_000L,
        )
        assertTrue(resumed is GuardDecision.AutoResume)
        assertNull(guard.autoPausedReason)
        assertEquals(4_000L, guard.latestSnapshot.lastUpdatedAtMs)
    }

    @Test
    fun `unclamped overheat threshold uses safeOverheatTempC in evaluation and summary`() {
        val guard = BatteryThermalGuard()
        val lowClampedConfig = GuardConfig(enabled = true, lowBatteryPercent = 1, overheatTempC = 10)
        assertEquals(GuardConfig.MIN_BATTERY_PERCENT, lowClampedConfig.safeBatteryPercent)
        assertEquals(GuardConfig.MIN_OVERHEAT_TEMP_C, lowClampedConfig.safeOverheatTempC)

        val decision = guard.evaluate(
            config = lowClampedConfig,
            sample = BatteryThermalSample(batteryPercent = 80, isCharging = true, tempTenthsC = 385),
            isAnyScriptRunning = true,
            isAnyScriptPaused = false,
            nowMs = 5_000L,
        )
        assertTrue(decision is GuardDecision.AutoPause)
        val summary = (decision as GuardDecision.AutoPause).summary
        assertTrue("Summary should report clamped 38°C, got: $summary", summary.contains("≥38°C"))
        assertFalse(summary.contains("≥10°C"))

        val highClampedConfig = GuardConfig(enabled = true, lowBatteryPercent = 99, overheatTempC = 999)
        assertEquals(GuardConfig.MAX_BATTERY_PERCENT, highClampedConfig.safeBatteryPercent)
        assertEquals(GuardConfig.MAX_OVERHEAT_TEMP_C, highClampedConfig.safeOverheatTempC)
    }

    @Test
    fun `battery thermal sample handles zero celsius and clamps out-of-range raw extras`() {
        val zeroC = BatteryThermalSample.fromRawExtras(level = 50, scale = 100, isCharging = false, tempTenthsC = 0)
        assertEquals(50, zeroC.batteryPercent)
        assertEquals(0.0, zeroC.temperatureC!!, 0.0001)

        val overHundred = BatteryThermalSample.fromRawExtras(level = 120, scale = 100, isCharging = true, tempTenthsC = 350)
        assertEquals(100, overHundred.batteryPercent)
        assertEquals(35.0, overHundred.temperatureC!!, 0.0001)

        val unknown = BatteryThermalSample.fromRawExtras(level = -1, scale = 0, isCharging = false, tempTenthsC = -10)
        assertEquals(-1, unknown.batteryPercent)
        assertNull(unknown.temperatureC)
    }

    @Test
    fun `notification id allocator isolates status protection message and schedule ranges under concurrency`() {
        val allocator = ScriptNotificationIdAllocator()

        // 1. 并发生成 2500 条 Lua 消息通知 ID，验证全部严格落在 [2000, 2999] 且不越界到 3000
        val threads = 8
        val perThread = 350
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val collected = java.util.Collections.synchronizedList(mutableListOf<Int>())
        try {
            repeat(threads) {
                pool.execute {
                    try {
                        repeat(perThread) {
                            collected += allocator.nextMessageId()
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertEquals(threads * perThread, collected.size)
        assertTrue(
            collected.all {
                it in ScriptNotificationIdAllocator.MESSAGE_NOTIFICATION_ID_BASE until
                    ScriptNotificationIdAllocator.SCHEDULE_RESULT_NOTIFICATION_ID_BASE
            }
        )

        // 2. 分配超过 1200 个瞬态脚本状态 ID，验证永不碰撞 PROTECTION_ALERT_NOTIFICATION_ID (1999)
        val active = mutableSetOf<String>()
        for (i in 0 until 1200) {
            val scriptId = "ephemeral_script_$i"
            active.clear()
            active.add(scriptId)
            val id = allocator.statusIdFor(scriptId, active)
            assertTrue(
                "Status ID $id out of bounds",
                id in ScriptNotificationIdAllocator.STATUS_NOTIFICATION_ID_BASE..ScriptNotificationIdAllocator.STATUS_NOTIFICATION_ID_MAX,
            )
            assertTrue(id != ScriptNotificationIdAllocator.PROTECTION_ALERT_NOTIFICATION_ID)
            // 同一个活跃脚本再次获取应复用相同 ID
            assertEquals(id, allocator.statusIdFor(scriptId, active))
        }

        // 3. 定时结果通知 ID 严格落在 [3000, 4023]
        for (i in 0 until 100) {
            val schedId = allocator.scheduleResultIdFor("sched_$i")
            assertTrue(schedId in 3000..4023)
        }
    }
}
