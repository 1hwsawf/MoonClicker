package com.xaxaxax.moonclicker.backend

import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong

/**
 * 单通道探测状态。
 */
data class ChannelProbeState(
    val mode: WorkMode,
    val healthy: Boolean,
    val detail: String = "",
    val lastCheckedAtMs: Long = 0L,
)

/**
 * 注入通道健康与降级/恢复快照（供 UI、Service 与 MCP 统一读取）。
 */
data class ChannelHealthSnapshot(
    val preferredMode: WorkMode,
    val activeMode: WorkMode,
    val isDegraded: Boolean,
    val heartbeatRunning: Boolean,
    val consecutiveFailures: Int,
    val failoverCount: Int,
    val recoveryCount: Int,
    val lastProbeAtMs: Long,
    val lastEvent: String,
    val channelStates: Map<WorkMode, ChannelProbeState>,
)

/**
 * 单次探测与恢复动作枚举。
 */
enum class ChannelRecoveryAction {
    HEALTHY,
    RECONNECTED,
    DEGRADED_FAILOVER,
    FAILBACK_RESTORED,
    ALL_UNAVAILABLE,
}

data class ChannelRecoveryResult(
    val action: ChannelRecoveryAction,
    val previousMode: WorkMode,
    val activeMode: WorkMode,
    val detail: String,
    val snapshot: ChannelHealthSnapshot,
)

/**
 * 抽象通道探测与切换端口，便于在 JVM 契约测试中无 Android/Binder 依赖确定性仿真。
 */
interface ChannelProbePort {
    fun currentPreferredMode(): WorkMode
    suspend fun isChannelHealthy(mode: WorkMode): Boolean
    suspend fun reconnectChannel(mode: WorkMode): Boolean
    suspend fun activateChannel(mode: WorkMode)
    fun channelDetail(mode: WorkMode): String? = null
}

/**
 * 注入通道故障自动降级与无感恢复控制器（AUD-A2 / M2-0）：
 *
 * - **生命周期对称**：提供成对的 [startHeartbeat] / [stopHeartbeat]，按需启动/释放协程并带代次防 ABA 竞态。
 * - **优先原地重连**：首选通道异常时先尝试原地重连，连续失败达到阈值（或显式允许降级）后按确定性回退链切换可用通道。
 * - **原子切换校验**：[ChannelProbePort.activateChannel] 抛出异常时绝不虚假更新激活状态，降级时继续探测后续候选项。
 * - **无感回切（Failback）**：处于降级态时心跳持续探测首选通道，一旦恢复健康即自动切回首选通道。
 * - **默认落盘可观测**：所有降级、重连、恢复、切换异常与全通道不可用事件均自动写入 [PersistentLogStore]。
 */
class ChannelFailoverController(
    private val scope: CoroutineScope,
    private val port: ChannelProbePort,
    private val logStore: PersistentLogStore? = null,
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val safeFailureThreshold = failureThreshold.coerceAtLeast(1)
    private val probeMutex = Mutex()
    private val heartbeatGeneration = AtomicLong(0L)
    private var heartbeatJob: Job? = null

    private val initialMode = runCatching { port.currentPreferredMode() }
        .onFailure { Timber.w(it, "ChannelFailoverController initial currentPreferredMode() failed") }
        .getOrDefault(WorkMode.SHIZUKU)
    private val _stateFlow = MutableStateFlow(
        ChannelHealthSnapshot(
            preferredMode = initialMode,
            activeMode = initialMode,
            isDegraded = false,
            heartbeatRunning = false,
            consecutiveFailures = 0,
            failoverCount = 0,
            recoveryCount = 0,
            lastProbeAtMs = 0L,
            lastEvent = "init",
            channelStates = WorkMode.entries.associateWith {
                ChannelProbeState(mode = it, healthy = false, detail = "unprobed", lastCheckedAtMs = 0L)
            },
        ),
    )
    val stateFlow: StateFlow<ChannelHealthSnapshot> = _stateFlow.asStateFlow()

    val currentSnapshot: ChannelHealthSnapshot
        get() = _stateFlow.value

    /** 用户显式切换首选模式时同步重置降级标记。 */
    fun onPreferredModeChanged(newPreferred: WorkMode) {
        val prev = _stateFlow.value
        if (prev.preferredMode == newPreferred && prev.activeMode == newPreferred && !prev.isDegraded) return
        val now = clock()
        _stateFlow.value = prev.copy(
            preferredMode = newPreferred,
            activeMode = newPreferred,
            isDegraded = false,
            consecutiveFailures = 0,
            lastEvent = "preferred_changed:${newPreferred.name}",
            lastProbeAtMs = now,
        )
        safeAppendLog("首选通道已切换为 ${newPreferred.name}", now)
    }

    private fun safeAppendLog(message: String, nowMs: Long) {
        runCatching {
            logStore?.appendSystem(CHANNEL_LOG_ID, "CHANNEL", message, nowMs)
        }.onFailure {
            Timber.w(it, "ChannelFailoverController failed to append persistent log")
        }
    }

    /** 启动周期性健康心跳探测（幂等，若已在运行则直接返回；通过代次防止旧协程退出误清状态）。 */
    @Synchronized
    fun startHeartbeat(intervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS) {
        val safeInterval = intervalMs.coerceAtLeast(MIN_HEARTBEAT_INTERVAL_MS)
        if (heartbeatJob?.isActive == true) return
        val gen = heartbeatGeneration.incrementAndGet()
        _stateFlow.value = _stateFlow.value.copy(heartbeatRunning = true)
        heartbeatJob = scope.launch {
            try {
                while (isActive) {
                    delay(safeInterval)
                    try {
                        probeAndRecover(trigger = "heartbeat", allowFailover = false)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Timber.w(t, "ChannelFailoverController heartbeat probe failed")
                    }
                }
            } finally {
                if (heartbeatGeneration.get() == gen) {
                    _stateFlow.value = _stateFlow.value.copy(heartbeatRunning = false)
                }
            }
        }
    }

    /** 停止健康心跳探测（与 [startHeartbeat] 严格对称）。 */
    @Synchronized
    fun stopHeartbeat() {
        heartbeatGeneration.incrementAndGet()
        heartbeatJob?.cancel()
        heartbeatJob = null
        _stateFlow.value = _stateFlow.value.copy(heartbeatRunning = false)
    }

    /**
     * 执行一次完整的健康探测、原地重连、自动降级或无感回切闭环。
     *
     * @param trigger 触发来源（heartbeat / binder_dead / service_call_failure / mcp / manual）
     * @param allowFailover 为 true 时，首选通道原地重连失败后立即降级，无需等待达到连续失败阈值。
     */
    suspend fun probeAndRecover(
        trigger: String = "manual",
        allowFailover: Boolean = true,
    ): ChannelRecoveryResult = probeMutex.withLock {
        val now = clock()
        val prev = _stateFlow.value
        val preferred = runCatching { port.currentPreferredMode() }
            .onFailure { Timber.w(it, "ChannelFailoverController currentPreferredMode() failed; keeping %s", prev.preferredMode) }
            .getOrDefault(prev.preferredMode)
        val activeBefore = if (prev.preferredMode != preferred) preferred else prev.activeMode
        val states = prev.channelStates.toMutableMap()

        suspend fun check(mode: WorkMode): Boolean {
            val ok = try {
                port.isChannelHealthy(mode)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "ChannelFailoverController isChannelHealthy(%s) threw", mode.name)
                false
            }
            val extra = runCatching { port.channelDetail(mode) }.getOrNull()?.takeIf { it.isNotBlank() }
            states[mode] = ChannelProbeState(
                mode = mode,
                healthy = ok,
                detail = extra ?: if (ok) "ok" else "unhealthy",
                lastCheckedAtMs = now,
            )
            return ok
        }

        suspend fun safeReconnect(mode: WorkMode): Boolean = try {
            port.reconnectChannel(mode)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "ChannelFailoverController reconnectChannel(%s) threw", mode.name)
            false
        }

        suspend fun safeActivate(mode: WorkMode, phase: String): Boolean = try {
            port.activateChannel(mode)
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "ChannelFailoverController activateChannel(%s) failed during %s", mode.name, phase)
            states[mode] = ChannelProbeState(
                mode = mode,
                healthy = false,
                detail = "activate_failed:${t.message ?: t.javaClass.simpleName}",
                lastCheckedAtMs = now,
            )
            safeAppendLog("切换通道 ${mode.name} 失败（phase=$phase, trigger=$trigger）：${t.message ?: t.javaClass.simpleName}", now)
            false
        }

        // 1. 若当前处于降级模式，优先检查首选通道是否已恢复（无感回切）
        if (activeBefore != preferred) {
            val preferredOk = check(preferred)
            if (preferredOk && safeActivate(preferred, phase = "failback")) {
                val updated = prev.copy(
                    preferredMode = preferred,
                    activeMode = preferred,
                    isDegraded = false,
                    consecutiveFailures = 0,
                    recoveryCount = prev.recoveryCount + 1,
                    lastProbeAtMs = now,
                    lastEvent = "failback:${activeBefore.name}->${preferred.name} ($trigger)",
                    channelStates = states,
                )
                _stateFlow.value = updated
                safeAppendLog("首选通道 ${preferred.name} 已恢复，自动从 ${activeBefore.name} 无感回切（trigger=$trigger）", now)
                return@withLock ChannelRecoveryResult(
                    action = ChannelRecoveryAction.FAILBACK_RESTORED,
                    previousMode = activeBefore,
                    activeMode = preferred,
                    detail = "已从降级通道 ${activeBefore.name} 自动恢复至首选通道 ${preferred.name}",
                    snapshot = updated,
                )
            }
        }

        // 2. 探测当前激活通道
        if (check(activeBefore)) {
            val updated = prev.copy(
                preferredMode = preferred,
                activeMode = activeBefore,
                isDegraded = activeBefore != preferred,
                consecutiveFailures = 0,
                lastProbeAtMs = now,
                lastEvent = "healthy:${activeBefore.name} ($trigger)",
                channelStates = states,
            )
            _stateFlow.value = updated
            return@withLock ChannelRecoveryResult(
                action = ChannelRecoveryAction.HEALTHY,
                previousMode = activeBefore,
                activeMode = activeBefore,
                detail = "当前通道 ${activeBefore.name} 运行健康",
                snapshot = updated,
            )
        }

        // 3. 当前通道不健康：先尝试原地重连
        val reconnected = safeReconnect(activeBefore)
        if (reconnected && check(activeBefore)) {
            val updated = prev.copy(
                preferredMode = preferred,
                activeMode = activeBefore,
                isDegraded = activeBefore != preferred,
                consecutiveFailures = 0,
                recoveryCount = prev.recoveryCount + 1,
                lastProbeAtMs = now,
                lastEvent = "reconnected:${activeBefore.name} ($trigger)",
                channelStates = states,
            )
            _stateFlow.value = updated
            safeAppendLog("通道 ${activeBefore.name} 原地重连成功（trigger=$trigger）", now)
            return@withLock ChannelRecoveryResult(
                action = ChannelRecoveryAction.RECONNECTED,
                previousMode = activeBefore,
                activeMode = activeBefore,
                detail = "通道 ${activeBefore.name} 原地重连成功",
                snapshot = updated,
            )
        }

        val nextFailures = prev.consecutiveFailures + 1
        val shouldFailover = allowFailover || nextFailures >= safeFailureThreshold

        // 4. 按确定性回退链寻找可用替代通道；若 activateChannel 失败则跳过并尝试下一候选
        if (shouldFailover) {
            for (candidate in fallbackOrderFor(activeBefore, preferred)) {
                val candidateReady = check(candidate) ||
                    (safeReconnect(candidate) && check(candidate))
                if (candidateReady && safeActivate(candidate, phase = "failover")) {
                    val degraded = candidate != preferred
                    val updated = prev.copy(
                        preferredMode = preferred,
                        activeMode = candidate,
                        isDegraded = degraded,
                        consecutiveFailures = 0,
                        failoverCount = if (degraded) prev.failoverCount + 1 else prev.failoverCount,
                        recoveryCount = if (!degraded) prev.recoveryCount + 1 else prev.recoveryCount,
                        lastProbeAtMs = now,
                        lastEvent = "failover:${activeBefore.name}->${candidate.name} ($trigger)",
                        channelStates = states,
                    )
                    _stateFlow.value = updated
                    safeAppendLog("通道 ${activeBefore.name} 异常，已自动降级切换至 ${candidate.name}（trigger=$trigger）", now)
                    return@withLock ChannelRecoveryResult(
                        action = ChannelRecoveryAction.DEGRADED_FAILOVER,
                        previousMode = activeBefore,
                        activeMode = candidate,
                        detail = "通道 ${activeBefore.name} 不可用，已自动切换至 ${candidate.name}",
                        snapshot = updated,
                    )
                }
            }
        }

        // 5. 未达到降级阈值或所有备选通道均不可用
        val updated = prev.copy(
            preferredMode = preferred,
            activeMode = activeBefore,
            isDegraded = activeBefore != preferred,
            consecutiveFailures = nextFailures,
            lastProbeAtMs = now,
            lastEvent = "unavailable:${activeBefore.name} ($trigger, failures=$nextFailures)",
            channelStates = states,
        )
        _stateFlow.value = updated
        safeAppendLog("通道 ${activeBefore.name} 探测失败（连续失败 $nextFailures 次，trigger=$trigger），暂无可用降级通道", now)
        ChannelRecoveryResult(
            action = ChannelRecoveryAction.ALL_UNAVAILABLE,
            previousMode = activeBefore,
            activeMode = activeBefore,
            detail = "所有注入通道当前均不可用（连续失败 $nextFailures 次）",
            snapshot = updated,
        )
    }

    companion object {
        const val CHANNEL_LOG_ID = "_system_channel"
        const val DEFAULT_FAILURE_THRESHOLD = 2
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 15_000L
        const val MIN_HEARTBEAT_INTERVAL_MS = 1_000L

        /** 确定性降级顺序：优先回归 preferred，其次按 SHIZUKU -> ROOT -> ACCESSIBILITY 依次尝试。 */
        fun fallbackOrderFor(current: WorkMode, preferred: WorkMode): List<WorkMode> {
            val base = when (current) {
                WorkMode.SHIZUKU -> listOf(WorkMode.WIRELESS_ADB, WorkMode.ROOT, WorkMode.ACCESSIBILITY)
                WorkMode.WIRELESS_ADB -> listOf(WorkMode.SHIZUKU, WorkMode.ROOT, WorkMode.ACCESSIBILITY)
                WorkMode.ROOT -> listOf(WorkMode.SHIZUKU, WorkMode.WIRELESS_ADB, WorkMode.ACCESSIBILITY)
                WorkMode.ACCESSIBILITY -> listOf(WorkMode.WIRELESS_ADB, WorkMode.SHIZUKU, WorkMode.ROOT)
            }
            return buildList {
                if (preferred != current) add(preferred)
                for (m in base) {
                    if (m != current && m !in this) add(m)
                }
            }
        }
    }
}
