package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

data class OverlayMirrorState(
    val floatingServiceRunning: Boolean = false,
    val floatingExpanded: Boolean = false,
    val floatingHiddenForFullscreen: Boolean = false,
    val fullscreenDisplayId: Int? = null,
    val screenOffAfkActive: Boolean = false,
    val lastTransitionReason: String = "init",
    val updatedAtMs: Long = 0L,
)

/**
 * 悬浮窗服务、全屏镜像与熄屏挂机黑屏遮罩的统一双向状态协调器。
 *
 * 强制维护以下状态机不变式，彻底防止残留黑屏遮罩与悬浮窗/全屏镜像冲突：
 * 1. 进入全屏镜像时：自动撤销熄屏黑屏遮罩，并临时隐藏/收起悬浮窗避免与扇形菜单及画面拉流冲突；退出全屏镜像时对称恢复悬浮窗可见性。
 * 2. 全屏镜像运行期间：禁止开启熄屏黑屏遮罩，防止黑屏盖住镜像画面。
 * 3. 悬浮窗暂停/停止脚本、展开悬浮面板或关闭悬浮窗服务时：若熄屏黑屏遮罩处于激活态，自动同步撤销遮罩。
 * 4. 所有状态切换与异常兜底均落盘至 [PersistentLogStore] (`_system_overlay`)，并支持 MCP 侧查询与应急清屏。
 */
@Singleton
class OverlayMirrorCoordinator internal constructor(
    private val logStore: PersistentLogStore?,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    @Inject
    constructor(logStore: PersistentLogStore) : this(
        logStore = logStore,
        clockMs = { System.currentTimeMillis() },
    )

    private val lock = Any()
    private val _state = MutableStateFlow(OverlayMirrorState(updatedAtMs = clockMs()))
    val state: StateFlow<OverlayMirrorState> = _state.asStateFlow()

    @Volatile
    private var screenOffDismisser: ((reason: String) -> Unit)? = null

    fun registerScreenOffDismisser(dismisser: (reason: String) -> Unit) {
        synchronized(lock) {
            screenOffDismisser = dismisser
        }
    }

    /**
     * 对称注销熄屏遮罩卸载回调。传入特定回调时仅在引用匹配时注销，避免旧实例延迟销毁误清新实例回调。
     */
    fun unregisterScreenOffDismisser(dismisser: ((reason: String) -> Unit)? = null): Boolean {
        synchronized(lock) {
            val current = screenOffDismisser ?: return false
            if (dismisser != null && current !== dismisser) return false
            screenOffDismisser = null
            return true
        }
    }

    /**
     * 尝试开启熄屏挂机黑屏遮罩。若当前正处于全屏镜像中则拒绝开启并落盘告警。
     */
    fun requestScreenOffAfkStart(trigger: String = "user"): Boolean {
        synchronized(lock) {
            val cur = _state.value
            if (cur.fullscreenDisplayId != null) {
                val msg = "全屏镜像 (display=${cur.fullscreenDisplayId}) 运行中，拒绝开启熄屏遮罩 (trigger=$trigger)"
                _state.value = cur.copy(
                    lastTransitionReason = "afk_blocked_by_fullscreen",
                    updatedAtMs = clockMs(),
                )
                log("AFK_BLOCKED", msg)
                return false
            }
            if (cur.screenOffAfkActive) return true
            _state.value = cur.copy(
                screenOffAfkActive = true,
                floatingExpanded = false,
                lastTransitionReason = "afk_started:$trigger",
                updatedAtMs = clockMs(),
            )
            log("AFK_START", "开启熄屏黑屏遮罩 (trigger=$trigger)")
            return true
        }
    }

    /**
     * 熄屏黑屏遮罩已关闭的确认回调（可重复幂等调用）。
     */
    fun onScreenOffAfkStopped(reason: String = "user") {
        synchronized(lock) {
            val cur = _state.value
            if (!cur.screenOffAfkActive && cur.lastTransitionReason == "afk_stopped:$reason") return
            _state.value = cur.copy(
                screenOffAfkActive = false,
                lastTransitionReason = "afk_stopped:$reason",
                updatedAtMs = clockMs(),
            )
            log("AFK_STOP", "已关闭熄屏黑屏遮罩 (reason=$reason)")
        }
    }

    /**
     * 进入全屏镜像：自动撤销任何激活中的黑屏遮罩，并临时隐藏/收起悬浮窗。
     */
    fun onFullscreenMirrorEntered(displayId: Int) {
        var shouldDismissAfk = false
        synchronized(lock) {
            val cur = _state.value
            shouldDismissAfk = cur.screenOffAfkActive
            _state.value = cur.copy(
                fullscreenDisplayId = displayId,
                floatingHiddenForFullscreen = cur.floatingServiceRunning,
                floatingExpanded = false,
                screenOffAfkActive = false,
                lastTransitionReason = "fullscreen_enter:$displayId",
                updatedAtMs = clockMs(),
            )
            log(
                "FULLSCREEN_ENTER",
                "进入全屏镜像 display=$displayId (hideFloating=${cur.floatingServiceRunning}, dismissAfk=$shouldDismissAfk)",
            )
        }
        if (shouldDismissAfk) {
            invokeDismisser("fullscreen_mirror_entered")
        }
    }

    /**
     * 退出全屏镜像：仅当 displayId 匹配当前全屏目标时恢复悬浮窗可见性，防止旧 Activity 延迟回调覆盖新状态。
     */
    fun onFullscreenMirrorExited(displayId: Int) {
        synchronized(lock) {
            val cur = _state.value
            if (cur.fullscreenDisplayId != displayId) return
            _state.value = cur.copy(
                fullscreenDisplayId = null,
                floatingHiddenForFullscreen = false,
                lastTransitionReason = "fullscreen_exit:$displayId",
                updatedAtMs = clockMs(),
            )
            log("FULLSCREEN_EXIT", "退出全屏镜像 display=$displayId，恢复悬浮窗同步状态")
        }
    }

    /**
     * 应急重置全屏镜像状态（例如全屏 Activity 被系统强杀未触发 onDestroy 导致 fullscreenDisplayId 残留卡死）。
     */
    fun forceResetFullscreenState(reason: String = "manual_fullscreen_reset"): OverlayMirrorState {
        synchronized(lock) {
            val cur = _state.value
            if (cur.fullscreenDisplayId == null && !cur.floatingHiddenForFullscreen) {
                return cur
            }
            val prevDisplay = cur.fullscreenDisplayId
            _state.value = cur.copy(
                fullscreenDisplayId = null,
                floatingHiddenForFullscreen = false,
                lastTransitionReason = "fullscreen_reset:$reason",
                updatedAtMs = clockMs(),
            )
            log("FULLSCREEN_RESET", "强制重置残留全屏状态 prevDisplay=$prevDisplay (reason=$reason)")
            return _state.value
        }
    }

    /**
     * 悬浮窗服务启停与展开/收起状态同步。
     * 若悬浮窗被关闭或用户主动展开面板，自动撤销黑屏遮罩避免视觉阻塞或残留。
     */
    fun onFloatingServiceStateChanged(running: Boolean, expanded: Boolean) {
        var dismissReason: String? = null
        synchronized(lock) {
            val cur = _state.value
            val effectiveExpanded = running && expanded && cur.fullscreenDisplayId == null
            if (cur.screenOffAfkActive && (!running || effectiveExpanded)) {
                dismissReason = if (!running) "floating_service_stopped" else "floating_panel_expanded"
            }
            _state.value = cur.copy(
                floatingServiceRunning = running,
                floatingExpanded = effectiveExpanded,
                floatingHiddenForFullscreen = running && cur.fullscreenDisplayId != null,
                screenOffAfkActive = if (dismissReason != null) false else cur.screenOffAfkActive,
                lastTransitionReason = if (!running) "floating_stopped" else "floating_sync:expanded=$effectiveExpanded",
                updatedAtMs = clockMs(),
            )
            if (dismissReason != null || cur.floatingServiceRunning != running) {
                log(
                    "FLOATING_SYNC",
                    "悬浮窗状态变更 running=$running expanded=$effectiveExpanded fullscreen=${cur.fullscreenDisplayId} dismissAfk=${dismissReason ?: "none"}",
                )
            }
        }
        dismissReason?.let { invokeDismisser(it) }
    }

    /**
     * 悬浮窗暂停/停止脚本或音量减快捷键急停时，同步退出熄屏黑屏遮罩，防止脚本已停但黑屏仍盖住设备。
     */
    fun onScriptPausedOrStopped(reason: String) {
        var shouldDismissAfk = false
        synchronized(lock) {
            val cur = _state.value
            if (cur.screenOffAfkActive) {
                shouldDismissAfk = true
                _state.value = cur.copy(
                    screenOffAfkActive = false,
                    lastTransitionReason = "script_interrupt:$reason",
                    updatedAtMs = clockMs(),
                )
                log("SCRIPT_SYNC", "脚本控制事件 ($reason) 触发自动退出熄屏黑屏遮罩")
            }
        }
        if (shouldDismissAfk) {
            invokeDismisser("script_$reason")
        }
    }

    /**
     * 应急/MCP 强制清理黑屏遮罩：无论当前状态标记为何，均触发底层卸载回调确保零残留。
     */
    fun forceClearBlackOverlay(reason: String = "manual_force_clear"): OverlayMirrorState {
        synchronized(lock) {
            val cur = _state.value
            _state.value = cur.copy(
                screenOffAfkActive = false,
                lastTransitionReason = "force_clear:$reason",
                updatedAtMs = clockMs(),
            )
            log("FORCE_CLEAR", "执行黑屏遮罩强制清理 (reason=$reason)")
        }
        invokeDismisser(reason)
        return _state.value
    }

    private fun invokeDismisser(reason: String) {
        val cb = synchronized(lock) { screenOffDismisser }
        runCatching { cb?.invoke(reason) }
            .onFailure {
                Timber.w(it, "OverlayMirrorCoordinator dismisser failed (reason=%s)", reason)
                log("DISMISS_ERROR", "撤销黑屏遮罩回调异常 ($reason): ${it.message}")
            }
    }

    private fun log(category: String, message: String) {
        logStore?.appendSystem(OVERLAY_LOG_ID, category, message, nowMs = clockMs())
    }

    companion object {
        const val OVERLAY_LOG_ID = "_system_overlay"
    }
}
