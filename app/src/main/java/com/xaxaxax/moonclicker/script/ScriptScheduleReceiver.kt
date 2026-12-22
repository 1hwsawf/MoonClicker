package com.xaxaxax.moonclicker.script

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** 接收 AlarmManager 定时唤醒与系统重启广播，驱动定时启停与闹钟自恢复。 */
@AndroidEntryPoint
class ScriptScheduleReceiver : BroadcastReceiver() {

    @Inject
    lateinit var scheduler: ScriptScheduler

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ScriptScheduler.ACTION_TRIGGER_SCHEDULE -> scheduler.checkDueSchedules()
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> scheduler.rescheduleOnBoot()
        }
    }
}
