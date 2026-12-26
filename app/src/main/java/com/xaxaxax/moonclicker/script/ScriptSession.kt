package com.xaxaxax.moonclicker.script

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import com.xaxaxax.moonclicker.core.readDisplayInfo
import com.xaxaxax.moonclicker.vision.DisplayCalibrationCoordinator
import com.xaxaxax.moonclicker.vision.DisplayCalibrationEvent
import com.xaxaxax.moonclicker.vision.DisplayCalibrationState
import com.xaxaxax.moonclicker.vision.DisplayCoordinateGeometry
import com.xaxaxax.moonclicker.vision.DisplayGeometrySnapshot
import com.xaxaxax.moonclicker.BuildConfig
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.engine.ScriptEngine
import com.xaxaxax.moonclicker.engine.ScriptRun
import com.xaxaxax.moonclicker.engine.ScriptStartResult
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.OcrManager
import com.xaxaxax.moonclicker.core.DisplayConfig
import com.xaxaxax.moonclicker.notification.ScriptStatusNotifier
import com.xaxaxax.moonclicker.overlay.FloatingControlService
import com.xaxaxax.moonclicker.ui.displaydetail.FullscreenDisplayActivity
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import com.xaxaxax.moonclicker.shizuku.createVirtualDisplay
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/** 一支腳本目前（或最後一次）執行的狀態。 */
data class ScriptSessionState(
    val script: Script? = null,
    val displayId: Int? = null,
    val runState: EngineRunState = EngineRunState.Idle,
    /** 還沒進到引擎就失敗了（Shizuku 沒連上、目標顯示器被佔用…）。 */
    val startFailure: String? = null,
) {
    val isRunning: Boolean
        get() = runState is EngineRunState.Running || runState is EngineRunState.Starting
}

/** 腳本 [scriptId] 以 `log(...)` 送出的一行。 */
data class ScriptLogLine(val scriptId: String, val line: String)

/** [ScriptSession.run] 的結果。 */
sealed interface ScriptStartOutcome {
    data object Started : ScriptStartOutcome

    /** 同一支腳本同時只跑一份。 */
    data object AlreadyRunning : ScriptStartOutcome

    /** 目標顯示器上已有別的腳本在跑。 */
    data class DisplayBusy(val displayId: Int, val scriptId: String) : ScriptStartOutcome

    data class Failed(val message: String) : ScriptStartOutcome
}

/**
 * 所有腳本的執行。不同顯示器上的腳本可以同時跑（每個顯示器一支，見 [ScriptEngine]）；
 * 同一支腳本同時只跑一份。每支執行中的腳本各有一則通知。
 *
 * 顯示器的生命週期不屬於這裡：需要時會建，但**結束時不銷毀**——那是 Displays 頁的事。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ScriptSession @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val shizukuManager: ShizukuManager,
    private val notifier: ScriptStatusNotifier,
    private val settings: AppSettings,
    private val ocrManager: OcrManager,
    private val logStore: PersistentLogStore,
    private val displayReclaimer: VirtualDisplayReclaimer,
    private val runHistoryStore: ScriptRunHistoryStore,
    private val crashLogManager: CrashLogManager,
) {
    private data class Run(val script: Script, val displayId: Int, val engine: ScriptEngine)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycleHookDispatcher = ScriptLifecycleHookDispatcher(
        logStore = logStore,
        onNotify = { title, text -> notifier.showScriptMessage(title, text) },
    )

    /** 每支腳本最後一次執行，以腳本 id 為鍵。結束後留著，畫面才看得到結局。 */
    private val runs = MutableStateFlow<Map<String, Run>>(emptyMap())
    private val startFailures = MutableStateFlow<Map<String, String>>(emptyMap())
    private var lastLaunched: Pair<Script, ScriptTarget>? = null
    private val physicalMirrorHeldForScript = AtomicBoolean(false)

    /** 序列化啟動：檢查「這支腳本是否在跑」與啟動之間不能插進另一次啟動。 */
    private val startMutex = Mutex()

    /** 以腳本 id 為鍵。沒執行過、也沒啟動失敗過的腳本不在裡面。 */
    val states: StateFlow<Map<String, ScriptSessionState>> =
        combine(
            runs.flatMapLatest { map ->
                if (map.isEmpty()) {
                    flowOf(emptyMap())
                } else {
                    combine(map.map { (id, run) -> run.engine.state.map { id to (run to it.runState) } }) { it.toMap() }
                }
            },
            startFailures,
        ) { running, failures ->
            (running.keys + failures.keys).associateWith { id ->
                val run = running[id]
                ScriptSessionState(
                    script = run?.first?.script,
                    displayId = run?.first?.displayId,
                    runState = run?.second ?: EngineRunState.Idle,
                    startFailure = failures[id],
                )
            }
        }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    val isAnyRunning: StateFlow<Boolean> =
        states.map { map -> map.values.any { it.isRunning } }.stateIn(scope, SharingStarted.Eagerly, false)

    val isAnyPaused: StateFlow<Boolean> =
        runs.flatMapLatest { map ->
            val active = map.values.filter { it.engine.isRunning }
            if (active.isEmpty()) flowOf(false)
            else combine(active.map { it.engine.isPaused }) { arr -> arr.any { it } }
        }.stateIn(scope, SharingStarted.Eagerly, false)

    /** 執行中的腳本 id。 */
    val runningScriptIds: Flow<List<String>> =
        states.map { map -> map.filterValues { it.isRunning }.keys.toList() }.distinctUntilChanged()

    private val _logLines = MutableSharedFlow<ScriptLogLine>(extraBufferCapacity = 256)

    /** 所有腳本送出的 log，帶著腳本 id。 */
    val logLines: SharedFlow<ScriptLogLine> = _logLines.asSharedFlow()

    /** 每支腳本最近一次執行的日誌環形緩衝（上限 500 行），供詳情頁即時檢視與匯出。 */
    private val logHistory = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    fun logsOf(scriptId: String): Flow<List<String>> = kotlinx.coroutines.flow.flow {
        val initial = logStore.readLines(scriptId, limit = 1000)
        logHistory.update { map -> map + (scriptId to initial) }
        emit(initial)
        logStore.logUpdates.collect { updatedId ->
            if (updatedId == scriptId) {
                val latest = logStore.readLines(scriptId, limit = 1000)
                logHistory.update { map -> map + (scriptId to latest) }
                emit(latest)
            }
        }
    }.distinctUntilChanged()

    fun logFilePath(scriptId: String): String = logStore.logFilePath(scriptId)

    fun clearLogs(scriptId: String) {
        logStore.clear(scriptId)
        logHistory.update { it + (scriptId to emptyList()) }
    }

    /** 每支腳本最後一次執行的 log 轉送。換下一次執行時取消。 */
    private val logJobs = HashMap<String, Job>()

    /** 每支腳本最後一次執行的終態監聽，用於自動落盤結束時間與退出原因。 */
    private val historyJobs = HashMap<String, Job>()

    /** 主動觸發停止時預先標記的退出原因（手動/定時/超時）。 */
    private val pendingStopReasons = java.util.concurrent.ConcurrentHashMap<String, RunExitReason>()

    /** M2-5 虚拟屏/实体屏旋转与分辨率变更坐标自校准协调器。 */
    val calibrationCoordinator: DisplayCalibrationCoordinator =
        DisplayCalibrationCoordinator.forContext(context, logStore)

    private val calibrationListenerLock = Any()
    private var displayCalibrationListener: DisplayManager.DisplayListener? = null

    init {
        displayReclaimer.registerActiveDisplayProvider {
            runs.value.values.filter { it.engine.isRunning }.map { it.displayId }.toSet()
        }
        // 启动自愈：自动收敛上次进程异常退出遗留的 RUNNING 运行历史记录，并回收孤儿虚拟屏/镜像租约
        scope.launch {
            runCatching {
                val recovered = runHistoryStore.recoverInterruptedRuns()
                if (recovered > 0) Timber.i("Recovered %d interrupted script run history records", recovered)
            }.onFailure { Timber.w(it, "Startup run history recovery failed") }
            runCatching { displayReclaimer.reclaimOrphans(trigger = "app_startup", includeAllIdleManaged = false) }
                .onFailure { Timber.w(it, "Startup orphan display reclaim failed") }
        }
        scope.launch {
            var shown = emptySet<String>()
            combine(states, isAnyPaused) { map, _ -> map }.collect { map ->
                val running = map.filterValues { it.isRunning && it.script != null }
                running.forEach { (id, state) ->
                    val paused = runs.value[id]?.engine?.isPaused?.value == true
                    notifier.showRunning(id, state.script!!.name, state.displayId, isPaused = paused)
                }
                (shown - running.keys).forEach(notifier::cancelRunning)
                shown = running.keys
            }
        }

        // 執行期間持有 UserService 的租約：引擎直接拿著 service 用，不經過 withService，
        // 跑在實體螢幕上時也沒有 VD 能讓服務端知道有人在用。
        scope.launch {
            var holding = false
            isAnyRunning.collect { running ->
                if (running && !holding) {
                    shizukuManager.leases.acquire()
                    registerDisplayCalibrationListener()
                    if (settings.floatingControlEnabled.value) FloatingControlService.show(context)
                }
                if (!running && holding) {
                    unregisterDisplayCalibrationListener()
                    if (physicalMirrorHeldForScript.compareAndSet(true, false)) {
                        runCatching { shizukuManager.service?.releaseDisplayMirror(0) }
                            .onFailure { Timber.w(it, "Failed to release physical display mirror on script stop") }
                        displayReclaimer.releaseMirrorLease(0)
                    }
                    shizukuManager.leases.release()
                }
                holding = running
            }
        }
    }

    fun stateOf(scriptId: String): Flow<ScriptSessionState> =
        states.map { it[scriptId] ?: ScriptSessionState() }.distinctUntilChanged()

    // 直接問引擎：[states] 是非同步合成的，剛啟動的那一刻還沒跟上。
    fun isRunning(scriptId: String): Boolean = runs.value[scriptId]?.engine?.isRunning == true

    /** 每支執行過的腳本最後一次執行以 `data.set` 發佈的鍵值，以腳本 id 為鍵。 */
    val allSharedData: Flow<Map<String, Map<String, Any>>> =
        runs.flatMapLatest { map ->
            if (map.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(map.map { (id, run) -> run.engine.sharedData.map { id to it } }) { it.toMap() }
            }
        }

    /** [scriptId] 目前（或最後一次）執行以 `data.set` 發佈的鍵值。 */
    fun sharedData(scriptId: String): Flow<Map<String, Any>> =
        runs.map { it[scriptId]?.engine }.distinctUntilChanged()
            .flatMapLatest { it?.sharedData ?: flowOf(emptyMap()) }

    /** 只读预检目标显示器的存在性、镜像激活状态与 Surface 有效尺寸（无副作用，供 MCP 与排障调用）。 */
    suspend fun preflightDisplay(displayId: Int = 0, requireVision: Boolean = true): DisplayPreflightResult {
        val result = shizukuManager.withService { service ->
            DisplayPreflightChecker(ServiceDisplayPreflightPort(service))
                .inspect(displayId = displayId, requireVision = requireVision)
        }
        return result.getOrElse { err ->
            if (err is CancellationException) throw err
            Timber.w(err, "Display preflight failed for display=%d", displayId)
            DisplayPreflightResult(
                ready = false,
                displayId = displayId,
                hasVision = false,
                failureCode = PreflightFailureCode.SERVICE_UNAVAILABLE,
                message = "底层注入/截屏服务未连接，无法执行画面预检",
            )
        }
    }

    /** `script.json` 說了就照它；模擬器適配模式或不支援虛擬屏的模式一律改跑本機實體螢幕。 */
    fun defaultTargetFor(script: Script): ScriptTarget {
        if (settings.emulatorAdaptMode.value || !settings.workMode.value.supportsVirtualDisplay) {
            return ScriptTarget.PhysicalDisplay
        }
        return script.display?.let { ScriptTarget.NewVirtual(it) } ?: ScriptTarget.PhysicalDisplay
    }

    fun start(
        script: Script,
        target: ScriptTarget = defaultTargetFor(script),
        triggerSource: RunTriggerSource = RunTriggerSource.MANUAL,
    ) {
        scope.launch { run(script, target, triggerSource) }
    }

    /** 啟動並等到引擎答覆。失敗原因也會記在 [states] 裡給畫面顯示。 */
    suspend fun run(
        script: Script,
        target: ScriptTarget = defaultTargetFor(script),
        triggerSource: RunTriggerSource = RunTriggerSource.MANUAL,
    ): ScriptStartOutcome =
        startMutex.withLock {
            val outcome = launchRun(script, target, triggerSource)
            startFailures.update { failures ->
                when (outcome) {
                    is ScriptStartOutcome.Started -> failures - script.id
                    is ScriptStartOutcome.AlreadyRunning -> failures
                    is ScriptStartOutcome.DisplayBusy ->
                        failures + (script.id to "Display ${outcome.displayId} is running ${outcome.scriptId}")
                    is ScriptStartOutcome.Failed -> failures + (script.id to outcome.message)
                }
            }
            outcome
        }

    private suspend fun launchRun(
        script: Script,
        target: ScriptTarget,
        triggerSource: RunTriggerSource,
    ): ScriptStartOutcome {
        if (isRunning(script.id)) return ScriptStartOutcome.AlreadyRunning
        if (script.uniqueId == null) {
            val msg = "Script is missing a uniqueId in script.json"
            runHistoryStore.recordStartFailure(script.id, script.name, -1, triggerSource, msg)
            return ScriptStartOutcome.Failed(msg)
        }

        val result = shizukuManager.withService { service ->
            val displayId = resolveDisplay(service, target)
                ?: return@withService ScriptStartOutcome.Failed("Target display not found")

            val preflight = DisplayPreflightChecker(ServiceDisplayPreflightPort(service))
                .checkAndPrepare(displayId = displayId, requireVision = target.hasVision)
            if (!preflight.ready) {
                logStore.appendSystem(
                    script.id,
                    "PREFLIGHT",
                    "ERROR 启动前画面预检失败 (${preflight.failureCode?.name ?: "UNKNOWN"}): ${preflight.message}",
                )
                runHistoryStore.recordStartFailure(script.id, script.name, displayId, triggerSource, preflight.message)
                return@withService ScriptStartOutcome.Failed(preflight.message)
            }
            if (preflight.acquiredNewMirror) {
                physicalMirrorHeldForScript.set(true)
                displayReclaimer.recordMirrorLease(0, script.id)
            }
            logStore.appendSystem(script.id, "PREFLIGHT", preflight.message)

            fun releaseNewMirrorOnAbort() {
                if (preflight.acquiredNewMirror && physicalMirrorHeldForScript.compareAndSet(true, false)) {
                    runCatching { service.releaseDisplayMirror(0) }
                        .onFailure { Timber.w(it, "Failed to release physical display mirror on start abort") }
                    displayReclaimer.releaseMirrorLease(0)
                }
            }

            val started = ScriptEngine.start(
                context = context,
                service = service,
                run = ScriptRun(
                    scriptId = script.id,
                    scriptDir = script.dir,
                    displayId = displayId,
                    hasVision = preflight.hasVision,
                    ocr = ocrManager.runtime(),
                ),
                onNotify = { title, text -> notifier.showScriptMessage(title, text) },
                onOpenUri = ::openUri,
            )
            when (started) {
                is ScriptStartResult.Started -> {
                    pendingStopReasons.remove(script.id)
                    val record = runHistoryStore.recordStart(
                        scriptId = script.id,
                        scriptName = script.name,
                        displayId = displayId,
                        triggerSource = triggerSource,
                    )
                    val baselineSnapshot = readCurrentDisplaySnapshot(displayId)
                        ?: DisplayGeometrySnapshot(
                            surfaceWidth = preflight.surfaceWidth,
                            surfaceHeight = preflight.surfaceHeight,
                            rotation = 0,
                        )
                    calibrationCoordinator.registerDisplay(displayId, baselineSnapshot)
                    forwardLog(started.engine, triggerSource)
                    observeRunCompletion(script, displayId, record.runId, started.engine)
                    lastLaunched = script to target
                    runs.update { it + (script.id to Run(script, displayId, started.engine)) }
                }

                is ScriptStartResult.DisplayBusy -> {
                    releaseNewMirrorOnAbort()
                    return@withService ScriptStartOutcome.DisplayBusy(started.displayId, started.scriptId)
                }

                is ScriptStartResult.Failed -> {
                    releaseNewMirrorOnAbort()
                    runHistoryStore.recordStartFailure(script.id, script.name, displayId, triggerSource, started.message)
                    return@withService ScriptStartOutcome.Failed(started.message)
                }
            }
            if (target.hasVision && settings.autoOpenFullscreen.value) openFullscreen(displayId)
            ScriptStartOutcome.Started
        }
        return result.getOrElse { err ->
            if (err is CancellationException) throw err
            Timber.w(err, "Script start failed because backend service is unavailable: script=%s", script.id)
            val msg = "Shizuku service unavailable"
            runHistoryStore.recordStartFailure(script.id, script.name, -1, triggerSource, msg)
            ScriptStartOutcome.Failed(msg)
        }
    }

    /** 監聽引擎進入終態（正常完成 / 報錯 / 停止）並自動落盤運行耗時、退出原因與 Lua 異常診斷報告。 */
    private fun observeRunCompletion(script: Script, displayId: Int, runId: String, engine: ScriptEngine) {
        val scriptId = script.id
        historyJobs.remove(scriptId)?.cancel()
        historyJobs[scriptId] = scope.launch {
            val terminal = engine.state.map { it.runState }.first { st ->
                st is EngineRunState.Finished || st is EngineRunState.Error || st is EngineRunState.Stopped
            }
            try {
                val (reason, errSummary) = when (terminal) {
                    is EngineRunState.Finished -> RunExitReason.NORMAL to null
                    is EngineRunState.Error -> RunExitReason.CRASH to terminal.message
                    is EngineRunState.Stopped -> (pendingStopReasons.remove(scriptId) ?: RunExitReason.MANUAL_STOP) to null
                    else -> RunExitReason.MANUAL_STOP to null
                }
                if (terminal is EngineRunState.Error) {
                    val reportFile = runCatching {
                        crashLogManager.writeLuaError(
                            scriptId = scriptId,
                            scriptName = script.name,
                            rawError = terminal.message,
                            scriptDir = script.dir,
                            displayId = displayId,
                            appVersionName = BuildConfig.VERSION_NAME,
                            appVersionCode = BuildConfig.VERSION_CODE,
                        )
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        Timber.w(err, "Failed to write Lua crash report for script=%s", scriptId)
                    }.getOrNull()
                    if (reportFile != null) {
                        logStore.appendSystem(scriptId, "CRASH", "已归档 Lua 异常报告: ${reportFile.name}")
                    }
                }
                val finished = runCatching {
                    runHistoryStore.recordFinish(
                        scriptId = scriptId,
                        runId = runId,
                        exitReason = reason,
                        errorSummary = errSummary,
                    )
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    Timber.w(err, "Failed to record run finish for script=%s runId=%s", scriptId, runId)
                }.getOrNull()
                val durStr = finished?.let { ScriptRunHistoryFormatter.formatDuration(it.durationMs) } ?: "0s"
                val suffix = errSummary?.let { " | $it" }.orEmpty()
                logStore.appendSystem(scriptId, "SESSION", "脚本结束 (${reason.label}, 耗时 $durStr)$suffix")
                val durationMs = finished?.durationMs ?: 0L
                if (terminal is EngineRunState.Error) {
                    dispatchLifecycleHookSafely(
                        LifecycleHookContext(
                            scriptId = scriptId,
                            scriptName = script.name,
                            scriptDir = script.dir,
                            event = LifecycleHookEvent.ON_ERROR,
                            reason = reason.label,
                            errorMessage = errSummary.orEmpty(),
                            durationMs = durationMs,
                        ),
                    )
                }
                dispatchLifecycleHookSafely(
                    LifecycleHookContext(
                        scriptId = scriptId,
                        scriptName = script.name,
                        scriptDir = script.dir,
                        event = LifecycleHookEvent.ON_STOP,
                        reason = reason.label,
                        errorMessage = errSummary.orEmpty(),
                        durationMs = durationMs,
                    ),
                )
            } finally {
                val stillRunningOnDisplay = runs.value.values.any {
                    it.script.id != scriptId && it.displayId == displayId && it.engine.isRunning
                }
                if (!stillRunningOnDisplay) {
                    calibrationCoordinator.unregisterDisplay(displayId)
                }
            }
        }
    }

    /** 手动或由外部事件注入显示器几何变更，立即触发坐标自校准并通知该屏上所有运行中脚本。 */
    fun onDisplayGeometryUpdated(
        displayId: Int,
        snapshot: DisplayGeometrySnapshot,
    ): DisplayCalibrationEvent? {
        val activeScripts = runs.value.values
            .filter { it.displayId == displayId && it.engine.isRunning }
            .map { it.script.id }
        return calibrationCoordinator.onDisplayChanged(displayId, snapshot, activeScripts)
    }

    /** 主动重新读取显示器实时几何并同步校准状态。 */
    fun recalibrateDisplay(displayId: Int): DisplayCalibrationState? {
        readCurrentDisplaySnapshot(displayId)?.let { snap ->
            onDisplayGeometryUpdated(displayId, snap)
        }
        return calibrationCoordinator.stateFor(displayId)
    }

    private fun readCurrentDisplaySnapshot(displayId: Int): DisplayGeometrySnapshot? {
        val info = runCatching { context.readDisplayInfo(displayId) }.getOrNull() ?: return null
        if (info.width <= 0 || info.height <= 0) return null
        val rot = DisplayCoordinateGeometry.normalizeQuarterTurns(info.rotation)
        val surfW = if (rot == 1 || rot == 3) info.height else info.width
        val surfH = if (rot == 1 || rot == 3) info.width else info.height
        return DisplayGeometrySnapshot(
            surfaceWidth = surfW,
            surfaceHeight = surfH,
            rotation = rot,
            densityDpi = info.densityDpi,
        )
    }

    private fun registerDisplayCalibrationListener() {
        synchronized(calibrationListenerLock) {
            if (displayCalibrationListener != null) return
            val dm = runCatching { context.getSystemService(DisplayManager::class.java) }.getOrNull() ?: return
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit

                override fun onDisplayRemoved(displayId: Int) {
                    calibrationCoordinator.unregisterDisplay(displayId)
                }

                override fun onDisplayChanged(displayId: Int) {
                    readCurrentDisplaySnapshot(displayId)?.let { snap ->
                        onDisplayGeometryUpdated(displayId, snap)
                    }
                }
            }
            val handler = runCatching { Looper.getMainLooper()?.let { Handler(it) } }.getOrNull()
            runCatching {
                dm.registerDisplayListener(listener, handler)
                displayCalibrationListener = listener
            }.onFailure { Timber.w(it, "Failed to register DisplayCalibrationListener") }
        }
    }

    private fun unregisterDisplayCalibrationListener() {
        synchronized(calibrationListenerLock) {
            val listener = displayCalibrationListener ?: return
            displayCalibrationListener = null
            val dm = runCatching { context.getSystemService(DisplayManager::class.java) }.getOrNull() ?: return
            runCatching { dm.unregisterDisplayListener(listener) }
                .onFailure { Timber.w(it, "Failed to unregister DisplayCalibrationListener") }
        }
    }

    /** 只在 [startMutex] 內呼叫。 */
    private fun forwardLog(engine: ScriptEngine, triggerSource: RunTriggerSource = RunTriggerSource.MANUAL) {
        val scriptId = engine.run.scriptId
        logJobs.remove(scriptId)?.cancel()
        val startLine = logStore.appendSystem(
            scriptId,
            "SESSION",
            "脚本启动 (display=${engine.run.displayId}, source=${triggerSource.label})",
        )
        logHistory.update { map ->
            val prev = map[scriptId] ?: logStore.readLines(scriptId, limit = 500).dropLast(1)
            val next = (prev + startLine).takeLast(500)
            map + (scriptId to next)
        }
        logJobs[scriptId] = scope.launch {
            engine.logLines.collect { line ->
                val stamped = logStore.append(scriptId, line)
                logHistory.update { map ->
                    val prev = map[scriptId].orEmpty()
                    val next = if (prev.size >= 500) {
                        prev.drop(prev.size - 500 + 1) + stamped
                    } else {
                        prev + stamped
                    }
                    map + (scriptId to next)
                }
                _logLines.emit(ScriptLogLine(scriptId, line))
            }
        }
    }

    fun stop(scriptId: String, reason: RunExitReason = RunExitReason.MANUAL_STOP) {
        pendingStopReasons[scriptId] = reason
        logStore.appendSystem(scriptId, "SESSION", "收到停止指令 (${reason.label})")
        scope.launch {
            val run = runs.value[scriptId] ?: return@launch
            stopEngineSafely(run)
        }
    }

    fun stopAll(reason: RunExitReason = RunExitReason.MANUAL_STOP) {
        val snapshot = runs.value.values.toList()
        snapshot.forEach { run ->
            pendingStopReasons[run.script.id] = reason
            if (run.engine.isRunning) {
                logStore.appendSystem(run.script.id, "SESSION", "收到全部停止指令 (${reason.label})")
            }
        }
        scope.launch {
            snapshot.forEach { run -> stopEngineSafely(run) }
        }
    }

    fun pause(scriptId: String? = null) {
        runs.value.filterKeys { scriptId == null || it == scriptId }.values
            .filter { it.engine.isRunning && !it.engine.isPaused.value }
            .forEach { run ->
                run.engine.pause()
                dispatchLifecycleHookAsync(run.script, LifecycleHookEvent.ON_PAUSE, reason = "已暂停")
            }
    }

    fun resume(scriptId: String? = null) {
        runs.value.filterKeys { scriptId == null || it == scriptId }.values
            .filter { it.engine.isRunning && it.engine.isPaused.value }
            .forEach { run ->
                run.engine.resume()
                dispatchLifecycleHookAsync(run.script, LifecycleHookEvent.ON_RESUME, reason = "已恢复")
            }
    }

    fun togglePauseAll() {
        val active = runs.value.values.filter { it.engine.isRunning }
        if (active.isEmpty()) return
        val shouldPause = active.none { it.engine.isPaused.value }
        val event = if (shouldPause) LifecycleHookEvent.ON_PAUSE else LifecycleHookEvent.ON_RESUME
        val reason = if (shouldPause) "已暂停" else "已恢复"
        active.filter { it.engine.isPaused.value != shouldPause }.forEach { run ->
            run.engine.setPaused(shouldPause)
            dispatchLifecycleHookAsync(run.script, event, reason = reason)
        }
    }

    private suspend fun stopEngineSafely(run: Run) {
        runCatching { run.engine.stop() }
            .onFailure { err ->
                if (err is CancellationException) throw err
                Timber.w(err, "Failed to stop script engine: script=%s", run.script.id)
            }
    }

    private suspend fun dispatchLifecycleHookSafely(ctx: LifecycleHookContext) {
        runCatching { lifecycleHookDispatcher.dispatch(ctx) }
            .onFailure { err ->
                if (err is CancellationException) throw err
                Timber.w(err, "Lifecycle hook %s failed for script=%s", ctx.event.name, ctx.scriptId)
            }
    }

    private fun dispatchLifecycleHookAsync(script: Script, event: LifecycleHookEvent, reason: String) {
        scope.launch {
            dispatchLifecycleHookSafely(
                LifecycleHookContext(
                    scriptId = script.id,
                    scriptName = script.name,
                    scriptDir = script.dir,
                    event = event,
                    reason = reason,
                ),
            )
        }
    }

    fun activeDisplayId(): Int? =
        runs.value.values.firstOrNull { it.engine.isRunning }?.displayId

    fun restartLastScript() {
        val (script, target) = lastLaunched ?: return
        start(script, target, triggerSource = RunTriggerSource.RESTART)
    }

    /**
     * 給需要「真的停了才能做下一步」的呼叫端用（見 WorkbenchServer 的 `POST /run/stop`：
     * webview 收到成功回應就會立刻送下一個 start，[states] 還沒翻成非 running 就會被擋下）。
     *
     * [ScriptEngine.stop] 返回時引擎已經停了，但 [states] 是非同步合成的，這裡等它跟上（或逾時）。
     *
     * @param scriptId null 表示全部。
     */
    suspend fun stopAndAwait(
        scriptId: String? = null,
        timeoutMs: Long = 3000,
        reason: RunExitReason = RunExitReason.MANUAL_STOP,
    ) {
        val targets = runs.value.filterKeys { scriptId == null || it == scriptId }
        val activeTargets = targets.filterKeys(::isRunning)
        if (activeTargets.isEmpty()) return
        activeTargets.keys.forEach { id ->
            pendingStopReasons[id] = reason
            logStore.appendSystem(id, "SESSION", "收到停止指令 (${reason.label})")
        }
        activeTargets.values.forEach { run -> stopEngineSafely(run) }
        withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
            states.first { map -> activeTargets.keys.none { map[it]?.isRunning == true } }
        }
    }

    /**
     * 把 target 解析成實際的 displayId。
     *
     * [ScriptTarget.NewVirtual] 會先照 [DisplayConfig.name]（腳本的 `uniqueId`）找現有虛擬顯示
     * 再沿用——腳本存的是「要一個屬於自己、長這樣的顯示器」，不是某個必然會過期的 id，
     * 也不該跟另一個剛好同尺寸的腳本共用。
     * 名稱對得上但尺寸/densityDpi 不同（腳本改了 `script.json`）時，resize 既有的那個，
     * 不銷毀重建——保留 displayId，正在依附它的 consumer 才不會斷線。
     */
    internal fun resolveDisplay(service: IMoonClickerService, target: ScriptTarget): Int? =
        resolveDisplayId(service, target)?.also { displayId ->
            // 在腳本啟動 app 之前設定：IME policy 只影響之後才開始的輸入。沿用的既有顯示器上
            // 已經開著的 app 不受影響，要重新啟動才會套用。
            // 仅对虚拟显示器调整虚拟键盘策略，回退到实体屏 (displayId == 0) 时不修改本机输入法
            if (target is ScriptTarget.NewVirtual && displayId != 0) {
                runCatching { service.setDisplayKeyboardEnabled(displayId, target.config.keyboard) }
                    .onFailure { Timber.e(it, "setDisplayKeyboardEnabled failed") }
                val effectiveFps = DisplayConfig.normalizeFps(
                    if (target.config.maxFps > 0) target.config.maxFps else runCatching { settings.virtualDisplayMaxFps.value }.getOrDefault(0),
                )
                if (effectiveFps > 0) {
                    runCatching { service.setVirtualDisplayFrameRate(displayId, effectiveFps.toFloat()) }
                        .onFailure { Timber.w(it, "setVirtualDisplayFrameRate failed") }
                }
            }
        }

    private fun resolveDisplayId(service: IMoonClickerService, target: ScriptTarget): Int? =
        when (target) {
            is ScriptTarget.PhysicalDisplay -> 0
            is ScriptTarget.ExistingVirtual -> target.displayId
            is ScriptTarget.NewVirtual -> {
                if (settings.emulatorAdaptMode.value || !settings.workMode.value.supportsVirtualDisplay) {
                    Timber.i("Emulator/local mode active: routing script to physical display 0")
                    0
                } else {
                    val existing = runCatching { service.virtualDisplays.toList() }.getOrDefault(
                        emptyList()
                    )
                    val matchByName = existing.firstOrNull { id ->
                        runCatching { service.getDisplayInfo(id)?.name }.getOrNull() == target.config.name
                    }
                    val resolved = when {
                        matchByName == null ->
                            runCatching { service.createVirtualDisplay(target.config, settings.virtualDeviceEnabled.value) }
                                .onFailure { Timber.e(it, "createVirtualDisplay failed") }
                                .getOrNull()
                                ?.takeIf { it >= 0 }
                                ?.also { createdId -> displayReclaimer.recordVirtualDisplayLease(createdId, target.config.name) }

                        matchesConfig(service, matchByName, target.config) -> matchByName

                        else -> runCatching {
                            service.resizeVirtualDisplay(
                                matchByName,
                                target.config.width,
                                target.config.height,
                                target.config.densityDpi,
                            )
                        }.getOrDefault(false).takeIf { it }?.let {
                            onDisplayGeometryUpdated(
                                matchByName,
                                DisplayGeometrySnapshot(
                                    surfaceWidth = target.config.width,
                                    surfaceHeight = target.config.height,
                                    rotation = 0,
                                    densityDpi = target.config.densityDpi,
                                ),
                            )
                            matchByName
                        }
                    }
                    if (resolved == null) {
                        Timber.w("Virtual display unavailable, falling back to physical display 0")
                        0
                    } else {
                        resolved
                    }
                }
            }
        }

    /**
     * 現有虛擬顯示的建立尺寸與 densityDpi 是否跟腳本要求的一致。
     *
     * 比建立尺寸（[com.xaxaxax.moonclicker.MoonClickerDisplayInfo.surfaceWidth]），不比
     * `getDisplaySurfaceSize`：後者是影格尺寸，VD 上的 app 宣告橫向時會互換長寬。
     * 精確比對，不接受長寬互換：接受的話，以 2400x1080 建立的顯示器會被拿去滿足 1080x2400
     * 的請求，腳本就跑在 surface 幾何相反的顯示器上（見 ADR-0012）。
     */
    private fun matchesConfig(service: IMoonClickerService, displayId: Int, config: DisplayConfig): Boolean {
        val info = runCatching { service.getDisplayInfo(displayId) }.getOrNull() ?: return false
        return info.surfaceWidth == config.width && info.surfaceHeight == config.height &&
            info.densityDpi == config.densityDpi
    }

    internal fun openFullscreen(displayId: Int): Boolean =
        runCatching {
            context.startActivity(
                Intent(context, FullscreenDisplayActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("displayId", displayId),
            )
            true
        }.onFailure { err ->
            Timber.w(err, "Failed to auto-open FullscreenDisplayActivity for display=%d", displayId)
        }.getOrDefault(false)

    private fun openUri(uri: String) = context.openIntentUri(uri)
}

internal fun isSafeIntentUri(uri: String): Boolean {
    val trimmed = uri.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
    return true
}

/** Lua `device.open_uri` 的實作。 */
internal fun Context.openIntentUri(uri: String) {
    if (!isSafeIntentUri(uri)) {
        Timber.w("device.open_uri rejected blank or control-char uri")
        return
    }
    try {
        val intent = Intent.parseUri(uri.trim(), Intent.URI_INTENT_SCHEME)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    } catch (e: Exception) {
        Timber.e(e, "device.open_uri failed for %s", uri)
    }
}
