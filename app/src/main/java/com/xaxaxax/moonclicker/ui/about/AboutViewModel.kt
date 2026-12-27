package com.xaxaxax.moonclicker.ui.about

import android.content.Context
import androidx.lifecycle.ViewModel
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.CrashLogEntry
import com.xaxaxax.moonclicker.core.CrashLogManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject

/**
 * 連點版本號解鎖開發人員選項，比照 Android 系統。點擊次數只存在記憶體裡，離開「關於」頁
 * （這個 ViewModel 被銷毀）就重新算，不會累積成不小心解鎖。
 */
@HiltViewModel
class AboutViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
    private val crashLogManager: CrashLogManager,
) : ViewModel() {

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _crashLogs = MutableStateFlow<List<CrashLogEntry>>(emptyList())
    val crashLogs: StateFlow<List<CrashLogEntry>> = _crashLogs.asStateFlow()

    private var tapCount = 0

    init {
        refreshCrashLogs()
    }

    fun refreshCrashLogs() {
        _crashLogs.value = runCatching { crashLogManager.listCrashLogs() }
            .onFailure { Timber.w(it, "AboutViewModel failed to list crash logs") }
            .getOrDefault(emptyList())
    }

    fun readCrashLog(fileName: String): String? = runCatching {
        crashLogManager.readCrashLog(fileName)
    }.onFailure {
        Timber.w(it, "AboutViewModel failed to read crash log %s", fileName)
    }.getOrNull()

    fun clearCrashLogs() {
        val count = runCatching { crashLogManager.clearAll() }
            .onFailure { Timber.w(it, "AboutViewModel failed to clear crash logs") }
            .getOrDefault(0)
        refreshCrashLogs()
        _message.value = if (count > 0) "已清空 $count 份崩溃日志" else "当前无崩溃日志"
    }

    fun onVersionTapped() {
        if (appSettings.developerOptionsUnlocked.value) {
            _message.value = context.getString(R.string.about_developer_already_unlocked)
            return
        }

        tapCount++
        val remaining = TAPS_REQUIRED - tapCount
        when {
            remaining <= 0 -> {
                appSettings.setDeveloperOptionsUnlocked(true)
                tapCount = 0
                _message.value = context.getString(R.string.about_developer_unlocked)
            }
            remaining in 1..COUNTDOWN_STARTS_AT -> {
                _message.value = context.getString(R.string.about_developer_taps_remaining, remaining)
            }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    private companion object {
        const val TAPS_REQUIRED = 7
        const val COUNTDOWN_STARTS_AT = 3
    }
}
