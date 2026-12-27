package com.xaxaxax.moonclicker.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xaxaxax.moonclicker.script.ScriptSession
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/** 常駐通知上的交互控制：暫停、繼續、停止單支腳本與全部急停。 */
@AndroidEntryPoint
class ScriptNotificationReceiver : BroadcastReceiver() {

    @Inject
    lateinit var session: ScriptSession

    override fun onReceive(context: Context, intent: Intent) {
        dispatchNotificationAction(
            action = intent.action,
            rawScriptId = intent.getStringExtra(EXTRA_SCRIPT_ID),
            onStop = session::stop,
            onPause = session::pause,
            onResume = session::resume,
            onStopAll = session::stopAll,
        )
    }

    companion object {
        const val ACTION_STOP = "com.xaxaxax.moonclicker.action.STOP_SCRIPT"
        const val ACTION_PAUSE = "com.xaxaxax.moonclicker.action.PAUSE_SCRIPT"
        const val ACTION_RESUME = "com.xaxaxax.moonclicker.action.RESUME_SCRIPT"
        const val ACTION_STOP_ALL = "com.xaxaxax.moonclicker.action.STOP_ALL_SCRIPTS"
        const val EXTRA_SCRIPT_ID = "scriptId"

        internal fun sanitizeScriptIdOrNull(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
            return trimmed
        }

        internal fun dispatchNotificationAction(
            action: String?,
            rawScriptId: String?,
            onStop: (String) -> Unit,
            onPause: (String?) -> Unit,
            onResume: (String?) -> Unit,
            onStopAll: () -> Unit,
        ): Boolean {
            val scriptId = sanitizeScriptIdOrNull(rawScriptId)
            return runCatching {
                when (action) {
                    ACTION_STOP -> {
                        if (scriptId != null) {
                            onStop(scriptId)
                            true
                        } else {
                            Timber.w("Ignored ACTION_STOP notification with missing/invalid scriptId")
                            false
                        }
                    }
                    ACTION_PAUSE -> {
                        onPause(scriptId)
                        true
                    }
                    ACTION_RESUME -> {
                        onResume(scriptId)
                        true
                    }
                    ACTION_STOP_ALL -> {
                        onStopAll()
                        true
                    }
                    else -> false
                }
            }.onFailure {
                Timber.w(it, "ScriptNotificationReceiver failed handling action=%s scriptId=%s", action, scriptId)
            }.getOrDefault(false)
        }
    }
}
