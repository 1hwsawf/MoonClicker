package com.xaxaxax.moonclicker.script

import timber.log.Timber

/**
 * 中文、Unicode 与 Emoji 全兼容文本输入引擎（供 Lua `input.type` 使用）。
 *
 * 三级自适应策略：
 * 1. 无障碍直写（`ACTION_SET_TEXT`）：实体屏且无障碍已连接时，直接向当前焦点输入框写入任意中文/Emoji，不污染剪贴板；
 * 2. 纯 ASCII 硬件键事件直注：无需清空且全为可印 ASCII 时，直接走 KeyCharacterMap，延迟最低；
 * 3. 通用剪贴板粘贴（兼容 Shizuku / Root / 虚拟屏）：写入剪贴板 -> 可选全选清空 -> `KEYCODE_PASTE`（失败降级 `Ctrl+V`）-> 可选回车提交与恢复原剪贴板。
 */
object UnicodeTextInputHelper {

    /** 由 :app 在启动时注入的无障碍焦点输入框直写钩子（避免 :engine 反向依赖 :app）。 */
    @Volatile
    var accessibilityTextSetter: ((text: String, clearFirst: Boolean) -> Boolean)? = null

    enum class Strategy {
        ACCESSIBILITY_SET_TEXT,
        DIRECT_ASCII_KEYS,
        CLIPBOARD_PASTE,
    }

    /** 判断字符串是否仅包含可印 ASCII、换行与制表符。 */
    fun isPurePrintableAscii(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            if ((code < 0x20 || code > 0x7E) && ch != '\n' && ch != '\t') {
                return false
            }
        }
        return true
    }

    /** 为无障碍 ACTION_SET_TEXT 计算最终写入文本（忽略输入框提示占位字）。 */
    fun mergeTextForSetText(
        existingText: String?,
        isShowingHint: Boolean,
        incomingText: String,
        clearFirst: Boolean,
    ): String {
        if (clearFirst || isShowingHint || existingText.isNullOrEmpty()) {
            return incomingText
        }
        return existingText + incomingText
    }

    /** 决策优先使用的输入策略。 */
    fun chooseStrategy(
        text: String,
        displayId: Int,
        clearFirst: Boolean,
        hasAccessibilitySetter: Boolean,
    ): Strategy {
        if (displayId == 0 && hasAccessibilitySetter) {
            return Strategy.ACCESSIBILITY_SET_TEXT
        }
        if (!clearFirst && isPurePrintableAscii(text)) {
            return Strategy.DIRECT_ASCII_KEYS
        }
        return Strategy.CLIPBOARD_PASTE
    }

    interface InputBackend {
        fun tryAccessibilitySetText(text: String, clearFirst: Boolean): Boolean
        fun injectAsciiText(text: String): Boolean
        fun getClipboard(): String?
        fun setClipboard(text: String): Boolean
        fun sendSelectAllAndDelete(): Boolean
        fun sendPaste(): Boolean
        fun sendEnter(): Boolean
        fun sleepMs(ms: Long)
    }

    fun execute(
        text: String,
        displayId: Int,
        clearFirst: Boolean,
        restoreClipboard: Boolean,
        submit: Boolean,
        backend: InputBackend,
        hasAccessibilitySetter: Boolean = accessibilityTextSetter != null,
    ): Boolean {
        if (text.isEmpty() && !clearFirst) {
            return if (submit) backend.sendEnter() else true
        }

        val strategy = chooseStrategy(text, displayId, clearFirst, hasAccessibilitySetter)
        var ok = false

        if (strategy == Strategy.ACCESSIBILITY_SET_TEXT) {
            ok = runCatching { backend.tryAccessibilitySetText(text, clearFirst) }
                .onFailure { Timber.w(it, "UnicodeTextInputHelper: accessibility setText failed, falling back") }
                .getOrDefault(false)
            if (ok) {
                return if (submit) backend.sendEnter() else true
            }
            // 无障碍直写失败（例如非标准 WebView / 游戏自绘输入框或 OEM 权限异常），自动降级到 ASCII 或剪贴板粘贴
            if (!clearFirst && isPurePrintableAscii(text)) {
                ok = runCatching { backend.injectAsciiText(text) }
                    .onFailure { Timber.w(it, "UnicodeTextInputHelper: direct ASCII injection failed, falling back") }
                    .getOrDefault(false)
                if (ok) return if (submit) backend.sendEnter() else true
            }
        } else if (strategy == Strategy.DIRECT_ASCII_KEYS) {
            ok = runCatching { backend.injectAsciiText(text) }
                .onFailure { Timber.w(it, "UnicodeTextInputHelper: direct ASCII injection failed, falling back") }
                .getOrDefault(false)
            if (ok) {
                return if (submit) backend.sendEnter() else true
            }
        }

        // 通用兜底通道：剪贴板 + 粘贴（全模式支持中文、Emoji 与多行文本）
        val previousClipboard = if (restoreClipboard) {
            runCatching { backend.getClipboard() }
                .onFailure { Timber.w(it, "UnicodeTextInputHelper: getClipboard failed") }
                .getOrNull()
        } else {
            null
        }
        try {
            if (clearFirst) {
                backend.sendSelectAllAndDelete()
                backend.sleepMs(40L)
            }
            if (text.isNotEmpty()) {
                if (!backend.setClipboard(text)) return false
                backend.sleepMs(40L)
                ok = backend.sendPaste()
            } else {
                ok = true
            }
            if (ok && submit) {
                backend.sleepMs(40L)
                ok = backend.sendEnter()
            }
            return ok
        } finally {
            if (restoreClipboard && previousClipboard != null && text.isNotEmpty()) {
                runCatching {
                    backend.sleepMs(120L)
                    backend.setClipboard(previousClipboard)
                }.onFailure {
                    Timber.w(it, "UnicodeTextInputHelper: restoreClipboard failed")
                }
            }
        }
    }
}
