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

/**
 * 悬浮控制窗内置视觉皮肤主题。
 */
@Serializable
enum class FloatingThemePreset(
    val displayName: String,
    val capsuleColor: Int,
    val cardColor: Int,
    val strokeColor: Int,
    val iconTint: Int,
    val runningDotColor: Int,
    val cornerRadiusDp: Int,
) {
    OBSIDIAN(
        displayName = "曜石磨砂",
        capsuleColor = 0xDC161D28.toInt(),
        cardColor = 0xE8141A24.toInt(),
        strokeColor = 0x4CE2E8F0,
        iconTint = 0xFFE2E8F0.toInt(),
        runningDotColor = 0xFF34D399.toInt(),
        cornerRadiusDp = 22,
    ),
    LIQUID_LIGHT(
        displayName = "冰川玻璃",
        capsuleColor = 0xDDF8FAFC.toInt(),
        cardColor = 0xEDF1F5F9.toInt(),
        strokeColor = 0x6694A3B8,
        iconTint = 0xFF0F172A.toInt(),
        runningDotColor = 0xFF10B981.toInt(),
        cornerRadiusDp = 24,
    ),
    CYBER_NEON(
        displayName = "赛博霓虹",
        capsuleColor = 0xE00B1026.toInt(),
        cardColor = 0xEC090D1F.toInt(),
        strokeColor = 0xAA22D3EE.toInt(),
        iconTint = 0xFF67E8F9.toInt(),
        runningDotColor = 0xFF22D3EE.toInt(),
        cornerRadiusDp = 18,
    ),
    AMBER_MINIMAL(
        displayName = "琥珀极简",
        capsuleColor = 0xDD1C1917.toInt(),
        cardColor = 0xEA171412.toInt(),
        strokeColor = 0x88F59E0B.toInt(),
        iconTint = 0xFFFDE68A.toInt(),
        runningDotColor = 0xFFF59E0B.toInt(),
        cornerRadiusDp = 16,
    ),
}

@Serializable
data class FloatingSkinConfig(
    val theme: FloatingThemePreset = FloatingThemePreset.OBSIDIAN,
    val opacityPercent: Int = DEFAULT_OPACITY_PERCENT,
    val idleOpacityPercent: Int = DEFAULT_IDLE_OPACITY_PERCENT,
    val edgePeekEnabled: Boolean = true,
    val breathingIndicatorEnabled: Boolean = true,
    val hudEnabled: Boolean = false,
) {
    fun normalized(): FloatingSkinConfig = copy(
        opacityPercent = opacityPercent.coerceIn(MIN_OPACITY_PERCENT, MAX_OPACITY_PERCENT),
        idleOpacityPercent = idleOpacityPercent.coerceIn(MIN_IDLE_OPACITY_PERCENT, MAX_IDLE_OPACITY_PERCENT),
    )

    companion object {
        const val MIN_OPACITY_PERCENT = 35
        const val MAX_OPACITY_PERCENT = 100
        const val DEFAULT_OPACITY_PERCENT = 95
        const val MIN_IDLE_OPACITY_PERCENT = 20
        const val MAX_IDLE_OPACITY_PERCENT = 90
        const val DEFAULT_IDLE_OPACITY_PERCENT = 58
        const val EDGE_PEEK_RATIO = 0.42f
    }
}

/**
 * 悬浮控制窗样式皮肤持久化仓库（M4-8）。
 *
 * - 支持多套视觉主题、工作态/空闲态透明度、贴边半隐藏与运行态呼吸指示灯开关。
 * - 独立原子落盘至 `floating_skin.json`（`.tmp -> .json`），运行中悬浮窗实时订阅即时生效。
 */
@Singleton
class FloatingSkinStore private constructor(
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
    private val _config = MutableStateFlow(loadLocked())
    val config: StateFlow<FloatingSkinConfig> = _config.asStateFlow()

    fun setTheme(theme: FloatingThemePreset) = mutate { it.copy(theme = theme) }

    fun setOpacityPercent(percent: Int) = mutate {
        it.copy(opacityPercent = percent.coerceIn(FloatingSkinConfig.MIN_OPACITY_PERCENT, FloatingSkinConfig.MAX_OPACITY_PERCENT))
    }

    fun setIdleOpacityPercent(percent: Int) = mutate {
        it.copy(idleOpacityPercent = percent.coerceIn(FloatingSkinConfig.MIN_IDLE_OPACITY_PERCENT, FloatingSkinConfig.MAX_IDLE_OPACITY_PERCENT))
    }

    fun setEdgePeekEnabled(enabled: Boolean) = mutate { it.copy(edgePeekEnabled = enabled) }

    fun setBreathingIndicatorEnabled(enabled: Boolean) = mutate { it.copy(breathingIndicatorEnabled = enabled) }

    fun setHudEnabled(enabled: Boolean) = mutate { it.copy(hudEnabled = enabled) }

    /** 对称恢复默认皮肤配置并清理落盘文件及残余 `.tmp` 文件。 */
    fun resetToDefault() {
        synchronized(lock) {
            _config.value = FloatingSkinConfig()
            runCatching {
                if (storageFile.exists()) storageFile.delete()
                val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
                if (tmp.exists()) tmp.delete()
            }.onFailure { err ->
                Timber.w(err, "Failed to delete floating_skin.json")
            }
        }
    }

    private fun mutate(transform: (FloatingSkinConfig) -> FloatingSkinConfig) {
        synchronized(lock) {
            val next = transform(_config.value).normalized()
            persistLocked(next)
            _config.value = next
        }
    }

    private fun loadLocked(): FloatingSkinConfig {
        if (!storageFile.isFile) return FloatingSkinConfig()
        return runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return FloatingSkinConfig()
            json.decodeFromString<FloatingSkinConfig>(raw).normalized()
        }.getOrElse { err ->
            Timber.w(err, "Failed to load floating_skin.json; falling back to default")
            FloatingSkinConfig()
        }
    }

    private fun persistLocked(cfg: FloatingSkinConfig) {
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        runCatching {
            storageFile.parentFile?.mkdirs()
            val payload = json.encodeToString(cfg)
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            runCatching { if (tmp.exists()) tmp.delete() }
            Timber.e(err, "Failed to persist floating_skin.json")
        }
    }

    companion object {
        const val FILE_NAME = "floating_skin.json"

        fun forFile(file: File): FloatingSkinStore = FloatingSkinStore(file)

        fun computeActiveAlpha(config: FloatingSkinConfig): Float =
            config.normalized().opacityPercent / 100f

        fun computeIdleAlpha(config: FloatingSkinConfig): Float {
            val norm = config.normalized()
            return minOf(norm.idleOpacityPercent, norm.opacityPercent) / 100f
        }

        /**
         * 计算空闲贴边半隐藏时的水平位移（px）：左边缘向左收进，右边缘向右收进。
         */
        fun computeEdgePeekTranslationX(
            config: FloatingSkinConfig,
            edge: DockEdge,
            viewWidthPx: Int,
        ): Float {
            if (!config.edgePeekEnabled || viewWidthPx <= 0) return 0f
            val offset = viewWidthPx * FloatingSkinConfig.EDGE_PEEK_RATIO
            return when (edge) {
                DockEdge.LEFT -> -offset
                DockEdge.RIGHT -> offset
            }
        }
    }
}
