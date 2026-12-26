package com.xaxaxax.moonclicker.service

import java.util.concurrent.ConcurrentHashMap
import timber.log.Timber

/**
 * GLES 分发器低功耗休眠状态。
 */
enum class GlesPowerState {
    /** 有活跃消费者，按目标帧率正常渲染。 */
    ACTIVE,

    /** 消费者已全部断开，处于宽限期倒计时（避免短暂重连抖动）。 */
    IDLE_PENDING,

    /** 无活跃消费者且超过宽限期，进入低功耗休眠（降至 1 FPS 并暂停无效旋转同步）。 */
    SLEEPING,

    /** 有活跃消费者但处于息屏挂机/静态画面节流态，维持极低帧率省电。 */
    AFK_LOW_POWER,
}

/**
 * 单个显示器的 GLES 低功耗运行指标快照。
 */
data class GlesPowerMetrics(
    val displayId: Int,
    val state: GlesPowerState,
    val activeConsumers: Int,
    val afkLowPower: Boolean,
    val sleepEntries: Long,
    val wakeups: Long,
    val totalSleepDurationMs: Long,
)

/**
 * M1-10 `GlesDistributor` 空闲低功耗休眠状态机（纯 JVM 可测，无 Android 运行时强依赖）。
 *
 * 生命周期对称契约：
 * - [onDisplayRegistered] <-> [onDisplayUnregistered] / [clearAll]（注销时立即取消待执行定时器并清理状态）
 * - [onConsumerAttached] <-> [onConsumerDetached]（最后一个消费者断开后经宽限期进入 [GlesPowerState.SLEEPING]；
 *   任意消费者接入时同步取消定时器并立即唤醒至活跃态）
 * - [setAfkLowPower] `true` <-> `false`（息屏挂机/静态画面节流对称进入与恢复）
 */
class GlesIdleSleepController(
    private val idleGraceMs: Long = DEFAULT_IDLE_GRACE_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val scheduleDelayed: (delayMs: Long, task: Runnable) -> (() -> Unit) = { _, task ->
        task.run()
        val noop: () -> Unit = {}
        noop
    },
    private val onEnterIdleSleep: (displayId: Int) -> Unit = {},
    private val onEnterAfkLowPower: (displayId: Int) -> Unit = {},
    private val onWakeFromIdle: (displayId: Int) -> Unit = {},
) {
    private class DisplayEntry(
        val displayId: Int,
        val consumers: MutableSet<Int> = LinkedHashSet(),
        var state: GlesPowerState = GlesPowerState.IDLE_PENDING,
        var afkLowPower: Boolean = false,
        var pendingCancel: (() -> Unit)? = null,
        var sleepStartedAtMs: Long? = null,
        var sleepEntries: Long = 0L,
        var wakeups: Long = 0L,
        var totalSleepDurationMs: Long = 0L,
        var generation: Long = 0L,
    )

    private val entries = ConcurrentHashMap<Int, DisplayEntry>()
    private val lock = Any()

    fun onDisplayRegistered(displayId: Int) {
        synchronized(lock) {
            cancelPendingLocked(entries.remove(displayId))
            val entry = DisplayEntry(displayId = displayId, state = GlesPowerState.IDLE_PENDING)
            entries[displayId] = entry
            scheduleIdleSleepLocked(entry)
        }
    }

    fun onDisplayUnregistered(displayId: Int) {
        synchronized(lock) {
            val entry = entries.remove(displayId) ?: return
            cancelPendingLocked(entry)
            finalizeSleepDurationLocked(entry)
        }
    }

    /**
     * 对称清空所有已登记显示器并取消其待执行休眠定时器。
     */
    fun clearAll(): Int {
        synchronized(lock) {
            val snapshot = entries.values.toList()
            entries.clear()
            snapshot.forEach { entry ->
                cancelPendingLocked(entry)
                finalizeSleepDurationLocked(entry)
            }
            return snapshot.size
        }
    }

    fun onConsumerAttached(displayId: Int, handle: Int) {
        var callbackName: String? = null
        var callback: (() -> Unit)? = null
        synchronized(lock) {
            val entry = entries.computeIfAbsent(displayId) { DisplayEntry(it) }
            entry.consumers.add(handle)
            cancelPendingLocked(entry)
            val prevState = entry.state
            if (prevState == GlesPowerState.SLEEPING) {
                finalizeSleepDurationLocked(entry)
                entry.wakeups += 1L
                if (entry.afkLowPower) {
                    entry.state = GlesPowerState.AFK_LOW_POWER
                    callbackName = "onEnterAfkLowPower"
                    callback = { onEnterAfkLowPower(displayId) }
                } else {
                    entry.state = GlesPowerState.ACTIVE
                    callbackName = "onWakeFromIdle"
                    callback = { onWakeFromIdle(displayId) }
                }
            } else if (prevState == GlesPowerState.IDLE_PENDING) {
                if (entry.afkLowPower) {
                    entry.state = GlesPowerState.AFK_LOW_POWER
                    callbackName = "onEnterAfkLowPower"
                    callback = { onEnterAfkLowPower(displayId) }
                } else {
                    entry.state = GlesPowerState.ACTIVE
                }
            }
        }
        callback?.let { invokeCallbackSafely(callbackName ?: "callback", displayId, it) }
    }

    fun onConsumerDetached(displayId: Int, handle: Int) {
        synchronized(lock) {
            val entry = entries[displayId] ?: return
            if (!entry.consumers.remove(handle)) return
            if (entry.consumers.isEmpty() && entry.state != GlesPowerState.SLEEPING) {
                entry.state = GlesPowerState.IDLE_PENDING
                scheduleIdleSleepLocked(entry)
            }
        }
    }

    /**
     * 对称开关息屏挂机/静态画面低功耗节流态。
     */
    fun setAfkLowPower(displayId: Int, enabled: Boolean): Boolean {
        var callbackName: String? = null
        var callback: (() -> Unit)? = null
        synchronized(lock) {
            val entry = entries[displayId] ?: return false
            if (entry.afkLowPower == enabled) return true
            entry.afkLowPower = enabled
            if (entry.consumers.isNotEmpty()) {
                if (enabled) {
                    entry.state = GlesPowerState.AFK_LOW_POWER
                    callbackName = "onEnterAfkLowPower"
                    callback = { onEnterAfkLowPower(displayId) }
                } else {
                    entry.state = GlesPowerState.ACTIVE
                    callbackName = "onWakeFromIdle"
                    callback = { onWakeFromIdle(displayId) }
                }
            }
        }
        callback?.let { invokeCallbackSafely(callbackName ?: "callback", displayId, it) }
        return true
    }

    /**
     * 主动唤醒指定显示器（例如外部预览或脚本即将接管前预热）。
     */
    fun wakeDisplay(displayId: Int): Boolean {
        var callbackName: String? = null
        var callback: (() -> Unit)? = null
        synchronized(lock) {
            val entry = entries[displayId] ?: return false
            cancelPendingLocked(entry)
            if (entry.state == GlesPowerState.SLEEPING) {
                finalizeSleepDurationLocked(entry)
                entry.wakeups += 1L
                entry.state = if (entry.consumers.isEmpty()) {
                    GlesPowerState.IDLE_PENDING
                } else if (entry.afkLowPower) {
                    GlesPowerState.AFK_LOW_POWER
                } else {
                    GlesPowerState.ACTIVE
                }
                if (entry.state == GlesPowerState.AFK_LOW_POWER) {
                    callbackName = "onEnterAfkLowPower"
                    callback = { onEnterAfkLowPower(displayId) }
                } else {
                    callbackName = "onWakeFromIdle"
                    callback = { onWakeFromIdle(displayId) }
                }
                if (entry.consumers.isEmpty()) {
                    scheduleIdleSleepLocked(entry)
                }
            }
        }
        callback?.let { invokeCallbackSafely(callbackName ?: "callback", displayId, it) }
        return true
    }

    fun isSleeping(displayId: Int): Boolean = synchronized(lock) {
        entries[displayId]?.state == GlesPowerState.SLEEPING
    }

    fun stateOf(displayId: Int): GlesPowerState? = synchronized(lock) {
        entries[displayId]?.state
    }

    fun activeConsumerCount(displayId: Int): Int = synchronized(lock) {
        entries[displayId]?.consumers?.size ?: 0
    }

    fun metricsOf(displayId: Int): GlesPowerMetrics? = synchronized(lock) {
        entries[displayId]?.toMetricsLocked()
    }

    fun allMetrics(): List<GlesPowerMetrics> = synchronized(lock) {
        entries.values.sortedBy { it.displayId }.map { it.toMetricsLocked() }
    }

    private fun scheduleIdleSleepLocked(entry: DisplayEntry) {
        cancelPendingLocked(entry)
        val expectedGen = ++entry.generation
        val delay = idleGraceMs.coerceAtLeast(0L)
        entry.pendingCancel = try {
            scheduleDelayed(delay, Runnable {
                var shouldSleep = false
                synchronized(lock) {
                    val current = entries[entry.displayId]
                    if (current === entry && current.generation == expectedGen && current.consumers.isEmpty()) {
                        current.pendingCancel = null
                        if (current.state != GlesPowerState.SLEEPING) {
                            current.state = GlesPowerState.SLEEPING
                            current.sleepStartedAtMs = nowMs()
                            current.sleepEntries += 1L
                            shouldSleep = true
                        }
                    }
                }
                if (shouldSleep) {
                    invokeCallbackSafely("onEnterIdleSleep", entry.displayId) {
                        onEnterIdleSleep(entry.displayId)
                    }
                }
            })
        } catch (t: Throwable) {
            Timber.w(t, "GlesIdleSleepController: scheduleDelayed failed for display#%d", entry.displayId)
            null
        }
    }

    private fun cancelPendingLocked(entry: DisplayEntry?) {
        if (entry == null) return
        entry.generation += 1L
        val cancel = entry.pendingCancel
        entry.pendingCancel = null
        if (cancel != null) {
            try {
                cancel.invoke()
            } catch (t: Throwable) {
                Timber.w(t, "GlesIdleSleepController: cancelPending failed for display#%d", entry.displayId)
            }
        }
    }

    private fun invokeCallbackSafely(name: String, displayId: Int, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Timber.w(t, "GlesIdleSleepController: %s failed for display#%d", name, displayId)
        }
    }

    private fun finalizeSleepDurationLocked(entry: DisplayEntry) {
        val startedAt = entry.sleepStartedAtMs ?: return
        val elapsed = (nowMs() - startedAt).coerceAtLeast(0L)
        entry.totalSleepDurationMs += elapsed
        entry.sleepStartedAtMs = null
    }

    private fun DisplayEntry.toMetricsLocked(): GlesPowerMetrics {
        val liveSleepMs = sleepStartedAtMs?.let { (nowMs() - it).coerceAtLeast(0L) } ?: 0L
        return GlesPowerMetrics(
            displayId = displayId,
            state = state,
            activeConsumers = consumers.size,
            afkLowPower = afkLowPower,
            sleepEntries = sleepEntries,
            wakeups = wakeups,
            totalSleepDurationMs = totalSleepDurationMs + liveSleepMs,
        )
    }

    companion object {
        const val DEFAULT_IDLE_GRACE_MS = 3_000L
        const val IDLE_SLEEP_FPS = 1f
        const val AFK_LOW_POWER_FPS = 2f
    }
}
