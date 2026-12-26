package com.xaxaxax.moonclicker.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManagerHidden
import android.os.Build
import android.os.Bundle
import android.os.IRemoteCallback
import android.os.Process
import dev.rikka.tools.refine.Refine
import timber.log.Timber

/**
 * 纯 JVM 可测的 Launcher 应用条目格式化与清洗工具：
 * - 拒绝空白或含控制字符的包名；
 * - 清洗标签中的 `|` 管道分隔符与换行/控制字符，防止破坏 `packageName|label` 线协议；
 * - 标签为空时安全回退为包名。
 */
object LauncherAppFormatter {
    const val MAX_LABEL_LENGTH = 128

    fun formatEntry(packageName: String?, rawLabel: CharSequence?): String? {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty() || pkg.any { it.code < 0x20 || it == '|' }) return null
        val cleanedLabel = sanitizeLabel(rawLabel?.toString())
        val finalLabel = cleanedLabel.ifEmpty { pkg }
        return "$pkg|$finalLabel"
    }

    fun sanitizeLabel(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return buildString(minOf(raw.length, MAX_LABEL_LENGTH)) {
            for (ch in raw) {
                if (length >= MAX_LABEL_LENGTH) break
                when {
                    ch == '|' -> append(' ')
                    ch == '\r' || ch == '\n' || ch == '\t' -> append(' ')
                    ch.code < 0x20 -> Unit
                    else -> append(ch)
                }
            }
        }.trim()
    }
}

/**
 * launcher app 清單的暖快取。查詢動作本身有感（scan 全部套件 + 逐一 loadLabel），所以
 * [getLauncherApps] 只讀快取，真正重掃由建構時跑一次，加上 API 35+ 的套件變動回呼
 * （[registerPackageMonitorCallback]）與 [refreshLauncherApps]（手動刷新按鈕）維持。
 */
internal class LauncherAppsCache(
    private val context: Context,
    private val packageManager: PackageManager,
) {
    private val rebuildLock = Any()

    @Volatile
    private var launcherAppsCache: List<String> = emptyList()

    init {
        rebuildLauncherAppsCache()

        // registerPackageMonitorCallback 是 API 35（VANILLA_ICE_CREAM）才有的 @hide 方法
        // （已查證＋實機驗證，見 hidden-api-contract）；35 以下沒有這條路，快取只能靠上面
        // 這次啟動時的查詢跟 refreshLauncherApps()（手動刷新按鈕）維持。不 unregister——
        // 跟這個 service 本身一樣，活到進程死亡為止。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            try {
                val callback = object : IRemoteCallback.Stub() {
                    override fun sendResult(data: Bundle?) {
                        rebuildLauncherAppsCache()
                    }
                }
                // UserHandle.getIdentifier()/getUserId(int) 都是 @SystemApi/@TestApi，不在
                // 公開 SDK 的編譯期 classpath 上；uid / 100000 是 AOSP 內部固定的換算公式
                // （UserHandle.PER_USER_RANGE），不值得為一個 int 另外開一支 hidden-api stub。
                val userId = Process.myUid() / 100000
                Refine.unsafeCast<PackageManagerHidden>(context.packageManager)
                    .registerPackageMonitorCallback(callback, userId)
            } catch (t: Throwable) {
                Timber.e(t, "registerPackageMonitorCallback failed")
            }
        }
    }

    fun getLauncherApps(): List<String> = launcherAppsCache

    fun refreshLauncherApps(): List<String> = rebuildLauncherAppsCache()

    private fun rebuildLauncherAppsCache(): List<String> = synchronized(rebuildLock) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = try {
            packageManager.queryIntentActivities(intent, 0)
        } catch (t: Throwable) {
            Timber.w(t, "LauncherAppsCache: queryIntentActivities failed, keeping previous cache")
            return@synchronized launcherAppsCache
        }

        val result = ArrayList<String>(activities.size)
        for (info in activities) {
            val pkg = runCatching { info.activityInfo?.packageName }.getOrNull()
            if (pkg.isNullOrBlank()) continue
            val label = try {
                info.loadLabel(packageManager)
            } catch (t: Throwable) {
                Timber.w(t, "LauncherAppsCache: loadLabel failed for package=%s", pkg)
                pkg
            }
            LauncherAppFormatter.formatEntry(pkg, label)?.let { result.add(it) }
        }
        launcherAppsCache = result
        result
    }
}
