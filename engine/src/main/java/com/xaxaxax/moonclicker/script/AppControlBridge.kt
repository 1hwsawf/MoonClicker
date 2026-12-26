package com.xaxaxax.moonclicker.script

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.xaxaxax.moonclicker.IMoonClickerService
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** 前台应用信息快照。 */
data class ForegroundAppInfo(
    val packageName: String,
    val activityName: String = "",
    val displayId: Int = 0,
    val source: String = "unknown",
)

/** 已安装应用元数据快照。 */
data class InstalledAppInfo(
    val packageName: String,
    val name: String,
    val versionName: String,
    val versionCode: Long,
    val isSystem: Boolean,
    val enabled: Boolean,
    val firstInstallTime: Long = 0L,
    val lastUpdateTime: Long = 0L,
)

/** 强停结果。 */
data class ForceStopResult(
    val ok: Boolean,
    val method: String = "",
    val error: String = "",
)

/** 可注入测试的应用控制后端接口。 */
interface AppControlBackend {
    val selfPackageName: String?
    fun queryForegroundApp(displayId: Int): ForegroundAppInfo?
    fun forceStopPackage(packageName: String): ForceStopResult
    fun listInstalledApps(includeSystem: Boolean): List<InstalledAppInfo>
    fun getAppInfo(packageName: String): InstalledAppInfo?
    fun launchApp(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean
    fun muteApp(packageName: String, muted: Boolean): Boolean
}

/**
 * 面向 Lua `app.*` 的应用控制扩展模块（M3-8）：
 * - 对称覆盖启动 (`launch`)、强停 (`force_stop`)、静音/取消静音 (`mute`) 与查询 (`current` / `installed` / `is_installed` / `info`)；
 * - 严格校验合法 Android 包名，拦截 Shell 注入字符与自杀本应用（self-kill）保护；
 * - 全纯 Kotlin 实现（无第三方 JSON 依赖），支持 JVM 契约测试与 Android 多通道（Shizuku/无障碍/Root/PackageManager）无缝协同。
 */
class AppControlBridge(
    private val displayId: Int = 0,
    private val backend: AppControlBackend,
) {
    constructor(
        service: IMoonClickerService,
        displayId: Int,
        context: Context?,
    ) : this(
        displayId = displayId,
        backend = AndroidAppControlBackend(
            service = service,
            context = context,
        ),
    )

    fun dispatch(action: String, arg1: String? = null, arg2: String? = null): ByteArray {
        val normalized = action.trim().lowercase(Locale.ROOT)
        val resp = try {
            when (normalized) {
                "current", "foreground" -> handleCurrent()
                "force_stop", "kill", "stop" -> handleForceStop(arg1)
                "installed", "list_installed" -> handleInstalled(arg1, arg2)
                "is_installed" -> handleIsInstalled(arg1)
                "info", "app_info" -> handleInfo(arg1)
                "launch", "start" -> handleLaunch(arg1, arg2)
                "mute" -> handleMute(arg1, arg2)
                else -> errorJson("unknown app action: $action")
            }
        } catch (e: Exception) {
            Timber.w(e, "app.%s dispatch failed", normalized)
            errorJson(e.message ?: "app.$normalized failed")
        }
        return resp.toByteArray(Charsets.UTF_8)
    }

    private fun handleCurrent(): String {
        val fg = runCatching { backend.queryForegroundApp(displayId) }
            .onFailure { Timber.w(it, "app.current query failed") }
            .getOrNull()
            ?: return errorJson("foreground app unavailable")
        return buildString {
            append("""{"ok":true,"package":""")
            append(escapeJson(fg.packageName))
            append(""","activity":""")
            append(escapeJson(fg.activityName))
            append(""","displayId":""")
            append(fg.displayId)
            append(""","source":""")
            append(escapeJson(fg.source))
            append('}')
        }
    }

    private fun handleForceStop(rawPkg: String?): String {
        val pkg = rawPkg?.trim().orEmpty()
        if (!isValidPackageName(pkg)) {
            return errorJson("invalid package name: $pkg")
        }
        val selfPkg = runCatching { backend.selfPackageName }
            .onFailure { Timber.w(it, "app.force_stop selfPackageName failed") }
            .getOrNull()
        if (!selfPkg.isNullOrBlank() && pkg == selfPkg) {
            return errorJson("refusing to force-stop self package: $pkg")
        }
        val result = runCatching { backend.forceStopPackage(pkg) }
            .onFailure { Timber.w(it, "app.force_stop failed for %s", pkg) }
            .getOrElse { ForceStopResult(ok = false, error = it.message ?: "force_stop failed") }
        if (!result.ok) {
            return errorJson(result.error.ifBlank { "force_stop failed for $pkg" })
        }
        return """{"ok":true,"package":${escapeJson(pkg)},"method":${escapeJson(result.method)}}"""
    }

    private fun handleInstalled(includeSystemArg: String?, queryArg: String?): String {
        val includeSystem = parseBoolean(includeSystemArg, defaultValue = false)
        val query = queryArg?.trim().orEmpty().lowercase(Locale.ROOT)
        val allApps = runCatching { backend.listInstalledApps(includeSystem) }
            .onFailure { Timber.w(it, "app.installed failed") }
            .getOrElse { return errorJson(it.message ?: "list installed apps failed") }
        val filtered = if (query.isEmpty()) {
            allApps
        } else {
            allApps.filter { app ->
                app.packageName.lowercase(Locale.ROOT).contains(query) ||
                    app.name.lowercase(Locale.ROOT).contains(query)
            }
        }.sortedBy { it.packageName }

        return buildString {
            append("""{"ok":true,"count":""")
            append(filtered.size)
            append(""","apps":[""")
            filtered.forEachIndexed { idx, app ->
                if (idx > 0) append(',')
                appendAppJson(this, app)
            }
            append("]}")
        }
    }

    private fun handleIsInstalled(rawPkg: String?): String {
        val pkg = rawPkg?.trim().orEmpty()
        if (!isValidPackageName(pkg)) {
            return errorJson("invalid package name: $pkg")
        }
        val info = runCatching { backend.getAppInfo(pkg) }
            .onFailure { Timber.w(it, "app.is_installed failed for %s", pkg) }
            .getOrNull()
        return if (info == null) {
            """{"ok":true,"package":${escapeJson(pkg)},"installed":false}"""
        } else {
            buildString {
                append("""{"ok":true,"package":""")
                append(escapeJson(info.packageName))
                append(""","installed":true,"name":""")
                append(escapeJson(info.name))
                append(""","versionName":""")
                append(escapeJson(info.versionName))
                append(""","versionCode":""")
                append(info.versionCode)
                append(""","isSystem":""")
                append(info.isSystem)
                append('}')
            }
        }
    }

    private fun handleInfo(rawPkg: String?): String {
        val pkg = rawPkg?.trim().orEmpty()
        if (!isValidPackageName(pkg)) {
            return errorJson("invalid package name: $pkg")
        }
        val info = runCatching { backend.getAppInfo(pkg) }
            .onFailure { Timber.w(it, "app.info failed for %s", pkg) }
            .getOrNull()
            ?: return errorJson("package not installed: $pkg")
        return buildString {
            append("""{"ok":true,"app":""")
            appendAppJson(this, info)
            append('}')
        }
    }

    private fun handleLaunch(rawPkg: String?, excludeArg: String?): String {
        val pkg = rawPkg?.trim().orEmpty()
        if (!isValidPackageName(pkg)) {
            return errorJson("invalid package name: $pkg")
        }
        val excludeFromRecents = parseBoolean(excludeArg, defaultValue = false)
        val launched = runCatching { backend.launchApp(pkg, displayId, excludeFromRecents) }
            .onFailure { Timber.w(it, "app.launch failed for %s", pkg) }
            .getOrElse { return errorJson(it.message ?: "launch failed") }
        return if (launched) {
            """{"ok":true,"package":${escapeJson(pkg)},"displayId":$displayId}"""
        } else {
            errorJson("failed to launch package: $pkg")
        }
    }

    private fun handleMute(rawPkg: String?, mutedArg: String?): String {
        val pkg = rawPkg?.trim().orEmpty()
        if (!isValidPackageName(pkg)) {
            return errorJson("invalid package name: $pkg")
        }
        val muted = parseBoolean(mutedArg, defaultValue = true)
        val ok = runCatching { backend.muteApp(pkg, muted) }
            .onFailure { Timber.w(it, "app.mute failed for %s", pkg) }
            .getOrElse { return errorJson(it.message ?: "mute failed") }
        return if (ok) {
            """{"ok":true,"package":${escapeJson(pkg)},"muted":$muted}"""
        } else {
            errorJson("failed to set mute=$muted for $pkg")
        }
    }

    private fun appendAppJson(sb: StringBuilder, app: InstalledAppInfo) {
        sb.append('{')
        sb.append("\"package\":").append(escapeJson(app.packageName))
        sb.append(",\"name\":").append(escapeJson(app.name))
        sb.append(",\"versionName\":").append(escapeJson(app.versionName))
        sb.append(",\"versionCode\":").append(app.versionCode)
        sb.append(",\"isSystem\":").append(app.isSystem)
        sb.append(",\"enabled\":").append(app.enabled)
        sb.append(",\"firstInstallTime\":").append(app.firstInstallTime)
        sb.append(",\"lastUpdateTime\":").append(app.lastUpdateTime)
        sb.append('}')
    }

    companion object {
        const val MAX_SHELL_OUTPUT_BYTES: Int = 1024 * 1024
        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
        private val FOCUS_COMPONENT_REGEX = Regex("([A-Za-z][A-Za-z0-9_.]*)/([A-Za-z0-9_.$]+)")

        /** 无障碍服务热注册的前台窗口提供器（服务连接时注册，断连/销毁时置空）。 */
        @Volatile
        var foregroundAppProvider: (() -> ForegroundAppInfo?)? = null

        fun isValidPackageName(packageName: String): Boolean {
            if (packageName.length !in 3..255) return false
            return PACKAGE_NAME_REGEX.matches(packageName)
        }

        /**
         * 解析 `dumpsys window windows` 或 `dumpsys activity activities` 输出中的前台包名与 Activity。
         * 兼容 Android 10–15 常见的 `mCurrentFocus`、`mFocusedApp`、`topResumedActivity` 与 `mResumedActivity` 格式。
         */
        fun parseForegroundComponent(dumpsysOutput: String, displayId: Int = 0): ForegroundAppInfo? {
            if (dumpsysOutput.isBlank()) return null
            val priorityKeys = listOf("mCurrentFocus=", "mFocusedApp=", "topResumedActivity=", "mResumedActivity=")
            val lines = dumpsysOutput.lineSequence().toList()
            for (key in priorityKeys) {
                for (line in lines) {
                    if (!line.contains(key)) continue
                    val match = FOCUS_COMPONENT_REGEX.find(line) ?: continue
                    val pkg = match.groupValues[1]
                    val rawAct = match.groupValues[2]
                    if (!isValidPackageName(pkg)) continue
                    val fullActivity = if (rawAct.startsWith(".")) pkg + rawAct else rawAct
                    return ForegroundAppInfo(
                        packageName = pkg,
                        activityName = fullActivity,
                        displayId = displayId,
                        source = "dumpsys",
                    )
                }
            }
            return null
        }

        private fun parseBoolean(raw: String?, defaultValue: Boolean): Boolean {
            val v = raw?.trim()?.lowercase(Locale.ROOT) ?: return defaultValue
            if (v.isEmpty()) return defaultValue
            return when (v) {
                "1", "true", "yes", "on" -> true
                "0", "false", "no", "off" -> false
                else -> defaultValue
            }
        }

        internal fun errorJson(message: String): String =
            """{"ok":false,"error":${escapeJson(message)}}"""

        internal fun escapeJson(value: String): String {
            val sb = StringBuilder(value.length + 2)
            sb.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}

/** Android 运行时应用控制后端：依次结合 IMoonClickerService、无障碍前台窗口、Shell/Root 与 PackageManager。 */
internal class AndroidAppControlBackend(
    private val service: IMoonClickerService,
    private val context: Context?,
) : AppControlBackend {

    override val selfPackageName: String?
        get() = context?.packageName

    override fun queryForegroundApp(displayId: Int): ForegroundAppInfo? {
        // 1. 优先从 IMoonClickerService 任务列表按目标 displayId 匹配（支持虚拟屏隔离）
        val tasks = runCatching { service.appTasks }.getOrNull().orEmpty()
        val displayTask = tasks.firstOrNull { it.displayId == displayId && !it.packageName.isNullOrBlank() }
        if (displayTask != null) {
            val a11y = runCatching { AppControlBridge.foregroundAppProvider?.invoke() }.getOrNull()
            val activityName = if (a11y != null && a11y.packageName == displayTask.packageName) {
                a11y.activityName
            } else {
                ""
            }
            return ForegroundAppInfo(
                packageName = displayTask.packageName,
                activityName = activityName,
                displayId = displayId,
                source = "service_tasks",
            )
        }

        // 2. 其次读取无障碍服务实时缓存的前台窗口
        val a11yInfo = runCatching { AppControlBridge.foregroundAppProvider?.invoke() }.getOrNull()
        if (a11yInfo != null && a11yInfo.packageName.isNotBlank()) {
            return a11yInfo.copy(displayId = displayId)
        }

        // 3. 最后尝试通过 shell/su dumpsys 解析当前焦点窗口
        val dumpsysOut = runShellCommand("dumpsys window windows | grep -E 'mCurrentFocus|mFocusedApp'")
            ?: runShellCommand("dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity'")
        if (!dumpsysOut.isNullOrBlank()) {
            AppControlBridge.parseForegroundComponent(dumpsysOut, displayId)?.let { return it }
        }
        return null
    }

    override fun forceStopPackage(packageName: String): ForceStopResult {
        // 1. 优先通过 su / sh 执行 am force-stop（包名已通过严格正则校验）
        if (runShellStatus("am force-stop $packageName")) {
            return ForceStopResult(ok = true, method = "am_force_stop")
        }
        // 2. 降级使用 ActivityManager.killBackgroundProcesses
        val ctx = context ?: return ForceStopResult(ok = false, error = "no shell or context available for force_stop")
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return ForceStopResult(ok = false, error = "ActivityManager unavailable")
        return runCatching {
            @Suppress("DEPRECATION")
            am.killBackgroundProcesses(packageName)
            ForceStopResult(ok = true, method = "kill_background_processes")
        }.getOrElse {
            ForceStopResult(ok = false, error = it.message ?: "killBackgroundProcesses failed")
        }
    }

    @Suppress("DEPRECATION")
    override fun listInstalledApps(includeSystem: Boolean): List<InstalledAppInfo> {
        val pm = context?.packageManager ?: return emptyList()
        val packages: List<PackageInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
        } else {
            pm.getInstalledPackages(0)
        }
        return packages.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSys) return@mapNotNull null
            toInstalledAppInfo(pm, pkgInfo, appInfo, isSys)
        }
    }

    @Suppress("DEPRECATION")
    override fun getAppInfo(packageName: String): InstalledAppInfo? {
        val pm = context?.packageManager ?: return null
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageInfo(packageName, 0)
            }
        }.getOrNull() ?: return null
        val appInfo = pkgInfo.applicationInfo ?: return null
        val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        return toInstalledAppInfo(pm, pkgInfo, appInfo, isSys)
    }

    override fun launchApp(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean =
        service.launchInDisplay(packageName, displayId, excludeFromRecents)

    override fun muteApp(packageName: String, muted: Boolean): Boolean =
        service.setAppMuted(packageName, muted)

    @Suppress("DEPRECATION")
    private fun toInstalledAppInfo(
        pm: PackageManager,
        pkgInfo: PackageInfo,
        appInfo: ApplicationInfo,
        isSystem: Boolean,
    ): InstalledAppInfo {
        val label = runCatching { pm.getApplicationLabel(appInfo)?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: pkgInfo.packageName
        val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            pkgInfo.versionCode.toLong()
        }
        return InstalledAppInfo(
            packageName = pkgInfo.packageName,
            name = label,
            versionName = pkgInfo.versionName.orEmpty(),
            versionCode = verCode,
            isSystem = isSystem,
            enabled = appInfo.enabled,
            firstInstallTime = pkgInfo.firstInstallTime,
            lastUpdateTime = pkgInfo.lastUpdateTime,
        )
    }

    private fun runShellStatus(cmd: String): Boolean {
        for (shell in listOf("su", "sh")) {
            val result = execShellBounded(shell, cmd, captureOutput = false)
            if (result != null && result.first == 0) return true
        }
        return false
    }

    private fun runShellCommand(cmd: String): String? {
        for (shell in listOf("su", "sh")) {
            val result = execShellBounded(shell, cmd, captureOutput = true)
            if (result != null && result.first == 0 && !result.second.isNullOrBlank()) {
                return result.second
            }
        }
        return null
    }

    /**
     * 带 3 秒硬超时与有界异步排空的 Shell 执行器：
     * 避免子进程挂起导致阻塞读死锁，以及超长 dumpsys 输出引发 OOM。
     */
    private fun execShellBounded(
        shell: String,
        cmd: String,
        captureOutput: Boolean,
    ): Pair<Int, String?>? = runCatching {
        val proc = ProcessBuilder(shell, "-c", cmd).redirectErrorStream(true).start()
        val outputRef = AtomicReference<String?>(null)
        val drainThread = Thread({
            runCatching {
                proc.inputStream.use { input ->
                    val buf = ByteArray(4096)
                    val out = if (captureOutput) ByteArrayOutputStream() else null
                    var captured = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (out != null && captured < AppControlBridge.MAX_SHELL_OUTPUT_BYTES) {
                            val toWrite = minOf(n, AppControlBridge.MAX_SHELL_OUTPUT_BYTES - captured)
                            out.write(buf, 0, toWrite)
                            captured += toWrite
                        }
                    }
                    if (out != null) {
                        outputRef.set(out.toByteArray().toString(Charsets.UTF_8))
                    }
                }
            }.onFailure { Timber.w(it, "AppControlBridge shell drain failed (%s)", shell) }
        }, "mc-app-shell-drain").apply {
            isDaemon = true
            start()
        }
        val finished = proc.waitFor(3_000L, TimeUnit.MILLISECONDS)
        if (!finished) {
            proc.destroyForcibly()
            runCatching { proc.waitFor(500L, TimeUnit.MILLISECONDS) }
            drainThread.join(200L)
            return@runCatching null
        }
        drainThread.join(500L)
        proc.exitValue() to outputRef.get()
    }.onFailure {
        Timber.w(it, "AppControlBridge execShellBounded failed (%s)", shell)
    }.getOrNull()
}
