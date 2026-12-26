package com.xaxaxax.moonclicker.service

import android.app.ActivityManagerHidden
import android.app.ActivityOptions
import android.app.ActivityOptionsHidden
import android.app.RunningTaskInfoHidden_API_27
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.Display
import com.xaxaxax.moonclicker.Workaround
import dev.rikka.tools.refine.Refine
import timber.log.Timber

/**
 * 纯 JVM 可测的包名与 `startActivity` 返回码校验工具：
 * - 拦截空白、含空白/控制字符或非法的 Android 包名；
 * - 统一兼容 `START_SUCCESS(0)` 及正数非错误返回码与负数框架错误码。
 */
object ActivityLaunchValidator {
    private val PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")

    fun isValidPackageName(packageName: String?): Boolean =
        !packageName.isNullOrEmpty() && packageName.length <= 256 && PACKAGE_REGEX.matches(packageName)

    fun isStartResultSuccess(result: Int): Boolean = result >= 0
}

/** 在指定的虛擬顯示上啟動（或搬移）一個已安裝 app。 */
internal class ActivityLauncher(
    private val packageManager: PackageManager,
    private val callerPackage: String,
    private val virtualDisplayLifecycle: VirtualDisplayLifecycle,
) {
    /**
     * @return package 未安裝、沒有可啟動的 activity 時為 false。
     * @throws IllegalStateException 啟動本身失敗（hidden API、權限、未知錯誤碼），見 [toBinderException]。
     * @throws UnsupportedOperationException 裝置沒有宣告 [PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS]。
     *   框架開機時就依這個 feature 決定能不能把 activity 放到次要顯示器，shell 權限改不了：
     *   `moveTaskToStack` 會直接拋錯，`startActivity` 則悄悄改開在主螢幕並回報成功。
     *   與「package 名打錯」不同，這不是腳本重試能解決的情況，所以拋錯而非回 false。
     * @param excludeFromRecents 加上 [Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS]。框架只在建立 task 時
     *   讀這個 flag：app 已經有 task（例如開在主螢幕）時沿用那個 task，最近使用畫面照舊列出它。
     */
    fun launchInDisplay(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean {
        if (!ActivityLaunchValidator.isValidPackageName(packageName)) {
            Timber.w("launchInDisplay: rejected invalid packageName='%s'", packageName)
            return false
        }
        if (displayId != Display.DEFAULT_DISPLAY &&
            !packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        ) {
            throw UnsupportedOperationException("this device doesn't support launching apps on virtual displays")
        }
        virtualDisplayLifecycle.wakeDisplayGroupIfOwned(displayId)
        // IActivityManager 的 startActivity/createStackOnDisplay/moveTaskToStack 只到 API 28
        // 為止（見 hidden-api-contract），API 29 起一律走 ActivityTaskManager。
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            launchViaActivityTaskManager(packageName, displayId, launchFlags(excludeFromRecents))
        } else {
            launchOrMoveViaActivityManager(packageName, displayId, launchFlags(excludeFromRecents))
        }
    }

    /**
     * `startActivity` 的回傳值只抓得到同步的框架錯誤（找不到 activity、權限不足）。
     *
     * 「activity 不支援次要顯示器、被悄悄轉去別台」不在其中：`ActivityStarter` 會把
     * `START_ABORTED` 換成 `START_SUCCESS` 回給呼叫端，該場景只透過 `ITaskStackListener`
     * 非同步通知。要抓它得在啟動後查 task 實際落在哪個顯示器——見 issue #25。
     */
    private fun launchViaActivityTaskManager(packageName: String, displayId: Int, flags: Int): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(flags)
        val options = ActivityOptions.makeBasic()
        Refine.unsafeCast<ActivityOptionsHidden>(options).setLaunchDisplayId(displayId)
        return try {
            val result = Workaround.startActivity(intent, options, callerPackage)
            Timber.d("ActivityTaskManager.startActivity result = $result")
            checkStartActivityResult(result, intent)
            true
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "No activity to launch $packageName in display#$displayId.")
            false
        } catch (t: Throwable) {
            Timber.e(t, "Failed to launch $packageName in display#$displayId.")
            throw t.toBinderException("launchInDisplay")
        }
    }

    // ── Legacy (API 27–28) ──────────────────────────────────────────────────────────────
    // 只在 Q 以下走到。除了啟動，這條路也涵蓋「app 已經跑在別的顯示器上」——
    // Workaround.startActivity 的 AM 退路不涵蓋，它一律重新啟動。

    private fun launchOrMoveViaActivityManager(packageName: String, displayId: Int, flags: Int): Boolean = try {
        val iam = ActivityManagerHidden.getService()
        val tasks = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) iam.getTasks(50) else iam.getTasks(50, 0)
        val task = tasks.find { it.baseActivity?.packageName == packageName }
        if (task != null) {
            val hiddenInfo = Refine.unsafeCast<RunningTaskInfoHidden_API_27>(task)
            Timber.d("moveToDisplay (API <= 28): taskId=${hiddenInfo.id} pkg=$packageName to displayId=$displayId")
            // 只搬這一個 task：在目標顯示器上開一個新 stack，再把 task 移過去。
            val newStackId = iam.createStackOnDisplay(displayId)
            Timber.d("Created stack $newStackId on display $displayId")
            iam.moveTaskToStack(hiddenInfo.id, newStackId, true)
        } else {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
                ?: throw ActivityNotFoundException("no launcher intent for $packageName")
            intent.addFlags(flags)

            // setLaunchDisplayId is @hide — access via Refine + LSPass
            val options = ActivityOptions.makeBasic()
            Refine.unsafeCast<ActivityOptionsHidden>(options).setLaunchDisplayId(displayId)

            val result = iam.startActivity(
                null, // IApplicationThread
                callerPackage,
                intent,
                null, // resolvedType
                null, // resultTo
                null, // resultWho
                0,    // requestCode
                0,    // flags
                null, // ProfilerInfo
                options.toBundle()
            )
            Timber.d("IActivityManager.startActivity result = $result")
            checkStartActivityResult(result, intent)
        }
        true
    } catch (e: ActivityNotFoundException) {
        Timber.w(e, "No activity to launch $packageName in display#$displayId.")
        false
    } catch (t: Throwable) {
        Timber.e(t, "Failed to launch/move $packageName in display#$displayId.")
        throw t.toBinderException("launchInDisplay")
    }

    private fun launchFlags(excludeFromRecents: Boolean): Int =
        if (excludeFromRecents) {
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
        } else {
            Intent.FLAG_ACTIVITY_NEW_TASK
        }

    private fun checkStartActivityResult(result: Int, intent: Intent) {
        if (ActivityLaunchValidator.isStartResultSuccess(result)) return
        when (result) {
            -1, -2, -91, -92 -> throw ActivityNotFoundException(
                "No Activity found to handle $intent"
            )

            -4, -96 -> throw SecurityException(
                "Not allowed to start activity $intent"
            )

            -5, -95 -> throw IllegalArgumentException(
                "Target is not an activity: $intent"
            )

            -6 -> throw RuntimeException(
                "Activity could not be started for $intent"
            )

            -7 -> throw SecurityException(
                "Starting under voice control not allowed for: $intent"
            )

            else -> throw RuntimeException(
                "Unknown error code $result when starting $intent"
            )
        }
    }
}
