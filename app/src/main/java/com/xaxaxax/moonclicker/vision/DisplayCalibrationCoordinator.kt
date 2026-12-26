package com.xaxaxax.moonclicker.vision

import android.content.Context
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.TemplateRoi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import kotlin.math.roundToInt

/**
 * 虚拟屏/实体屏旋转或分辨率变更后的一次坐标自校准事件记录（支持 JSONL 持久化）。
 */
@Serializable
data class DisplayCalibrationEvent(
    val displayId: Int,
    val previousLogicalWidth: Int,
    val previousLogicalHeight: Int,
    val previousRotation: Int,
    val currentLogicalWidth: Int,
    val currentLogicalHeight: Int,
    val currentRotation: Int,
    val rotationDeltaQuarterTurns: Int,
    val scaleX: Double,
    val scaleY: Double,
    val orientationChanged: Boolean,
    val resolutionChanged: Boolean,
    val notifiedScriptIds: List<String> = emptyList(),
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * 单个显示器的活跃坐标校准状态。
 * - [baseline] 为脚本启动或上次显式重置时的参考几何；
 * - [current] 为最新同步的实时几何；
 * - 任一逻辑点或模板 ROI 均可通过 [DisplayCalibrationCoordinator.recalibratePoint] / [recalibrateRoi]
 *   从 [baseline] 自动投影至 [current]。
 */
data class DisplayCalibrationState(
    val displayId: Int,
    val baseline: DisplayGeometrySnapshot,
    val current: DisplayGeometrySnapshot,
    val calibrationCount: Int = 0,
    val lastEvent: DisplayCalibrationEvent? = null,
) {
    val rotationDeltaQuarterTurns: Int
        get() = DisplayCoordinateGeometry.normalizeQuarterTurns(
            current.normalizedRotation - baseline.normalizedRotation,
        )

    val scaleX: Double
        get() = if (baseline.logicalWidth > 0) {
            current.logicalWidth.toDouble() / baseline.logicalWidth.toDouble()
        } else 1.0

    val scaleY: Double
        get() = if (baseline.logicalHeight > 0) {
            current.logicalHeight.toDouble() / baseline.logicalHeight.toDouble()
        } else 1.0
}

/**
 * M2-5 虚拟屏旋转/分辨率变更坐标自校准协调器。
 *
 * 职责与四道门禁保障：
 * 1. **生命周期对称**：`registerDisplay` ↔ `unregisterDisplay`，`resetBaseline` 重置基线，`clearHistory` 清空历史；
 * 2. **实时同步与脚本通知**：检测到旋转或逻辑尺寸变化时去重防抖，同步更新 [states]、广播 [events] 并将
 *    `[CALIBRATION]` 校准事件落盘至对应运行中脚本的 [PersistentLogStore]；
 * 3. **持久化可观测**：校准事件以 JSONL 追加落盘至 `display_calibration_events.jsonl`（滚动保留最近 100 条），
 *    跨进程重启可查；
 * 4. **纯 JVM 可测**：零 Android Framework 强依赖，支持端到端单元测试覆盖边界条件。
 */
class DisplayCalibrationCoordinator(
    private val historyFile: File?,
    private val logStore: PersistentLogStore? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _states = MutableStateFlow<Map<Int, DisplayCalibrationState>>(emptyMap())
    val states: StateFlow<Map<Int, DisplayCalibrationState>> = _states.asStateFlow()

    private val _events = MutableSharedFlow<DisplayCalibrationEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<DisplayCalibrationEvent> = _events.asSharedFlow()

    /** 注册或刷新显示器的基线几何（脚本启动时调用）。 */
    fun registerDisplay(displayId: Int, snapshot: DisplayGeometrySnapshot): DisplayCalibrationState? {
        if (snapshot.surfaceWidth <= 0 || snapshot.surfaceHeight <= 0) return null
        val normalized = snapshot.copy(rotation = snapshot.normalizedRotation)
        synchronized(lock) {
            val existing = _states.value[displayId]
            val state = if (existing == null) {
                DisplayCalibrationState(
                    displayId = displayId,
                    baseline = normalized,
                    current = normalized,
                )
            } else {
                existing.copy(current = normalized)
            }
            _states.update { it + (displayId to state) }
            return state
        }
    }

    /** 对称注销不再有活跃脚本的显示器校准状态。 */
    fun unregisterDisplay(displayId: Int) {
        synchronized(lock) {
            _states.update { it - displayId }
        }
    }

    /** 将指定显示器的参考基线重置为当前实时几何（清零累计偏移）。 */
    fun resetBaseline(displayId: Int): DisplayCalibrationState? {
        synchronized(lock) {
            val existing = _states.value[displayId] ?: return null
            val reset = existing.copy(baseline = existing.current)
            _states.update { it + (displayId to reset) }
            return reset
        }
    }

    fun stateFor(displayId: Int): DisplayCalibrationState? = _states.value[displayId]

    /**
     * 当 `DisplayManager.DisplayListener` 或虚拟屏 `resize` 产生新几何时调用：
     * - 若尺寸与旋转均未变化，静默跳过（幂等去重）；
     * - 若发生旋转或逻辑分辨率变更，更新状态、落盘事件并通知所有运行在该屏上的脚本。
     */
    fun onDisplayChanged(
        displayId: Int,
        newSnapshot: DisplayGeometrySnapshot,
        affectedScriptIds: List<String> = emptyList(),
    ): DisplayCalibrationEvent? {
        if (newSnapshot.surfaceWidth <= 0 || newSnapshot.surfaceHeight <= 0) return null
        val normalized = newSnapshot.copy(rotation = newSnapshot.normalizedRotation)

        val event: DisplayCalibrationEvent
        synchronized(lock) {
            val existing = _states.value[displayId]
            if (existing == null) {
                val initState = DisplayCalibrationState(
                    displayId = displayId,
                    baseline = normalized,
                    current = normalized,
                )
                _states.update { it + (displayId to initState) }
                return null
            }

            val prev = existing.current
            val rotationDelta = DisplayCoordinateGeometry.normalizeQuarterTurns(
                normalized.normalizedRotation - prev.normalizedRotation,
            )
            val resolutionChanged =
                normalized.logicalWidth != prev.logicalWidth ||
                    normalized.logicalHeight != prev.logicalHeight
            val orientationChanged = prev.isLandscape != normalized.isLandscape || rotationDelta != 0

            if (!resolutionChanged && rotationDelta == 0 && normalized.densityDpi == prev.densityDpi) {
                return null
            }

            val sx = if (prev.logicalWidth > 0) {
                normalized.logicalWidth.toDouble() / prev.logicalWidth.toDouble()
            } else 1.0
            val sy = if (prev.logicalHeight > 0) {
                normalized.logicalHeight.toDouble() / prev.logicalHeight.toDouble()
            } else 1.0

            val uniqueScripts = affectedScriptIds.distinct()
            event = DisplayCalibrationEvent(
                displayId = displayId,
                previousLogicalWidth = prev.logicalWidth,
                previousLogicalHeight = prev.logicalHeight,
                previousRotation = prev.normalizedRotation,
                currentLogicalWidth = normalized.logicalWidth,
                currentLogicalHeight = normalized.logicalHeight,
                currentRotation = normalized.normalizedRotation,
                rotationDeltaQuarterTurns = rotationDelta,
                scaleX = sx,
                scaleY = sy,
                orientationChanged = orientationChanged,
                resolutionChanged = resolutionChanged,
                notifiedScriptIds = uniqueScripts,
                timestampMs = clock(),
            )

            val updated = existing.copy(
                current = normalized,
                calibrationCount = existing.calibrationCount + 1,
                lastEvent = event,
            )
            _states.update { it + (displayId to updated) }
            persistEventLocked(event)
        }

        _events.tryEmit(event)
        notifyRunningScripts(event)
        return event
    }

    /**
     * 将基线坐标系中的点 `(x, y)` 自动校准到指定显示器的当前实时逻辑坐标系：
     * 先按旋转增量做 90° 整数倍精确旋转，再按分辨率缩放比例投影并裁剪至边界。
     */
    fun recalibratePoint(displayId: Int, x: Int, y: Int): LogicalPoint {
        val state = _states.value[displayId] ?: return LogicalPoint(x, y)
        val base = state.baseline
        val cur = state.current
        if (base.logicalWidth <= 0 || base.logicalHeight <= 0 || cur.logicalWidth <= 0 || cur.logicalHeight <= 0) {
            return LogicalPoint(x, y)
        }
        val delta = state.rotationDeltaQuarterTurns
        val rotated = DisplayCoordinateGeometry.rotatePoint(
            x = x.coerceIn(0, base.logicalWidth - 1),
            y = y.coerceIn(0, base.logicalHeight - 1),
            width = base.logicalWidth,
            height = base.logicalHeight,
            deltaQuarterTurns = delta,
        )
        val rotatedW = if (delta == 1 || delta == 3) base.logicalHeight else base.logicalWidth
        val rotatedH = if (delta == 1 || delta == 3) base.logicalWidth else base.logicalHeight
        val mappedX = (rotated.x.toDouble() * cur.logicalWidth / rotatedW)
            .roundToInt()
            .coerceIn(0, cur.logicalWidth - 1)
        val mappedY = (rotated.y.toDouble() * cur.logicalHeight / rotatedH)
            .roundToInt()
            .coerceIn(0, cur.logicalHeight - 1)
        return LogicalPoint(mappedX, mappedY)
    }

    /**
     * 将基线坐标系中的模板 ROI 自动校准到指定显示器的当前实时逻辑坐标系。
     */
    fun recalibrateRoi(displayId: Int, roi: TemplateRoi): TemplateRoi? {
        val state = _states.value[displayId] ?: return roi
        val base = state.baseline
        val cur = state.current
        if (base.logicalWidth <= 0 || base.logicalHeight <= 0 || cur.logicalWidth <= 0 || cur.logicalHeight <= 0) {
            return null
        }
        if (roi.w <= 0 || roi.h <= 0) return null
        val clampedBase = DisplayCoordinateGeometry.clampRoi(roi, base.logicalWidth, base.logicalHeight) ?: return null
        val delta = state.rotationDeltaQuarterTurns
        val rotated = DisplayCoordinateGeometry.rotateRoi(
            roi = clampedBase,
            width = base.logicalWidth,
            height = base.logicalHeight,
            deltaQuarterTurns = delta,
        )
        val rotatedW = if (delta == 1 || delta == 3) base.logicalHeight else base.logicalWidth
        val rotatedH = if (delta == 1 || delta == 3) base.logicalWidth else base.logicalHeight
        return DisplayCoordinateGeometry.scaleRoi(
            roi = rotated,
            fromWidth = rotatedW,
            fromHeight = rotatedH,
            toWidth = cur.logicalWidth,
            toHeight = cur.logicalHeight,
        )
    }

    /** 读取最近落盘的坐标校准历史事件（最新在前）。 */
    fun readHistory(limit: Int = 50): List<DisplayCalibrationEvent> {
        val file = historyFile ?: return emptyList()
        synchronized(lock) {
            if (!file.isFile) return emptyList()
            val lines = runCatching { file.readLines(Charsets.UTF_8) }
                .onFailure { Timber.w(it, "Failed to read calibration history from %s", file.name) }
                .getOrElse { emptyList() }
            return lines.asReversed()
                .mapNotNull { line ->
                    if (line.isBlank()) null
                    else runCatching { json.decodeFromString<DisplayCalibrationEvent>(line) }.getOrNull()
                }
                .take(limit.coerceAtLeast(1))
        }
    }

    /** 对称清空落盘的坐标校准历史（同步清理遗留 .tmp 临时文件）。 */
    fun clearHistory(): Boolean {
        val file = historyFile ?: return true
        synchronized(lock) {
            cleanupOrphanTempsLocked(file)
            return !file.exists() || file.delete()
        }
    }

    /** 回收异常中断遗留的校准历史临时文件。 */
    fun cleanupOrphanTemps(): Int {
        val file = historyFile ?: return 0
        synchronized(lock) {
            return cleanupOrphanTempsLocked(file)
        }
    }

    private fun cleanupOrphanTempsLocked(file: File): Int {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        return if (tmp.exists() && tmp.delete()) 1 else 0
    }

    private fun notifyRunningScripts(event: DisplayCalibrationEvent) {
        val store = logStore ?: return
        if (event.notifiedScriptIds.isEmpty()) return
        val deg = event.rotationDeltaQuarterTurns * 90
        val msg = "显示 #${event.displayId} 坐标自校准：" +
            "${event.previousLogicalWidth}x${event.previousLogicalHeight}(rot=${event.previousRotation}) -> " +
            "${event.currentLogicalWidth}x${event.currentLogicalHeight}(rot=${event.currentRotation}, Δ=${deg}°)"
        event.notifiedScriptIds.forEach { scriptId ->
            runCatching { store.appendSystem(scriptId, "CALIBRATION", msg) }
                .onFailure { Timber.w(it, "Failed to log calibration event for script=%s", scriptId) }
        }
    }

    private fun persistEventLocked(event: DisplayCalibrationEvent) {
        val file = historyFile ?: return
        val tmp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            file.parentFile?.mkdirs()
            val existing = if (file.isFile) file.readLines(Charsets.UTF_8).filter { it.isNotBlank() } else emptyList()
            val encoded = json.encodeToString(DisplayCalibrationEvent.serializer(), event)
            val trimmed = (existing + encoded).takeLast(MAX_HISTORY_ENTRIES)
            val payload = trimmed.joinToString("\n", postfix = "\n")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            runCatching { tmp.delete() }
            Timber.w(err, "Failed to persist display calibration event to %s", file.name)
        }
    }

    companion object {
        const val MAX_HISTORY_ENTRIES = 100
        private const val HISTORY_FILENAME = "display_calibration_events.jsonl"

        fun forContext(context: Context, logStore: PersistentLogStore? = null): DisplayCalibrationCoordinator {
            val file = runCatching {
                val path = context.filesDir?.path
                if (path.isNullOrBlank()) null else File(path, HISTORY_FILENAME)
            }.onFailure { Timber.w(it, "Failed to resolve calibration history file from context") }
                .getOrNull()
            return DisplayCalibrationCoordinator(historyFile = file, logStore = logStore)
        }

        fun forDirectory(dir: File, logStore: PersistentLogStore? = null, clock: () -> Long = System::currentTimeMillis): DisplayCalibrationCoordinator {
            return DisplayCalibrationCoordinator(
                historyFile = File(dir, HISTORY_FILENAME),
                logStore = logStore,
                clock = clock,
            )
        }
    }
}
