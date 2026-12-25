package com.xaxaxax.moonclicker.overlay

/**
 * 音量下键快捷键动作模式。
 */
enum class VolumeKeyShortcutAction(val storageId: String, val displayLabel: String) {
    STOP("stop", "急停脚本"),
    PAUSE_RESUME("pause_resume", "暂停 / 继续"),
    OFF("off", "关闭");

    companion object {
        fun fromStorageId(raw: String?): VolumeKeyShortcutAction {
            val normalized = raw?.trim()?.lowercase()
            return entries.firstOrNull { it.storageId == normalized } ?: STOP
        }
    }
}

/**
 * 音量下键触发评估结果。
 */
enum class VolumeKeyTriggerResult {
    IGNORED,
    STOPPED,
    PAUSED,
    RESUMED,
}

/**
 * 音量键急停/暂停去重协调器：
 * 同时承载无障碍 `onKeyEvent` 与系统 `VOLUME_CHANGED_ACTION` 广播双通道输入，
 * 通过时间防抖避免同一按键触发两次，保证 Shizuku / Root / 无障碍三模式均可立即响应急停。
 */
class VolumeKeyEmergencyStopper(
    debounceMs: Long = 600L,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val safeDebounceMs: Long = debounceMs.coerceAtLeast(0L)
    private val lock = Any()
    private var hasTriggered: Boolean = false
    private var lastTriggerAtMs: Long = 0L

    fun onVolumeDownTriggered(
        action: VolumeKeyShortcutAction,
        isAnyScriptRunning: Boolean,
        isAnyScriptPaused: Boolean,
    ): VolumeKeyTriggerResult {
        if (action == VolumeKeyShortcutAction.OFF || !isAnyScriptRunning) {
            return VolumeKeyTriggerResult.IGNORED
        }
        synchronized(lock) {
            val now = clockMs()
            // 系统壁钟回拨（NTP 校时或手动改时间）时不得误拦截急停，仅在正向防抖窗口内去重
            if (hasTriggered && now >= lastTriggerAtMs && (now - lastTriggerAtMs) < safeDebounceMs) {
                return VolumeKeyTriggerResult.IGNORED
            }
            hasTriggered = true
            lastTriggerAtMs = now
        }
        return when (action) {
            VolumeKeyShortcutAction.STOP -> VolumeKeyTriggerResult.STOPPED
            VolumeKeyShortcutAction.PAUSE_RESUME -> {
                if (isAnyScriptPaused) VolumeKeyTriggerResult.RESUMED else VolumeKeyTriggerResult.PAUSED
            }
            VolumeKeyShortcutAction.OFF -> VolumeKeyTriggerResult.IGNORED
        }
    }

    /** 对称复位防抖状态，便于服务重启或场景切换后立即响应下一次急停。 */
    fun reset() {
        synchronized(lock) {
            hasTriggered = false
            lastTriggerAtMs = 0L
        }
    }

    companion object {
        const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"

        /** 仅当音量数值明确下降时判定为音量下键触发，忽略音量增或静默同步广播。 */
        fun isVolumeDecreased(prevValue: Int, newValue: Int): Boolean =
            prevValue >= 0 && newValue >= 0 && newValue < prevValue
    }
}
