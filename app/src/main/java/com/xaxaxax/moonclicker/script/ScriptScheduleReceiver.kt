package com.xaxaxax.moonclicker.script

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** 接收 AlarmManager 定时唤醒、系统重启及充电/蓝牙连接广播，驱动定时启停与事件自启动。 */
@AndroidEntryPoint
class ScriptScheduleReceiver : BroadcastReceiver() {

    @Inject
    lateinit var scheduler: ScriptScheduler

    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ScriptScheduler.ACTION_TRIGGER_SCHEDULE -> scheduler.checkDueSchedules()
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> scheduler.rescheduleOnBoot()
            Intent.ACTION_POWER_CONNECTED -> scheduler.onSystemEvent(ScheduleSystemEvent.POWER_CONNECTED)
            BluetoothDevice.ACTION_ACL_CONNECTED -> scheduler.onSystemEvent(ScheduleSystemEvent.BLUETOOTH_CONNECTED)
        }
    }
}
