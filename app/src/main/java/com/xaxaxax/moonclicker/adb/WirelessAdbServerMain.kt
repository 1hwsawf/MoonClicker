package com.xaxaxax.moonclicker.adb

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import androidx.annotation.Keep
import com.xaxaxax.moonclicker.MoonClickerService
import java.io.File

/**
 * M9-2 运行在 `app_process`（UID 2000 `shell` 权限）中的无线 ADB 常驻服务入口：
 * - 实例化 `MoonClickerService(context, callerPackage = "com.android.shell")`；
 * - 将 PID 写入 `/data/local/tmp/moonclicker/wireless_adb_server.pid` 供对称停止；
 * - 通过系统 `ActivityThread` 获取 `Context` 并借助 App 的 `ContentProvider` 回传 `IBinder` + 校验令牌。
 */
@Keep
object WirelessAdbServerMain {
    const val PROVIDER_AUTHORITY_SUFFIX = ".wireless_adb_bridge"
    const val METHOD_DELIVER_BINDER = "deliver_binder"
    const val EXTRA_TOKEN = "token"
    const val EXTRA_BINDER = "binder"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) {
            System.err.println("Usage: WirelessAdbServerMain <appPackage> <handshakeToken>")
            return
        }
        val appPackage = args[0]
        val token = args[1]
        if (!WirelessAdbCommands.isSafePackageName(appPackage) || !WirelessAdbCommands.isSafeToken(token)) {
            System.err.println("Invalid arguments rejected")
            return
        }

        try {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
            writePidFile(Process.myPid())

            val systemContext = createSystemContext()
            val service = MoonClickerService(
                context = systemContext,
                callerPackage = "com.android.shell",
            )
            deliverBinderToApp(systemContext, appPackage, token, service.asBinder())
            Looper.loop()
        } catch (t: Throwable) {
            t.printStackTrace(System.err)
        }
    }

    private fun writePidFile(pid: Int) {
        val pidFile = File(WirelessAdbCommands.PID_FILE)
        pidFile.parentFile?.mkdirs()
        pidFile.writeText(pid.toString(), Charsets.UTF_8)
    }

    private fun createSystemContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val systemMain = activityThreadClass.getDeclaredMethod("systemMain")
        val thread = systemMain.invoke(null)
        val getSystemContext = activityThreadClass.getDeclaredMethod("getSystemContext")
        return getSystemContext.invoke(thread) as Context
    }

    private fun deliverBinderToApp(
        context: Context,
        appPackage: String,
        token: String,
        binder: IBinder,
    ) {
        val authority = "$appPackage$PROVIDER_AUTHORITY_SUFFIX"
        val extras = Bundle().apply {
            putString(EXTRA_TOKEN, token)
            putBinder(EXTRA_BINDER, binder)
        }
        val uri = android.net.Uri.parse("content://$authority")
        context.contentResolver.call(uri, METHOD_DELIVER_BINDER, null, extras)
    }
}
