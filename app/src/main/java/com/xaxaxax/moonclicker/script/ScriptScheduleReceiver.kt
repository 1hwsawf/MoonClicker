package com.xaxaxax.moonclicker.script

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** 接收 AlarmManager 定时唤醒广播并触发到期的脚本任务。 */
@AndroidEntryPoint
class ScriptScheduleReceiver : BroadcastReceiver() {

    @Inject
    lateinit var scheduler: ScriptScheduler

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ScriptScheduler.ACTION_TRIGGER_SCHEDULE) return
        scheduler.checkDueSchedules()
    }
}
