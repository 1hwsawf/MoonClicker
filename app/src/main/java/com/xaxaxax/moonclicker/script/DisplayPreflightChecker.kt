package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.IMoonClickerService
import kotlinx.coroutines.delay
import timber.log.Timber

/** 启动前显示器与画面镜像预检失败原因分类。 */
enum class PreflightFailureCode {
    /** 目标虚拟显示器不存在或已被销毁。 */
    DISPLAY_NOT_FOUND,

    /** 实体主屏镜像未激活且申请失败，脚本需要视觉能力时无法获取画面。 */
    MIRROR_UNAVAILABLE,

    /** 显示器分发器 Surface 尺寸持续为 0x0，尚未产生可用帧。 */
    SURFACE_NOT_READY,

    /** 底层服务通道不可用。 */
    SERVICE_UNAVAILABLE,
}

/** 启动前显示器/镜像/Surface 预检结果。 */
data class DisplayPreflightResult(
    val ready: Boolean,
    val displayId: Int,
    val hasVision: Boolean,
    val surfaceWidth: Int = 0,
    val surfaceHeight: Int = 0,
    val mirrorActive: Boolean = false,
    /** 本次预检是否新申请了实体屏镜像（用于启动失败时的对称释放，防止租约泄漏）。 */
    val acquiredNewMirror: Boolean = false,
    val failureCode: PreflightFailureCode? = null,
    val message: String = "",
)

/** 解耦 AIDL IPC 的预检端口，便于 JVM 单元测试确定性覆盖所有异常分支。 */
interface DisplayPreflightPort {
    fun isDisplayKnown(displayId: Int): Boolean
    fun getSurfaceSize(displayId: Int): Pair<Int, Int>
    fun isMirrorActive(displayId: Int): Boolean
    fun acquireMirror(displayId: Int): Boolean
    fun releaseMirror(displayId: Int)
}

/** 基于 [IMoonClickerService] 的真实预检端口实现。 */
class ServiceDisplayPreflightPort(
    private val service: IMoonClickerService,
) : DisplayPreflightPort {
    override fun isDisplayKnown(displayId: Int): Boolean {
        if (displayId == 0) return true
        return runCatching { service.getDisplayInfo(displayId) != null }
            .onFailure { Timber.w(it, "Preflight getDisplayInfo failed for display=%d", displayId) }
            .getOrDefault(false)
    }

    override fun getSurfaceSize(displayId: Int): Pair<Int, Int> {
        val raw = runCatching { service.getDisplaySurfaceSize(displayId) }
            .onFailure { Timber.w(it, "Preflight getDisplaySurfaceSize failed for display=%d", displayId) }
            .getOrNull() ?: return 0 to 0
        if (raw.size < 2) return 0 to 0
        return raw[0].coerceAtLeast(0) to raw[1].coerceAtLeast(0)
    }

    override fun isMirrorActive(displayId: Int): Boolean =
        runCatching { service.isDisplayMirrorActive(displayId) }
            .onFailure { Timber.w(it, "Preflight isDisplayMirrorActive failed for display=%d", displayId) }
            .getOrDefault(false)

    override fun acquireMirror(displayId: Int): Boolean =
        runCatching { service.acquireDisplayMirror(displayId) }
            .onFailure { Timber.w(it, "Preflight acquireDisplayMirror failed for display=%d", displayId) }
            .getOrDefault(false)

    override fun releaseMirror(displayId: Int) {
        runCatching { service.releaseDisplayMirror(displayId) }
            .onFailure { Timber.w(it, "Preflight releaseDisplayMirror failed for display=%d", displayId) }
    }
}

/**
 * 脚本启动前画面与镜像预检器（M2-6）：
 * - 在进入 `ScriptEngine.start` 之前校验目标显示器存在性、主屏镜像激活状态及 Surface 有效帧尺寸。
 * - 若新申请的主屏镜像后续检测到 Surface 持续 0x0，或在轮询等待期间被协程取消/异常中断，立即对称释放镜像，避免租约泄漏。
 * - 提供无副作用的 [inspect] 供 MCP / 诊断入口实时探测显示器就绪度。
 */
class DisplayPreflightChecker(
    private val port: DisplayPreflightPort,
    private val pollAttempts: Int = DEFAULT_POLL_ATTEMPTS,
    private val pollDelayMs: Long = DEFAULT_POLL_DELAY_MS,
) {
    /**
     * 启动前完整预检（必要时为主屏申请镜像，并对 Surface 尺寸做短轮询确认）。
     */
    suspend fun checkAndPrepare(
        displayId: Int,
        requireVision: Boolean,
    ): DisplayPreflightResult {
        if (displayId < 0 || !port.isDisplayKnown(displayId)) {
            return DisplayPreflightResult(
                ready = false,
                displayId = displayId,
                hasVision = false,
                failureCode = PreflightFailureCode.DISPLAY_NOT_FOUND,
                message = "目标显示器 #$displayId 不存在或已被销毁",
            )
        }

        var mirrorActive = true
        var acquiredNewMirror = false
        var effectiveVision = requireVision

        if (displayId == 0) {
            val alreadyActive = port.isMirrorActive(0)
            if (alreadyActive) {
                mirrorActive = true
                effectiveVision = true
            } else {
                val acquired = port.acquireMirror(0)
                if (acquired) {
                    mirrorActive = true
                    acquiredNewMirror = true
                    effectiveVision = true
                } else {
                    mirrorActive = false
                    if (requireVision) {
                        return DisplayPreflightResult(
                            ready = false,
                            displayId = 0,
                            hasVision = false,
                            mirrorActive = false,
                            failureCode = PreflightFailureCode.MIRROR_UNAVAILABLE,
                            message = "主屏画面镜像未就绪，请检查 Shizuku/Root 或无障碍截屏权限",
                        )
                    }
                    effectiveVision = false
                }
            }
        }

        // 若脚本不依赖视觉且无需主屏镜像，仍做一次非阻塞探测即可；需要视觉时轮询确认 Surface 有效尺寸。
        // 若轮询期间协程被取消或底层抛异常，必须对称释放本次新申请的主屏镜像，杜绝租约泄漏。
        val attempts = if (effectiveVision) pollAttempts.coerceIn(1, MAX_POLL_ATTEMPTS) else 1
        val safeDelayMs = pollDelayMs.coerceIn(0L, MAX_POLL_DELAY_MS)
        var width = 0
        var height = 0
        try {
            for (i in 0 until attempts) {
                val (w, h) = port.getSurfaceSize(displayId)
                width = w
                height = h
                if (width > 0 && height > 0) break
                if (i + 1 < attempts && safeDelayMs > 0L) {
                    delay(safeDelayMs)
                }
            }
        } catch (t: Throwable) {
            if (acquiredNewMirror) {
                runCatching { port.releaseMirror(0) }
                    .onFailure { Timber.w(it, "Failed to release acquired mirror on preflight abort") }
            }
            throw t
        }

        if (effectiveVision && (width <= 0 || height <= 0)) {
            if (acquiredNewMirror) {
                runCatching { port.releaseMirror(0) }
                    .onFailure { Timber.w(it, "Failed to release acquired mirror after surface not ready") }
            }
            return DisplayPreflightResult(
                ready = false,
                displayId = displayId,
                hasVision = false,
                surfaceWidth = width,
                surfaceHeight = height,
                mirrorActive = false,
                acquiredNewMirror = false,
                failureCode = PreflightFailureCode.SURFACE_NOT_READY,
                message = "显示器 #$displayId Surface 尚未就绪（帧尺寸 ${width}x${height}），已中止启动以避免空帧死等",
            )
        }

        return DisplayPreflightResult(
            ready = true,
            displayId = displayId,
            hasVision = effectiveVision,
            surfaceWidth = width,
            surfaceHeight = height,
            mirrorActive = mirrorActive,
            acquiredNewMirror = acquiredNewMirror,
            message = "预检通过（display=#$displayId, surface=${width}x${height}, vision=$effectiveVision, mirror=$mirrorActive）",
        )
    }

    /**
     * 只读诊断预检（不申请也不释放镜像，供 MCP `preflight_display` 与排障面板调用）。
     */
    fun inspect(
        displayId: Int,
        requireVision: Boolean = true,
    ): DisplayPreflightResult {
        if (displayId < 0 || !port.isDisplayKnown(displayId)) {
            return DisplayPreflightResult(
                ready = false,
                displayId = displayId,
                hasVision = false,
                failureCode = PreflightFailureCode.DISPLAY_NOT_FOUND,
                message = "目标显示器 #$displayId 不存在或已被销毁",
            )
        }
        val mirrorActive = if (displayId == 0) port.isMirrorActive(0) else true
        val (width, height) = port.getSurfaceSize(displayId)
        if (displayId == 0 && requireVision && !mirrorActive && (width <= 0 || height <= 0)) {
            return DisplayPreflightResult(
                ready = false,
                displayId = 0,
                hasVision = false,
                surfaceWidth = width,
                surfaceHeight = height,
                mirrorActive = false,
                failureCode = PreflightFailureCode.MIRROR_UNAVAILABLE,
                message = "主屏镜像尚未激活且当前 Surface 不可用（启动时将尝试自动申请镜像）",
            )
        }
        if (requireVision && (width <= 0 || height <= 0)) {
            return DisplayPreflightResult(
                ready = false,
                displayId = displayId,
                hasVision = false,
                surfaceWidth = width,
                surfaceHeight = height,
                mirrorActive = mirrorActive,
                failureCode = PreflightFailureCode.SURFACE_NOT_READY,
                message = "显示器 #$displayId Surface 尚未就绪（帧尺寸 ${width}x${height}）",
            )
        }
        return DisplayPreflightResult(
            ready = true,
            displayId = displayId,
            hasVision = requireVision && (mirrorActive || displayId != 0),
            surfaceWidth = width,
            surfaceHeight = height,
            mirrorActive = mirrorActive,
            message = "显示器 #$displayId 就绪（surface=${width}x${height}, mirror=$mirrorActive）",
        )
    }

    companion object {
        const val DEFAULT_POLL_ATTEMPTS = 5
        const val DEFAULT_POLL_DELAY_MS = 120L
        const val MAX_POLL_ATTEMPTS = 50
        const val MAX_POLL_DELAY_MS = 5_000L
    }
}
