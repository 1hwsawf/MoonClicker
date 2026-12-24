package com.xaxaxax.moonclicker.script

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.xaxaxax.moonclicker.MoonClickerActivity
import com.xaxaxax.moonclicker.R
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 开机自动启动前台保活服务：
 * - 接收系统开机广播后立即以前台服务保活，第一时间拉起软件，再等待网络连接后运行脚本；
 * - 通知栏实时展示当前阶段（启动软件 → 等待网络连接 → 运行脚本），并提供「取消」对称操作；
 * - 脚本成功启动、失败或被取消后自动结束自身前台服务，不常驻耗电。
 */
@AndroidEntryPoint
class BootAutoStartService : Service() {

    @Inject
    lateinit var coordinator: BootAutoStartCoordinator

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification("开机自启中", "正在启动软件并检测网络连接…"))
        serviceScope.launch {
            coordinator.status.collect { st ->
                val nm = getSystemService(NotificationManager::class.java)
                when (st.phase) {
                    BootAutoStartPhase.LAUNCHING_APP,
                    BootAutoStartPhase.WAITING_FOR_NETWORK,
                    BootAutoStartPhase.STARTING_SCRIPT -> {
                        nm?.notify(NOTIFICATION_ID, buildNotification(st.phase.label, st.detail))
                    }
                    BootAutoStartPhase.RUNNING,
                    BootAutoStartPhase.FAILED,
                    BootAutoStartPhase.CANCELLED -> {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    BootAutoStartPhase.IDLE -> Unit
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                coordinator.cancel("notification_cancel")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TEST_RUN -> {
                coordinator.trigger(reason = "manual_test", forceManualTest = true)
            }
            else -> {
                val reason = intent?.getStringExtra(EXTRA_REASON) ?: "boot_completed"
                val started = coordinator.trigger(reason = reason, forceManualTest = false)
                if (!started) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "开机自动启动",
            NotificationManager.IMPORTANCE_LOW,
        ).apply { setShowBadge(false) }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MoonClickerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, BootAutoStartService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent)
            .addAction(0, "取消", cancelIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "boot_auto_start_channel"
        private const val NOTIFICATION_ID = 2019
        const val ACTION_START = "com.xaxaxax.moonclicker.action.BOOT_AUTO_START"
        const val ACTION_TEST_RUN = "com.xaxaxax.moonclicker.action.BOOT_AUTO_START_TEST"
        const val ACTION_CANCEL = "com.xaxaxax.moonclicker.action.BOOT_AUTO_START_CANCEL"
        const val EXTRA_REASON = "extra_reason"

        fun startOnBoot(context: Context, reason: String) {
            val intent = Intent(context, BootAutoStartService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_REASON, reason)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startManualTest(context: Context) {
            val intent = Intent(context, BootAutoStartService::class.java).apply {
                action = ACTION_TEST_RUN
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, BootAutoStartService::class.java).apply {
                action = ACTION_CANCEL
            }
            runCatching { context.startService(intent) }
        }
    }
}
