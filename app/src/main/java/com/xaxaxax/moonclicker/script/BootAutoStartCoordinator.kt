package com.xaxaxax.moonclicker.script

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.xaxaxax.moonclicker.MoonClickerActivity
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.overlay.FloatingControlService
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/** 开机自动启动状态机。 */
enum class BootAutoStartPhase(val label: String) {
    IDLE("空闲"),
    LAUNCHING_APP("正在启动软件"),
    WAITING_FOR_NETWORK("软件已启动，等待网络连接"),
    STARTING_SCRIPT("已联网，正在启动脚本"),
    RUNNING("开机自启脚本已运行"),
    FAILED("开机自启失败"),
    CANCELLED("已取消开机自启"),
}

data class BootAutoStartStatus(
    val phase: BootAutoStartPhase = BootAutoStartPhase.IDLE,
    val detail: String = "",
    val scriptName: String? = null,
    val updatedAtMs: Long = 0L,
)

/** 可注入测试的网络连接检测器接口。 */
interface BootNetworkGate {
    fun isNetworkConnected(): Boolean
    suspend fun awaitNetworkConnected(pollIntervalMs: Long = 2_000L): Boolean
}

/** 可注入测试的开机启动执行器接口（先启动软件，再在联网后运行脚本）。 */
interface BootAutoStartExecutor {
    fun launchApp(): Boolean
    fun ensureFloatingOverlayIfEnabled()
    fun resolveTargetScript(preferredScriptId: String): Pair<String, String>?
    suspend fun awaitBackendReady(maxWaitMs: Long = 15_000L)
    suspend fun startScript(scriptId: String): Result<String>
    fun recordLog(scriptId: String?, tag: String, message: String)
}

/**
 * 开机自动启动协调器：
 * 1. 开机后若开启自启开关，**优先立即启动软件（MoonClickerActivity）**；
 * 2. 若开启「联网后才运行脚本」，先持续检测网络连接（ConnectivityManager 回调 + 轮询兜底），
 *    未联网前绝不启动脚本；
 * 3. 检测到网络连接后，等待执行通道就绪并自动运行指定脚本（未指定则自动选择首个脚本）；
 * 4. 全生命周期对称支持 [cancel] 随时取消等待并清理回调，所有状态变更均落盘到 [PersistentLogStore]。
 */
@Singleton
class BootAutoStartCoordinator private constructor(
    private val isEnabledProvider: () -> Boolean,
    private val requireNetworkProvider: () -> Boolean,
    private val targetScriptIdProvider: () -> String,
    private val networkGate: BootNetworkGate,
    private val executor: BootAutoStartExecutor,
    private val scope: CoroutineScope,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        appSettings: AppSettings,
        scriptStore: ScriptStore,
        scriptSession: ScriptSession,
        shizukuManager: ShizukuManager,
        logStore: PersistentLogStore,
    ) : this(
        isEnabledProvider = { appSettings.bootAutoStartEnabled.value },
        requireNetworkProvider = { appSettings.bootRequireNetwork.value },
        targetScriptIdProvider = { appSettings.bootAutoStartScriptId.value },
        networkGate = AndroidBootNetworkGate(context),
        executor = AndroidBootAutoStartExecutor(
            context = context,
            appSettings = appSettings,
            scriptStore = scriptStore,
            scriptSession = scriptSession,
            shizukuManager = shizukuManager,
            logStore = logStore,
        ),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    private val _status = MutableStateFlow(BootAutoStartStatus())
    val status: StateFlow<BootAutoStartStatus> = _status.asStateFlow()

    private val jobLock = Any()
    private var activeJob: Job? = null
    private var runGeneration: Long = 0L

    /**
     * 触发开机自启流程。
     * @param forceManualTest 手动在设置页点击「立即测试」时置为 true，即使未打开开关也可预览流程。
     */
    fun trigger(reason: String = "boot", forceManualTest: Boolean = false): Boolean {
        if (!forceManualTest && !isEnabledProvider()) {
            Timber.i("BootAutoStartCoordinator skipped (disabled, reason=%s)", reason)
            return false
        }
        synchronized(jobLock) {
            activeJob?.cancel()
            val gen = ++runGeneration
            activeJob = scope.launch {
                runSequence(reason, gen)
            }
        }
        return true
    }

    /** 对称取消：立即中止正在进行的网络等待或启动流程。 */
    fun cancel(reason: String = "user_cancel") {
        val gen = synchronized(jobLock) {
            activeJob?.cancel()
            activeJob = null
            ++runGeneration
        }
        updateStatus(BootAutoStartPhase.CANCELLED, "已取消开机自启（$reason）", null, gen)
        val preferred = targetScriptIdProvider().takeIf { it.isNotBlank() }
        executor.recordLog(preferred, "BOOT_AUTO_START", "开机自启已取消（原因：$reason）")
    }

    fun isWaitingOrActive(): Boolean {
        val phase = _status.value.phase
        return phase == BootAutoStartPhase.LAUNCHING_APP ||
            phase == BootAutoStartPhase.WAITING_FOR_NETWORK ||
            phase == BootAutoStartPhase.STARTING_SCRIPT
    }

    private suspend fun runSequence(reason: String, generation: Long) {
        val preferredId = targetScriptIdProvider()
        val resolvedEarly = runCatching { executor.resolveTargetScript(preferredId) }
            .onFailure { Timber.w(it, "BootAutoStart early resolveTargetScript failed") }
            .getOrNull()
        val logScriptId = resolvedEarly?.first ?: preferredId.takeIf { it.isNotBlank() }

        // 第一步：无论网络是否就绪，先启动软件（满足“需要先启动软件”）
        updateStatus(BootAutoStartPhase.LAUNCHING_APP, "正在自动启动软件（触发源：$reason）", resolvedEarly?.second, generation)
        val launched = runCatching { executor.launchApp() }
            .onFailure { Timber.w(it, "BootAutoStart launchApp threw") }
            .getOrDefault(false)
        runCatching { executor.ensureFloatingOverlayIfEnabled() }
            .onFailure { Timber.w(it, "BootAutoStart ensureFloatingOverlayIfEnabled threw") }
        executor.recordLog(
            logScriptId,
            "BOOT_AUTO_START",
            "已触发开机自启（$reason），先启动软件：${if (launched) "成功" else "已转入前台通知引导"}",
        )

        // 第二步：若开启网络检测门控，等待网络连接后才能运行脚本
        if (requireNetworkProvider()) {
            val initiallyConnected = runCatching { networkGate.isNetworkConnected() }
                .onFailure { Timber.w(it, "BootAutoStart isNetworkConnected threw") }
                .getOrDefault(false)
            if (!initiallyConnected) {
                updateStatus(BootAutoStartPhase.WAITING_FOR_NETWORK, "软件已启动，暂未检测到网络连接，正在等待联网…", resolvedEarly?.second, generation)
                executor.recordLog(logScriptId, "BOOT_AUTO_START", "软件已启动，当前无网络，等待网络连接后再运行脚本")
                val connected = try {
                    networkGate.awaitNetworkConnected()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Timber.w(e, "BootAutoStart awaitNetworkConnected failed")
                    updateStatus(BootAutoStartPhase.FAILED, "网络等待异常：${e.message ?: e.javaClass.simpleName}", resolvedEarly?.second, generation)
                    executor.recordLog(logScriptId, "BOOT_AUTO_START", "开机自启等待网络异常：${e.message ?: e.javaClass.simpleName}")
                    return
                }
                if (!connected || !currentCoroutineContext().isActive) {
                    updateStatus(BootAutoStartPhase.CANCELLED, "等待网络已中止", resolvedEarly?.second, generation)
                    return
                }
                executor.recordLog(logScriptId, "BOOT_AUTO_START", "已检测到网络连接，准备启动脚本")
            } else {
                executor.recordLog(logScriptId, "BOOT_AUTO_START", "网络已连接，准备启动脚本")
            }
        }

        // 第三步：解析目标脚本、等待底层通道初始化并运行脚本
        val resolved = runCatching { executor.resolveTargetScript(targetScriptIdProvider()) }
            .onFailure { Timber.w(it, "BootAutoStart resolveTargetScript failed") }
            .getOrNull()
        if (resolved == null) {
            updateStatus(BootAutoStartPhase.FAILED, "未找到可运行的脚本，请先导入或创建脚本", null, generation)
            executor.recordLog(logScriptId, "BOOT_AUTO_START", "开机自启失败：未找到任何可运行脚本")
            return
        }
        val (scriptId, scriptName) = resolved
        updateStatus(BootAutoStartPhase.STARTING_SCRIPT, "已检测到网络连接，正在启动脚本「$scriptName」", scriptName, generation)
        try {
            executor.awaitBackendReady()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "BootAutoStart awaitBackendReady threw")
            val errMsg = e.message ?: e.javaClass.simpleName
            updateStatus(BootAutoStartPhase.FAILED, "等待通道就绪异常：$errMsg", scriptName, generation)
            executor.recordLog(scriptId, "BOOT_AUTO_START", "开机自启等待通道就绪异常：$errMsg")
            return
        }

        val startResult = try {
            executor.startScript(scriptId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "BootAutoStart startScript threw for %s", scriptId)
            Result.failure(e)
        }
        startResult.onSuccess { msg ->
            updateStatus(BootAutoStartPhase.RUNNING, msg, scriptName, generation)
            executor.recordLog(scriptId, "BOOT_AUTO_START", "开机自启成功：$msg")
        }.onFailure { err ->
            val errMsg = err.message ?: "启动失败"
            updateStatus(BootAutoStartPhase.FAILED, "脚本启动失败：$errMsg", scriptName, generation)
            executor.recordLog(scriptId, "BOOT_AUTO_START", "开机自启脚本启动失败：$errMsg")
        }
    }

    private fun updateStatus(
        phase: BootAutoStartPhase,
        detail: String,
        scriptName: String?,
        expectedGeneration: Long? = null,
    ) {
        synchronized(jobLock) {
            if (expectedGeneration != null && expectedGeneration != runGeneration) {
                return
            }
            _status.value = BootAutoStartStatus(
                phase = phase,
                detail = detail,
                scriptName = scriptName,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    companion object {
        const val EXTRA_BOOT_AUTO_START = "com.xaxaxax.moonclicker.extra.BOOT_AUTO_START"
        /** 持久化日志统一键名，跨重启可由 UI 与 MCP `get_boot_autostart` 读取。 */
        const val BOOT_LOG_ID = "_system_boot"

        /** 供 JVM 单元测试构造可完全隔离依赖的协调器实例。 */
        internal fun createForTest(
            isEnabled: () -> Boolean,
            requireNetwork: () -> Boolean,
            targetScriptId: () -> String,
            networkGate: BootNetworkGate,
            executor: BootAutoStartExecutor,
            scope: CoroutineScope,
        ): BootAutoStartCoordinator = BootAutoStartCoordinator(
            isEnabledProvider = isEnabled,
            requireNetworkProvider = requireNetwork,
            targetScriptIdProvider = targetScriptId,
            networkGate = networkGate,
            executor = executor,
            scope = scope,
        )
    }
}

/** 基于 Android ConnectivityManager 的实时网络检测门控实现。 */
internal class AndroidBootNetworkGate(
    private val context: Context,
) : BootNetworkGate {

    @Suppress("DEPRECATION")
    override fun isNetworkConnected(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            val hasTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            // 优先要求 NET_CAPABILITY_VALIDATED；在无 Google 连通检测的局域网/国内环境下允许有效传输 + INTERNET 放行
            hasInternet && (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) || hasTransport)
        } else {
            cm.activeNetworkInfo?.isConnected == true
        }
    }.onFailure {
        Timber.w(it, "AndroidBootNetworkGate isNetworkConnected failed")
    }.getOrDefault(false)

    override suspend fun awaitNetworkConnected(pollIntervalMs: Long): Boolean {
        if (isNetworkConnected()) return true
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return awaitByPolling(pollIntervalMs)
        }
        val callbackResult = suspendCancellableCoroutine<Boolean?> { cont ->
            val resumed = AtomicBoolean(false)
            lateinit var callback: ConnectivityManager.NetworkCallback

            fun finish(value: Boolean?, shouldUnregister: Boolean) {
                if (resumed.compareAndSet(false, true)) {
                    if (shouldUnregister) {
                        runCatching { cm.unregisterNetworkCallback(callback) }
                            .onFailure { Timber.w(it, "Failed to unregister boot network callback") }
                    }
                    if (cont.isActive) {
                        cont.resume(value)
                    }
                }
            }

            callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (isNetworkConnected()) {
                        finish(true, shouldUnregister = true)
                    }
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (isNetworkConnected()) {
                        finish(true, shouldUnregister = true)
                    }
                }
            }

            val registered = runCatching {
                cm.registerDefaultNetworkCallback(callback)
                true
            }.onFailure {
                Timber.w(it, "registerDefaultNetworkCallback failed, falling back to polling")
            }.getOrDefault(false)

            if (!registered) {
                // 回调注册失败时返回 null 立即切回轮询兜底，绝不永久挂起
                finish(null, shouldUnregister = false)
                return@suspendCancellableCoroutine
            }

            cont.invokeOnCancellation {
                if (resumed.compareAndSet(false, true)) {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                        .onFailure { Timber.w(it, "Failed to unregister boot network callback on cancel") }
                }
            }
            // 注册回调后再复查一次，避免竞态错过刚连上的网络
            if (isNetworkConnected()) {
                finish(true, shouldUnregister = true)
            }
        }
        return callbackResult ?: awaitByPolling(pollIntervalMs)
    }

    private suspend fun awaitByPolling(pollIntervalMs: Long): Boolean {
        val interval = pollIntervalMs.coerceAtLeast(500L)
        while (currentCoroutineContext().isActive && !isNetworkConnected()) {
            delay(interval)
        }
        return currentCoroutineContext().isActive
    }
}

/** 基于 Android Activity / ScriptSession 的默认开机自启执行器。 */
internal class AndroidBootAutoStartExecutor(
    private val context: Context,
    private val appSettings: AppSettings,
    private val scriptStore: ScriptStore,
    private val scriptSession: ScriptSession,
    private val shizukuManager: ShizukuManager,
    private val logStore: PersistentLogStore,
) : BootAutoStartExecutor {

    override fun launchApp(): Boolean = runCatching {
        val launchIntent = Intent(context, MoonClickerActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
            putExtra(BootAutoStartCoordinator.EXTRA_BOOT_AUTO_START, true)
        }
        context.startActivity(launchIntent)
        true
    }.onFailure {
        Timber.w(it, "BootAutoStart launchApp failed (background launch may be restricted)")
    }.getOrDefault(false)

    override fun ensureFloatingOverlayIfEnabled() {
        if (!appSettings.floatingControlEnabled.value) return
        if (!Settings.canDrawOverlays(context)) return
        runCatching {
            ContextCompat.startForegroundService(context, Intent(context, FloatingControlService::class.java))
        }.onFailure { Timber.w(it, "BootAutoStart start FloatingControlService failed") }
    }

    override fun resolveTargetScript(preferredScriptId: String): Pair<String, String>? {
        val scripts = scriptStore.scripts.value
        val matched = if (preferredScriptId.isNotBlank()) {
            scripts.firstOrNull { it.id == preferredScriptId } ?: scripts.firstOrNull()
        } else {
            scripts.firstOrNull()
        }
        return matched?.let { it.id to it.name }
    }

    override suspend fun awaitBackendReady(maxWaitMs: Long) {
        if (shizukuManager.statusFlow.value.isConnected) return
        withTimeoutOrNull(maxWaitMs) {
            while (isActive) {
                runCatching { shizukuManager.refreshAccess() }
                    .onFailure { Timber.w(it, "BootAutoStart refreshAccess failed") }
                if (shizukuManager.statusFlow.value.isConnected) break
                delay(1_000L)
            }
        }
    }

    override suspend fun startScript(scriptId: String): Result<String> {
        val script = scriptStore.scripts.value.firstOrNull { it.id == scriptId }
            ?: return Result.failure(IllegalStateException("脚本不存在：$scriptId"))
        val outcome = scriptSession.run(
            script = script,
            target = scriptSession.defaultTargetFor(script),
            triggerSource = RunTriggerSource.SCHEDULED,
        )
        return when (outcome) {
            is ScriptStartOutcome.Started -> Result.success("已自动运行脚本「${script.name}」")
            is ScriptStartOutcome.AlreadyRunning -> Result.success("脚本「${script.name}」已在运行中")
            is ScriptStartOutcome.DisplayBusy -> Result.failure(IllegalStateException("目标屏幕已被 ${outcome.scriptId} 占用"))
            is ScriptStartOutcome.Failed -> Result.failure(IllegalStateException(outcome.message))
        }
    }

    override fun recordLog(scriptId: String?, tag: String, message: String) {
        logStore.appendSystem(BootAutoStartCoordinator.BOOT_LOG_ID, tag, message)
        if (!scriptId.isNullOrBlank() && scriptId != BootAutoStartCoordinator.BOOT_LOG_ID) {
            logStore.appendSystem(scriptId, tag, message)
        }
        Timber.i("[%s] %s", tag, message)
    }
}
