package com.xaxaxax.moonclicker.service

import android.app.ActivityManagerHidden
import android.app.RunningTaskInfoHidden
import android.content.ComponentName
import android.os.Build
import androidx.annotation.RequiresApi
import com.xaxaxax.moonclicker.MoonClickerAppTask
import dev.rikka.tools.refine.Refine
import timber.log.Timber

/**
 * 纯 JVM 可测的任务列表归一化工具：
 * - 过滤空白或含控制字符的异常包名、跳过负数非法 displayId；
 * - 保序去重并限制返回上限，防止异常系统响应触发 Binder 载荷过大。
 */
object TaskQueryNormalizer {
    const val MAX_TASKS = 256

    fun normalizePairs(
        raw: Iterable<Pair<String?, Int>>,
        maxItems: Int = MAX_TASKS,
    ): List<Pair<String, Int>> {
        val cap = maxItems.coerceAtLeast(1)
        val seen = LinkedHashSet<Pair<String, Int>>()
        for ((pkgRaw, displayId) in raw) {
            if (seen.size >= cap) break
            if (displayId < 0) continue
            if (pkgRaw.isNullOrEmpty() || pkgRaw.any { it.code < 0x20 }) continue
            val pkg = pkgRaw.trim()
            if (pkg.isEmpty()) continue
            seen.add(pkg to displayId)
        }
        return seen.toList()
    }
}

/**
 * 各顯示器上有 task 的 app。
 *
 * package 取 task 的 root activity：app 在自己的 task 裡開了別家的 activity（分享、瀏覽器）
 * 時，top activity 會把那個 task 算成別家的。launcher、SystemUI 等一律不過濾——哪些算「app」
 * 是腳本的判斷，而過濾名單會隨 ROM 變。
 */
internal class TaskQuery {
    fun getAppTasks(): Array<MoonClickerAppTask> {
        val rawPairs = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) fromTasks() else fromStacks()
        } catch (t: Throwable) {
            Timber.w(t, "TaskQuery.getAppTasks failed, returning empty array")
            emptyList()
        }
        return TaskQueryNormalizer.normalizePairs(rawPairs).map { (packageName, displayId) ->
            MoonClickerAppTask().apply {
                this.packageName = packageName
                this.displayId = displayId
            }
        }.toTypedArray()
    }

    /** 單參數的 getTasks 在 API 29+ 轉給 ActivityTaskManager，涵蓋所有顯示器。 */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun fromTasks(): List<Pair<String?, Int>> =
        ActivityManagerHidden.getService().getTasks(TaskQueryNormalizer.MAX_TASKS).orEmpty().mapNotNull { task ->
            runCatching {
                val packageName = task.baseActivity?.packageName ?: return@runCatching null
                packageName to Refine.unsafeCast<RunningTaskInfoHidden>(task).displayId
            }.onFailure { err ->
                Timber.w(err, "TaskQuery.fromTasks: skipped malformed task entry")
            }.getOrNull()
        }

    /** API 27–28 的 RunningTaskInfo 沒有 displayId，只有 stack 知道自己在哪個顯示器上。 */
    private fun fromStacks(): List<Pair<String?, Int>> =
        ActivityManagerHidden.getService().allStackInfos.orEmpty().flatMap { stack ->
            stack.taskNames.orEmpty().map { name ->
                // 沒有 root component 的 task，框架填的是 top activity 的 package name。
                (ComponentName.unflattenFromString(name)?.packageName ?: name) to stack.displayId
            }
        }
}
