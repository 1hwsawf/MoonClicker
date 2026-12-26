package com.xaxaxax.moonclicker.overlay

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToInt

@Serializable
enum class ScreenOrientationBucket {
    PORTRAIT,
    LANDSCAPE,
}

@Serializable
enum class DockEdge {
    LEFT,
    RIGHT,
}

/**
 * 单个屏幕方向下的悬浮窗记忆位置。
 *
 * - 收起态使用 [edge]（左/右贴边）+ [yFraction]（安全区纵向比例 `0f..1f`），天然抗分辨率/DPI/分屏变化，
 *   并在横竖屏旋转时严格贴边防遮挡。
 * - 展开态额外记录可选的 [expandedXFraction] / [expandedYFraction]，若为空则依据贴边位置自动向安全区内收拢。
 */
@Serializable
data class FloatingDockPosition(
    val edge: DockEdge = DockEdge.LEFT,
    val yFraction: Float = DEFAULT_Y_FRACTION,
    val expandedXFraction: Float? = null,
    val expandedYFraction: Float? = null,
) {
    fun normalized(): FloatingDockPosition = copy(
        yFraction = if (yFraction.isFinite()) yFraction.coerceIn(0f, 1f) else DEFAULT_Y_FRACTION,
        expandedXFraction = expandedXFraction?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
        expandedYFraction = expandedYFraction?.takeIf { it.isFinite() }?.coerceIn(0f, 1f),
    )

    companion object {
        const val DEFAULT_Y_FRACTION = 0.24f
    }
}

@Serializable
data class FloatingPositionSnapshot(
    val portrait: FloatingDockPosition? = null,
    val landscape: FloatingDockPosition? = null,
) {
    fun normalized(): FloatingPositionSnapshot = copy(
        portrait = portrait?.normalized(),
        landscape = landscape?.normalized(),
    )

    fun forOrientation(orientation: ScreenOrientationBucket): FloatingDockPosition? = when (orientation) {
        ScreenOrientationBucket.PORTRAIT -> portrait
        ScreenOrientationBucket.LANDSCAPE -> landscape
    }

    fun fallbackFor(orientation: ScreenOrientationBucket): FloatingDockPosition? = when (orientation) {
        ScreenOrientationBucket.PORTRAIT -> portrait ?: landscape
        ScreenOrientationBucket.LANDSCAPE -> landscape ?: portrait
    }
}

data class FloatingResolvedBounds(
    val x: Int,
    val y: Int,
    val edge: DockEdge,
)

/**
 * 悬浮窗横竖屏独立位置记忆仓库（M4-10）。
 *
 * - 横屏与竖屏各自独立持久化停靠边与纵向比例至 `floating_positions.json`（原子 `.tmp -> .json` 写入）。
 * - 首次切换至尚未记录的新方向时，自动继承另一方向的贴边侧与纵向比例并按新屏幕安全区裁剪，
 *   防止旋转后悬浮球掉出屏幕或停在画面中央遮挡游戏内容。
 * - 提供对称的 [resetAll] 清零接口，且损坏 JSON 自动回退为空默认态。
 */
@Singleton
class FloatingPositionStore private constructor(
    private val storageFile: File,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        File(context.filesDir, FILE_NAME),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val lock = Any()
    private val _snapshot = MutableStateFlow(loadLocked())
    val snapshot: StateFlow<FloatingPositionSnapshot> = _snapshot.asStateFlow()

    fun getPosition(orientation: ScreenOrientationBucket): FloatingDockPosition? =
        _snapshot.value.forOrientation(orientation)

    /**
     * 记录收起态悬浮球停靠坐标，自动判定左右贴边与纵向比例并原子落盘。
     */
    fun saveCollapsedPosition(
        orientation: ScreenOrientationBucket,
        xPx: Int,
        yPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        viewWidthPx: Int,
        viewHeightPx: Int,
        edgeMarginPx: Int,
        topInsetPx: Int,
        bottomInsetPx: Int,
    ): FloatingDockPosition {
        val safeScreenW = screenWidthPx.coerceAtLeast(1)
        val safeScreenH = screenHeightPx.coerceAtLeast(1)
        val safeViewW = viewWidthPx.coerceAtLeast(1)
        val safeViewH = viewHeightPx.coerceAtLeast(1)
        val centerX = xPx + safeViewW / 2
        val edge = if (centerX < safeScreenW / 2) DockEdge.LEFT else DockEdge.RIGHT

        val minY = topInsetPx.coerceAtLeast(0)
        val maxY = (safeScreenH - safeViewH - bottomInsetPx).coerceAtLeast(minY)
        val yFraction = if (maxY > minY) {
            ((yPx.coerceIn(minY, maxY) - minY).toFloat() / (maxY - minY).toFloat()).coerceIn(0f, 1f)
        } else {
            FloatingDockPosition.DEFAULT_Y_FRACTION
        }

        return synchronized(lock) {
            val current = _snapshot.value.forOrientation(orientation) ?: FloatingDockPosition()
            val updated = current.copy(edge = edge, yFraction = yFraction).normalized()
            updateLocked(orientation, updated)
            updated
        }
    }

    /**
     * 记录展开态悬浮面板位置（不覆盖收起态的贴边记忆）。
     */
    fun saveExpandedPosition(
        orientation: ScreenOrientationBucket,
        xPx: Int,
        yPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        viewWidthPx: Int,
        viewHeightPx: Int,
        edgeMarginPx: Int,
        topInsetPx: Int,
        bottomInsetPx: Int,
    ): FloatingDockPosition {
        val safeScreenW = screenWidthPx.coerceAtLeast(1)
        val safeScreenH = screenHeightPx.coerceAtLeast(1)
        val safeViewW = viewWidthPx.coerceAtLeast(1)
        val safeViewH = viewHeightPx.coerceAtLeast(1)
        val minX = edgeMarginPx.coerceAtLeast(0)
        val maxX = (safeScreenW - safeViewW - edgeMarginPx).coerceAtLeast(minX)
        val minY = topInsetPx.coerceAtLeast(0)
        val maxY = (safeScreenH - safeViewH - bottomInsetPx).coerceAtLeast(minY)

        val xFrac = if (maxX > minX) {
            ((xPx.coerceIn(minX, maxX) - minX).toFloat() / (maxX - minX).toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val yFrac = if (maxY > minY) {
            ((yPx.coerceIn(minY, maxY) - minY).toFloat() / (maxY - minY).toFloat()).coerceIn(0f, 1f)
        } else {
            FloatingDockPosition.DEFAULT_Y_FRACTION
        }

        return synchronized(lock) {
            val current = _snapshot.value.forOrientation(orientation) ?: FloatingDockPosition()
            val updated = current.copy(expandedXFraction = xFrac, expandedYFraction = yFrac).normalized()
            updateLocked(orientation, updated)
            updated
        }
    }

    /**
     * 根据当前屏幕方向、展开态与安全边距，解析最终应当落点的 `(x, y)` 坐标与贴边方向。
     */
    fun resolveTargetBounds(
        orientation: ScreenOrientationBucket,
        expanded: Boolean,
        screenWidthPx: Int,
        screenHeightPx: Int,
        viewWidthPx: Int,
        viewHeightPx: Int,
        edgeMarginPx: Int,
        topInsetPx: Int,
        bottomInsetPx: Int,
    ): FloatingResolvedBounds {
        val saved = _snapshot.value.fallbackFor(orientation) ?: FloatingDockPosition()
        return computeBounds(
            position = saved,
            expanded = expanded,
            screenWidthPx = screenWidthPx,
            screenHeightPx = screenHeightPx,
            viewWidthPx = viewWidthPx,
            viewHeightPx = viewHeightPx,
            edgeMarginPx = edgeMarginPx,
            topInsetPx = topInsetPx,
            bottomInsetPx = bottomInsetPx,
        )
    }

    /** 对称清空横竖屏位置记忆并删除持久化文件及残余 `.tmp` 文件。 */
    fun resetAll() {
        synchronized(lock) {
            _snapshot.value = FloatingPositionSnapshot()
            runCatching {
                if (storageFile.exists()) storageFile.delete()
                val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
                if (tmp.exists()) tmp.delete()
            }.onFailure { err ->
                Timber.w(err, "Failed to delete floating_positions.json")
            }
        }
    }

    private fun updateLocked(orientation: ScreenOrientationBucket, pos: FloatingDockPosition) {
        val next = when (orientation) {
            ScreenOrientationBucket.PORTRAIT -> _snapshot.value.copy(portrait = pos)
            ScreenOrientationBucket.LANDSCAPE -> _snapshot.value.copy(landscape = pos)
        }
        persistLocked(next)
        _snapshot.value = next
    }

    private fun loadLocked(): FloatingPositionSnapshot {
        if (!storageFile.isFile) return FloatingPositionSnapshot()
        return runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return FloatingPositionSnapshot()
            json.decodeFromString<FloatingPositionSnapshot>(raw).normalized()
        }.getOrElse { err ->
            Timber.w(err, "Failed to load floating_positions.json; falling back to default")
            FloatingPositionSnapshot()
        }
    }

    private fun persistLocked(snapshot: FloatingPositionSnapshot) {
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        runCatching {
            storageFile.parentFile?.mkdirs()
            val payload = json.encodeToString(snapshot)
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            runCatching { if (tmp.exists()) tmp.delete() }
            Timber.e(err, "Failed to persist floating_positions.json")
        }
    }

    companion object {
        const val FILE_NAME = "floating_positions.json"

        fun forFile(file: File): FloatingPositionStore = FloatingPositionStore(file)

        fun orientationFor(screenWidthPx: Int, screenHeightPx: Int): ScreenOrientationBucket =
            if (screenWidthPx > screenHeightPx) {
                ScreenOrientationBucket.LANDSCAPE
            } else {
                ScreenOrientationBucket.PORTRAIT
            }

        fun computeBounds(
            position: FloatingDockPosition,
            expanded: Boolean,
            screenWidthPx: Int,
            screenHeightPx: Int,
            viewWidthPx: Int,
            viewHeightPx: Int,
            edgeMarginPx: Int,
            topInsetPx: Int,
            bottomInsetPx: Int,
        ): FloatingResolvedBounds {
            val safePos = position.normalized()
            val safeScreenW = screenWidthPx.coerceAtLeast(1)
            val safeScreenH = screenHeightPx.coerceAtLeast(1)
            val safeViewW = viewWidthPx.coerceAtLeast(1)
            val safeViewH = viewHeightPx.coerceAtLeast(1)
            val minX = edgeMarginPx.coerceAtLeast(0)
            val maxX = (safeScreenW - safeViewW - edgeMarginPx).coerceAtLeast(minX)
            val minY = topInsetPx.coerceAtLeast(0)
            val maxY = (safeScreenH - safeViewH - bottomInsetPx).coerceAtLeast(minY)

            val x = if (expanded && safePos.expandedXFraction != null) {
                val frac = safePos.expandedXFraction
                (minX + frac * (maxX - minX)).roundToInt().coerceIn(minX, maxX)
            } else {
                when (safePos.edge) {
                    DockEdge.LEFT -> minX
                    DockEdge.RIGHT -> maxX
                }
            }

            val yFrac = if (expanded && safePos.expandedYFraction != null) {
                safePos.expandedYFraction
            } else {
                safePos.yFraction
            }
            val y = (minY + yFrac * (maxY - minY)).roundToInt().coerceIn(minY, maxY)

            return FloatingResolvedBounds(x = x, y = y, edge = safePos.edge)
        }
    }
}
