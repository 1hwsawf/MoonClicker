package com.xaxaxax.moonclicker.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xaxaxax.moonclicker.script.ScriptSession
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** 常駐通知上的交互控制：暫停、繼續、停止單支腳本與全部急停。 */
@AndroidEntryPoint
class ScriptNotificationReceiver : BroadcastReceiver() {

    @Inject
    lateinit var session: ScriptSession

    override fun onReceive(context: Context, intent: Intent) {
        val scriptId = intent.getStringExtra(EXTRA_SCRIPT_ID)
        when (intent.action) {
            ACTION_STOP -> scriptId?.let(session::stop)
            ACTION_PAUSE -> session.pause(scriptId)
            ACTION_RESUME -> session.resume(scriptId)
            ACTION_STOP_ALL -> session.stopAll()
        }
    }

    companion object {
        const val ACTION_STOP = "com.xaxaxax.moonclicker.action.STOP_SCRIPT"
        const val ACTION_PAUSE = "com.xaxaxax.moonclicker.action.PAUSE_SCRIPT"
        const val ACTION_RESUME = "com.xaxaxax.moonclicker.action.RESUME_SCRIPT"
        const val ACTION_STOP_ALL = "com.xaxaxax.moonclicker.action.STOP_ALL_SCRIPTS"
        const val EXTRA_SCRIPT_ID = "scriptId"
    }
}
