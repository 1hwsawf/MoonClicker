package com.xaxaxax.moonclicker.script

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.xaxaxax.moonclicker.core.AppSettings
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/** 接收 AlarmManager 定时唤醒、系统重启及充电/蓝牙连接广播，驱动定时启停、开机自启与事件自启动。 */
@AndroidEntryPoint
class ScriptScheduleReceiver : BroadcastReceiver() {

    @Inject
    lateinit var scheduler: ScriptScheduler

    @Inject
    lateinit var appSettings: AppSettings

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        runCatching {
            when (action) {
                ScriptScheduler.ACTION_TRIGGER_SCHEDULE -> scheduler.checkDueSchedules()
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_LOCKED_BOOT_COMPLETED,
                "android.intent.action.QUICKBOOT_POWERON",
                "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                    scheduler.rescheduleOnBoot()
                    if (appSettings.bootAutoStartEnabled.value) {
                        runCatching {
                            BootAutoStartService.startOnBoot(context, action)
                        }.onFailure { err ->
                            Timber.w(err, "Failed to start BootAutoStartService on %s", action)
                        }
                    }
                }
                Intent.ACTION_MY_PACKAGE_REPLACED -> scheduler.rescheduleOnBoot()
                Intent.ACTION_POWER_CONNECTED -> scheduler.onSystemEvent(ScheduleSystemEvent.POWER_CONNECTED)
                BluetoothDevice.ACTION_ACL_CONNECTED -> scheduler.onSystemEvent(ScheduleSystemEvent.BLUETOOTH_CONNECTED)
            }
        }.onFailure { err ->
            Timber.w(err, "ScriptScheduleReceiver failed handling action=%s", action)
        }
    }
}
