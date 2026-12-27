package com.xaxaxax.moonclicker.workbench

import android.os.Build
import com.xaxaxax.moonclicker.BuildConfig
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.CrashLogEntry
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.core.CrashReportKind
import com.xaxaxax.moonclicker.core.CustomComponent
import com.xaxaxax.moonclicker.core.CustomComponentManager
import com.xaxaxax.moonclicker.core.OcrManager
import com.xaxaxax.moonclicker.core.PikafishNnueManager
import com.xaxaxax.moonclicker.core.PikafishNnueState
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.overlay.FloatingScreenshotStore
import com.xaxaxax.moonclicker.overlay.OverlayMirrorCoordinator
import com.xaxaxax.moonclicker.overlay.OverlayMirrorState
import com.xaxaxax.moonclicker.permission.SystemHealthService
import com.xaxaxax.moonclicker.permission.SystemHealthSnapshot
import com.xaxaxax.moonclicker.script.ReplManager
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.BootAutoStartCoordinator
import com.xaxaxax.moonclicker.script.BootAutoStartPhase
import com.xaxaxax.moonclicker.script.DisplayPreflightResult
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.RunExitReason
import com.xaxaxax.moonclicker.script.RunTriggerSource
import com.xaxaxax.moonclicker.script.ScriptRunHistoryStore
import com.xaxaxax.moonclicker.script.ScriptRunRecord
import com.xaxaxax.moonclicker.script.ScriptRunStats
import com.xaxaxax.moonclicker.script.ScheduleController
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptScheduler
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.ScriptTarget
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.ScriptSubscription
import com.xaxaxax.moonclicker.script.ScriptSubscriptionManager
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.script.TransactionRecoveryRecord
import com.xaxaxax.moonclicker.script.UrlImportSummary
import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.backend.ChannelRecoveryResult
import com.xaxaxax.moonclicker.shizuku.DisplayReclaimResult
import com.xaxaxax.moonclicker.shizuku.OrphanDisplayReport
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import com.xaxaxax.moonclicker.shizuku.displayInfoList
import com.xaxaxax.moonclicker.shizuku.toggleDisplayMirror
import com.xaxaxax.moonclicker.ui.displaydetail.DisplayThumbnailCache
import com.xaxaxax.moonclicker.vision.DisplayCalibrationCoordinator
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.receiveText
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moonclicker.workbench.ProtocolVersion
import timber.log.Timber

/**
 * Script Workbench 的內嵌 HTTP server。開關與生命週期由 [com.xaxaxax.moonclicker.workbench.WorkbenchService]
 * 這個獨立的、使用者手動控制的前景服務承載，與腳本執行狀態無關。
 *
 * 監聽所有網卡（不只 loopback）是刻意的：VS Code 端在開發者的電腦上，透過同一個區網連進來，
 * 以 PIN 配對換發 token（見 [WorkbenchAuthStore]），除 `/pair`、`/health` 外所有路由皆強制驗證。
 */
/**
 * 觸發執行需要的最小介面（見 #61）。真正實作直接轉呼叫 [ScriptSession]；存在這一層是為了讓
 * `workbenchModule` 比照 [ScriptStore.scan] 的可測試模式，JVM 測試能餵假的執行器，不需要
 * 真的 `ScriptSession`/Hilt。
 */
interface ScriptRunner {
    fun isRunning(scriptId: String): Boolean
    /** 啟動並等引擎答覆。 */
    suspend fun start(script: Script): ScriptStartOutcome
    /** 跟 [start] 不同：不吃 `script.json` 的 `display`，強制跑在既有的虛擬顯示 [displayId] 上（見 vision-test）。 */
    suspend fun startOnDisplay(script: Script, displayId: Int): ScriptStartOutcome
    /**
     * 停止 [scriptId]（null 表示全部）並等到真的停了才回傳；沒有在跑是安全的 no-op。見
     * [ScriptSession.stopAndAwait]：不等的話，webview 端「stop 完馬上 start」的重啟流程會被 409 擋下。
     */
    suspend fun stop(scriptId: String?)
    fun pause(scriptId: String? = null) {}
    fun resume(scriptId: String? = null) {}
}

/**
 * log/data 即時串流需要的最小介面（見 #62）。真正實作直接轉呼叫 [ScriptSession]；存在這一層
 * 是為了讓 `workbenchModule` 的 JVM 測試餵假的 flow，不用真的跑一次原生引擎才能發出 log/data 事件。
 */
/** 注入通道健康查詢與故障恢復控制器（供 MCP 與測試共用，無需綁定 Android Context）。 */
interface ChannelHealthController {
    fun snapshot(): ChannelHealthSnapshot
    suspend fun recover(allowFailover: Boolean = true): ChannelRecoveryResult
}

/** 孤儿虚拟屏与残留镜像检测及回收控制器（供 MCP 与测试复用）。 */
interface DisplayReclaimController {
    suspend fun inspectOrphans(includeAllIdle: Boolean = true): OrphanDisplayReport
    suspend fun reclaimOrphans(includeAllIdle: Boolean = true): DisplayReclaimResult
}

/** 脚本订阅全生命周期（增/删/查/同步/回滚/中断恢复）控制器（供 MCP 与测试复用）。 */
interface SubscriptionController {
    fun listSubscriptions(): List<ScriptSubscription>
    suspend fun syncSubscription(id: String? = null): UrlImportSummary
    fun recoverInterrupted(): List<TransactionRecoveryRecord>
    suspend fun addSubscription(
        name: String,
        url: String,
        syncNow: Boolean = true,
    ): Pair<ScriptSubscription, UrlImportSummary> =
        throw UnsupportedOperationException("addSubscription not configured")
    fun removeSubscription(id: String): Boolean = false
    fun listRollbackSnapshots(scriptId: String? = null): Map<String, List<com.xaxaxax.moonclicker.script.ScriptRollbackSnapshot>> =
        emptyMap()
    suspend fun rollbackScript(
        scriptId: String,
        snapshotId: String? = null,
    ): Result<com.xaxaxax.moonclicker.script.ScriptRollbackResult> =
        Result.failure(UnsupportedOperationException("rollbackScript not configured"))
}

/** 悬浮窗、全屏镜像与熄屏黑屏遮罩双向状态控制器（供 MCP 与测试复用）。 */
interface OverlayStateController {
    fun state(): OverlayMirrorState
    fun clearBlackOverlay(reason: String = "mcp"): OverlayMirrorState
}

/** 注入通道、权限与电量温控综合健康查询控制器（供 MCP `get_health_status` 与测试复用）。 */
interface SystemHealthController {
    suspend fun inspect(refresh: Boolean = false): SystemHealthSnapshot
}

/** 脚本运行历史与统计查询/清理控制器（供 MCP `get_script_run_history` / `clear_script_run_history` 与测试复用）。 */
interface ScriptRunHistoryController {
    fun listRuns(scriptId: String, limit: Int = 50, exitReason: RunExitReason? = null): List<ScriptRunRecord>
    fun computeStats(scriptId: String): ScriptRunStats
    fun clear(scriptId: String): Boolean
}

/** 启动前显示器、镜像与 Surface 画面预检控制器（供 MCP `preflight_display` 与测试复用）。 */
interface DisplayPreflightController {
    suspend fun preflightDisplay(displayId: Int = 0, requireVision: Boolean = true): DisplayPreflightResult
}

/** 崩溃日志与 Lua 异常诊断报告统一查询/清理控制器（供 MCP 与测试复用）。 */
interface CrashReportController {
    fun listReports(kind: CrashReportKind? = null, scriptId: String? = null, limit: Int = 20): List<CrashLogEntry>
    fun readReport(fileName: String): String?
    fun deleteReport(fileName: String): Boolean
    fun clearAll(): Int
}

/** 开机自动启动配置与运行状态快照（供 MCP `get_boot_autostart` / `set_boot_autostart` / `cancel_boot_autostart` 复用）。 */
data class BootAutoStartSnapshot(
    val enabled: Boolean,
    val requireNetwork: Boolean,
    val targetScriptId: String,
    val phase: BootAutoStartPhase,
    val detail: String,
    val scriptName: String?,
    val updatedAtMs: Long,
    val isActive: Boolean,
)

/** 开机自动启动配置读写与对称取消控制器（UI 与 MCP 共享同一份状态与持久化）。 */
/** 扩展组件与内置引擎（OCR / 皮卡鱼 NNUE / 自定义插件）统一只读快照与管理控制器。 */
data class ExtensionsSnapshot(
    val ocrState: String,
    val ocrThreads: Int,
    val pikafishState: String,
    val pikafishSizeBytes: Long,
    val pikafishVerified: Boolean,
    val pikafishPartialBytes: Long,
    val customComponents: List<CustomComponent>,
)

interface ExtensionsController {
    fun snapshot(): ExtensionsSnapshot
    fun deleteCustomComponent(componentId: String): Boolean
}

interface BootAutoStartController {
    fun snapshot(): BootAutoStartSnapshot
    fun updateConfig(
        enabled: Boolean? = null,
        requireNetwork: Boolean? = null,
        targetScriptId: String? = null,
    ): BootAutoStartSnapshot
    fun cancel(reason: String = "mcp"): BootAutoStartSnapshot
}

interface ScriptStream {
    val logLines: Flow<ScriptLogLine>
    /** 每支執行過的腳本最後的 data，以腳本 id 為鍵；訂閱時要先送出目前的值。 */
    val sharedData: Flow<Map<String, Map<String, Any>>>
    /** 執行中腳本的資料夾名稱；訂閱時要先送出目前的值。 */
    val runningScriptIds: Flow<List<String>>
}

/**
 * VS Code FileSystemProvider 的 `onDidChangeFile` 要推播的單一檔案變動。只涵蓋透過 HTTP
 * 單檔案 API 寫入的改動（self-write）——外部（檔案管理員、USB 接電腦）直接動到 Script
 * Folder 不會被偵測到：inotify/`FileObserver` 不遞迴，要涵蓋外部改動得對每個腳本資料夾
 * （與其子目錄）各自維護一個 watch，決定不做這件事。
 */
enum class ScriptFileChangeKind { CREATED, CHANGED, DELETED }

data class ScriptFileChange(val scriptId: String, val path: String, val kind: ScriptFileChangeKind)

/**
 * Display info needed by the extension to show mirror choices (見 #87).
 */
@Serializable
data class WorkbenchDisplaySummary(
    val id: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val isVirtual: Boolean,
    val isMirrorActive: Boolean = true,
)

interface DisplaySource {
    suspend fun getDisplays(): List<WorkbenchDisplaySummary>?
    suspend fun toggleMirror(displayId: Int, enable: Boolean): Boolean = false

    /** 在 [displayId] 上注入一次觸控；回 false 表示服務不在或座標無效。 */
    suspend fun inject(displayId: Int, gesture: MirrorGesture): Boolean = false
    /** [points] 是邏輯座標 `[x1, y1, x2, y2, ...]`，至少兩個點；見 `multiTouchSwipe`。 */
    suspend fun touch(displayId: Int, points: IntArray, durationMs: Long): Result<Unit> =
        Result.failure(UnsupportedOperationException("touch"))
    suspend fun screenshot(displayId: Int, maxEdge: Int): Result<DisplayScreenshot> =
        Result.failure(UnsupportedOperationException("screenshot"))
    /** 服務端 `getViewTree` 的 JSON。 */
    suspend fun viewTree(displayId: Int): Result<String> = Result.failure(UnsupportedOperationException("view tree"))
}

@Singleton
class WorkbenchServer @Inject constructor(
    private val scriptStore: ScriptStore,
    private val scriptSession: ScriptSession,
    private val shizukuManager: ShizukuManager,
    private val thumbnailCache: DisplayThumbnailCache,
    private val appSettings: AppSettings,
    private val ocrManager: OcrManager,
    private val pikafishNnueManager: PikafishNnueManager,
    private val customComponentManager: CustomComponentManager,
    private val replManager: ReplManager,
    private val floatingScreenshots: FloatingScreenshotStore,
    private val logStore: PersistentLogStore,
    private val scriptScheduler: ScriptScheduler,
    private val displayReclaimer: VirtualDisplayReclaimer,
    private val subscriptionManager: ScriptSubscriptionManager,
    private val overlayCoordinator: OverlayMirrorCoordinator,
    private val systemHealthService: SystemHealthService,
    private val runHistoryStore: ScriptRunHistoryStore,
    private val crashLogManager: CrashLogManager,
    private val mcpAuditStore: McpAuditStore,
    private val bootAutoStartCoordinator: BootAutoStartCoordinator,
    val authStore: WorkbenchAuthStore,
) {
    private val replRunner = object : ReplRunner {
        override val state get() = replManager.state
        override val logLines get() = replManager.logLines
        override val chunks get() = replManager.chunks
        override val sharedData get() = replManager.sharedData
        override suspend fun open(displayId: Int, scriptId: String?) = replManager.open(displayId, scriptId)
        override suspend fun reset(id: String) = replManager.reset(id)
        override suspend fun close(id: String) = replManager.close(id)
        override suspend fun closeAll(): Int = replManager.closeAll()
        override suspend fun eval(id: String, code: String, client: String) = replManager.eval(id, code, client)
        override fun interrupt(id: String) = replManager.interrupt(id)
    }

    private val scriptRunner = object : ScriptRunner {
        override fun isRunning(scriptId: String) = scriptSession.isRunning(scriptId)
        override suspend fun start(script: Script) =
            scriptSession.run(script, triggerSource = RunTriggerSource.MCP)
        override suspend fun startOnDisplay(script: Script, displayId: Int) =
            scriptSession.run(script, ScriptTarget.ExistingVirtual(displayId), triggerSource = RunTriggerSource.MCP)
        override suspend fun stop(scriptId: String?) = scriptSession.stopAndAwait(scriptId)
        override fun pause(scriptId: String?) = scriptSession.pause(scriptId)
        override fun resume(scriptId: String?) = scriptSession.resume(scriptId)
    }

    private val scriptStream = object : ScriptStream {
        override val logLines: Flow<ScriptLogLine> get() = scriptSession.logLines
        override val sharedData: Flow<Map<String, Map<String, Any>>> get() = scriptSession.allSharedData
        override val runningScriptIds: Flow<List<String>> get() = scriptSession.runningScriptIds
    }

    private val displaySource = object : DisplaySource {
        override suspend fun getDisplays(): List<WorkbenchDisplaySummary>? =
            shizukuManager.withService { service -> displaySummaries(service) }.getOrNull()

        private fun displaySummaries(service: IMoonClickerService): List<WorkbenchDisplaySummary> =
            service.displayInfoList()
                .filter { info -> info.isPhysical || info.isManaged || appSettings.isExternalDisplaysVisible }
                .map { info ->
                    WorkbenchDisplaySummary(
                        id = info.displayId,
                        name = info.name ?: if (info.isPhysical) "Physical Display" else "Virtual Display ${info.displayId}",
                        width = info.width,
                        height = info.height,
                        // 插件以 isVirtual 判斷要不要先開鏡像：外部虛擬螢幕沒有 distributor，要比照實體螢幕。
                        isVirtual = info.isManaged,
                        isMirrorActive = if (info.isManaged) true else info.isMirrorActive
                    )
                }

        override suspend fun toggleMirror(displayId: Int, enable: Boolean): Boolean =
            shizukuManager.withService { service ->
                // 與 DisplaysViewModel.toggleMirror 相同：關閉鏡像後縮圖就過期了。
                service.toggleDisplayMirror(displayId, enable).also { if (!enable) thumbnailCache.remove(displayId) }
            }.getOrDefault(false)

        override suspend fun inject(displayId: Int, gesture: MirrorGesture): Boolean =
            shizukuManager.withService { service ->
                val size = service.getDisplaySize(displayId)
                if (size == null || size.size < 2 || size[0] <= 0 || size[1] <= 0) return@withService false
                service.multiTouchSwipe(-1, displayId, gesture.toLogical(size[0], size[1]), gesture.durationMs, false)
                true
            }.getOrDefault(false)

        override suspend fun touch(displayId: Int, points: IntArray, durationMs: Long): Result<Unit> =
            shizukuManager.withService { service ->
                require(points.size >= 2 && points.size % 2 == 0) {
                    "Touch points must contain at least one (x, y) pair (got ${points.size} ints)"
                }
                val size = service.getDisplaySize(displayId)
                require(size != null && size.size >= 2 && size[0] > 0 && size[1] > 0) { "Display $displayId not found" }
                for (i in points.indices step 2) {
                    require(points[i] in 0 until size[0] && points[i + 1] in 0 until size[1]) {
                        "Point (${points[i]}, ${points[i + 1]}) is outside display $displayId (${size[0]}x${size[1]})"
                    }
                }
                service.multiTouchSwipe(-1, displayId, points, durationMs.coerceAtLeast(1L), false)
            }

        override suspend fun screenshot(displayId: Int, maxEdge: Int): Result<DisplayScreenshot> =
            shizukuManager.withService { service -> captureScreenshot(service, displayId, maxEdge) }.mapCatching { it.getOrThrow() }

        override suspend fun viewTree(displayId: Int): Result<String> =
            shizukuManager.withService { service -> service.getViewTree(displayId) }
    }

    private val lifecycleLock = Any()
    private var server: EmbeddedServer<*, *>? = null
    private var tlsProxy: WorkbenchTlsProxy? = null
    @Volatile
    private var activeTlsMaterial: WorkbenchTlsMaterial? = null

    private val tlsCertStore: WorkbenchTlsCertificateStore by lazy {
        val baseDir = scriptStore.root.parentFile ?: scriptStore.root
        WorkbenchTlsCertificateStore(File(baseDir, WorkbenchTlsCertificateStore.FILE_NAME))
    }

    private val _address = MutableStateFlow<String?>(null)

    /** 目前監聽的 HTTP "ip:port"，供 QR code 配對與 MCP 連線顯示；server 未啟動時是 null。 */
    val address: StateFlow<String?> = _address.asStateFlow()

    private val _httpsAddress = MutableStateFlow<String?>(null)

    /** 目前監聽的 HTTPS "ip:port"（預設 8788），未啟動或 TLS 代理未就緒時是 null。 */
    val httpsAddress: StateFlow<String?> = _httpsAddress.asStateFlow()

    private val _tlsFingerprint = MutableStateFlow<String?>(null)

    /** 目前生效的自簽名 TLS 憑證 SHA-256 指紋（冒號分隔十六進位）。 */
    val tlsFingerprint: StateFlow<String?> = _tlsFingerprint.asStateFlow()

    /** @return 是否成功啟動——bind 失敗（例如 port 被佔用）時回傳 false，不讓例外往外拋。 */
    fun start(): Boolean = synchronized(lifecycleLock) {
        if (server != null) return@synchronized true
        return@synchronized try {
            // 為了支援 Android 模擬器透過 adb forward 連線 (來源 IP 為 127.0.0.1)，
            // 這裡改為綁定 0.0.0.0 監聽所有網卡。
            // 注意：如果在真機 WiFi 環境遇到連線卡 ESTABLISHED 讀不到資料的問題，
            // 可能是 Ktor 的 0.0.0.0 觸發了 dual-stack wildcard bug。
            val host = "0.0.0.0"
            val scriptsRoot = scriptStore.root
            server = embeddedServer(
                CIO,
                port = PORT,
                host = host,
                // 預設 watchPaths 會讓 stop() 惰性建立再關閉一個 WatchService，Android 的 finalizer 隨後再 close
                // 一次就丟 ClosedWatchServiceException。不需要 auto-reload，直接關掉。
                watchPaths = emptyList(),
                module = {
                    workbenchModule(
                        scriptsRoot, scriptRunner, scriptStream, displaySource, shizukuManager, authStore,
                        repl = replRunner,
                        ocrAvailable = { ocrManager.runtime() != null },
                        deviceInfo = {
                            WorkbenchDeviceInfo(authStore.instanceId, Build.MODEL, WORKBENCH_PROTOCOL_VERSION)
                        },
                        appVersion = BuildConfig.VERSION_NAME,
                        floatingScreenshots = floatingScreenshots,
                        logStore = logStore,
                        scheduleController = scriptScheduler,
                        auditStore = mcpAuditStore,
                        displayReclaimController = object : DisplayReclaimController {
                            override suspend fun inspectOrphans(includeAllIdle: Boolean): OrphanDisplayReport =
                                displayReclaimer.inspectOrphans(includeAllIdleManaged = includeAllIdle)
                            override suspend fun reclaimOrphans(includeAllIdle: Boolean): DisplayReclaimResult =
                                displayReclaimer.reclaimOrphans(trigger = "mcp", includeAllIdleManaged = includeAllIdle)
                        },
                        subscriptionController = object : SubscriptionController {
                            override fun listSubscriptions(): List<ScriptSubscription> =
                                subscriptionManager.subscriptions.value
                            override suspend fun syncSubscription(id: String?): UrlImportSummary =
                                if (id.isNullOrBlank()) subscriptionManager.syncAllSubscriptions()
                                else subscriptionManager.syncSubscription(id)
                            override fun recoverInterrupted(): List<TransactionRecoveryRecord> =
                                subscriptionManager.recoverInterruptedUpdates()
                            override suspend fun addSubscription(
                                name: String,
                                url: String,
                                syncNow: Boolean,
                            ): Pair<ScriptSubscription, UrlImportSummary> =
                                subscriptionManager.addSubscription(name = name, url = url, syncNow = syncNow)
                            override fun removeSubscription(id: String): Boolean =
                                subscriptionManager.removeSubscription(id)
                            override fun listRollbackSnapshots(scriptId: String?): Map<String, List<com.xaxaxax.moonclicker.script.ScriptRollbackSnapshot>> =
                                if (scriptId.isNullOrBlank()) {
                                    subscriptionManager.listAllRollbackSnapshots()
                                } else {
                                    mapOf(scriptId to subscriptionManager.listRollbackSnapshots(scriptId))
                                }
                            override suspend fun rollbackScript(
                                scriptId: String,
                                snapshotId: String?,
                            ): Result<com.xaxaxax.moonclicker.script.ScriptRollbackResult> =
                                subscriptionManager.rollbackScript(scriptId = scriptId, snapshotId = snapshotId)
                        },
                        overlayStateController = object : OverlayStateController {
                            override fun state(): OverlayMirrorState = overlayCoordinator.state.value
                            override fun clearBlackOverlay(reason: String): OverlayMirrorState =
                                overlayCoordinator.forceClearBlackOverlay(reason)
                        },
                        systemHealthController = systemHealthService,
                        displayPreflightController = object : DisplayPreflightController {
                            override suspend fun preflightDisplay(displayId: Int, requireVision: Boolean): DisplayPreflightResult =
                                scriptSession.preflightDisplay(displayId = displayId, requireVision = requireVision)
                        },
                        calibrationCoordinator = scriptSession.calibrationCoordinator,
                        runHistoryController = object : ScriptRunHistoryController {
                            override fun listRuns(scriptId: String, limit: Int, exitReason: RunExitReason?): List<ScriptRunRecord> =
                                runHistoryStore.listRuns(scriptId, limit, exitReason)
                            override fun computeStats(scriptId: String): ScriptRunStats =
                                runHistoryStore.computeStats(scriptId)
                            override fun clear(scriptId: String): Boolean =
                                runHistoryStore.clear(scriptId)
                        },
                        crashReportController = object : CrashReportController {
                            override fun listReports(kind: CrashReportKind?, scriptId: String?, limit: Int): List<CrashLogEntry> =
                                crashLogManager.listCrashLogs(kind = kind, scriptId = scriptId, limit = limit)
                            override fun readReport(fileName: String): String? =
                                crashLogManager.readCrashLog(fileName)
                            override fun deleteReport(fileName: String): Boolean =
                                crashLogManager.deleteCrashLog(fileName)
                            override fun clearAll(): Int =
                                crashLogManager.clearAll()
                        },
                        extensionsController = object : ExtensionsController {
                            override fun snapshot(): ExtensionsSnapshot {
                                val ocr = ocrManager.packState.value
                                val ocrLabel = when (ocr) {
                                    is OcrPackState.Installed -> "installed"
                                    is OcrPackState.Downloading -> "downloading"
                                    is OcrPackState.Failed -> "failed:${ocr.reason}"
                                    is OcrPackState.NotInstalled -> "not_installed"
                                    else -> ocr.javaClass.simpleName
                                }
                                val pf = pikafishNnueManager.state.value
                                val (pfLabel, pfSize, pfVerified) = when (pf) {
                                    is PikafishNnueState.Installed -> Triple("installed", pf.sizeBytes, pf.verified)
                                    is PikafishNnueState.Downloading -> Triple("downloading", pf.bytes, false)
                                    is PikafishNnueState.Failed -> Triple("failed:${pf.reason}", pf.partialBytes, false)
                                    is PikafishNnueState.NotInstalled -> Triple("not_installed", 0L, false)
                                }
                                return ExtensionsSnapshot(
                                    ocrState = ocrLabel,
                                    ocrThreads = ocrManager.effectiveThreads,
                                    pikafishState = pfLabel,
                                    pikafishSizeBytes = pfSize,
                                    pikafishVerified = pfVerified,
                                    pikafishPartialBytes = pikafishNnueManager.partialDownloadBytes(),
                                    customComponents = customComponentManager.components.value,
                                )
                            }

                            override fun deleteCustomComponent(componentId: String): Boolean =
                                customComponentManager.delete(componentId)
                        },
                        bootAutoStartController = object : BootAutoStartController {
                            override fun snapshot(): BootAutoStartSnapshot {
                                val st = bootAutoStartCoordinator.status.value
                                return BootAutoStartSnapshot(
                                    enabled = appSettings.bootAutoStartEnabled.value,
                                    requireNetwork = appSettings.bootRequireNetwork.value,
                                    targetScriptId = appSettings.bootAutoStartScriptId.value,
                                    phase = st.phase,
                                    detail = st.detail,
                                    scriptName = st.scriptName,
                                    updatedAtMs = st.updatedAtMs,
                                    isActive = bootAutoStartCoordinator.isWaitingOrActive(),
                                )
                            }

                            override fun updateConfig(
                                enabled: Boolean?,
                                requireNetwork: Boolean?,
                                targetScriptId: String?,
                            ): BootAutoStartSnapshot {
                                if (enabled != null) appSettings.setBootAutoStartEnabled(enabled)
                                if (requireNetwork != null) appSettings.setBootRequireNetwork(requireNetwork)
                                if (targetScriptId != null) appSettings.setBootAutoStartScriptId(targetScriptId)
                                val snap = snapshot()
                                logStore.appendSystem(
                                    BootAutoStartCoordinator.BOOT_LOG_ID,
                                    "BOOT_AUTO_START",
                                    "MCP 更新开机自启配置：enabled=${snap.enabled} requireNetwork=${snap.requireNetwork} targetScriptId=${snap.targetScriptId.ifBlank { "<auto>" }}",
                                )
                                return snap
                            }

                            override fun cancel(reason: String): BootAutoStartSnapshot {
                                bootAutoStartCoordinator.cancel(reason)
                                return snapshot()
                            }
                        },
                        tlsInfoProvider = {
                            val ip = localIpv4Address()
                            val mat = activeTlsMaterial
                            val boundHttps = tlsProxy?.takeIf { it.isRunning() }?.boundPort
                            WorkbenchTlsInfo(
                                enabled = boundHttps != null && mat != null,
                                httpPort = PORT,
                                httpsPort = boundHttps ?: HTTPS_PORT,
                                sha256Fingerprint = mat?.sha256Fingerprint,
                                sanIps = mat?.sanIps?.toList().orEmpty(),
                                mcpHttpUrl = "http://$ip:$PORT/mcp",
                                mcpHttpsUrl = boundHttps?.let { "https://$ip:$it/mcp" },
                                certDownloadPath = "/tls/cert",
                            )
                        },
                        tlsPemProvider = { activeTlsMaterial?.pemCertificate },
                        onScriptSourceChanged = { scriptStore.notifySourceChanged() },
                    )
                },
            ).start(wait = false)
            val lanIp = localIpv4Address()
            _address.value = "$lanIp:$PORT" // UI 顯示仍保留實際區網 IP 供參考
            startTlsProxyBestEffort(bindHost = host, lanIp = lanIp)
            true
        } catch (t: Throwable) {
            Timber.e(t, "WorkbenchServer failed to bind port $PORT")
            false
        }
    }

    /**
     * 重新計算目前的區網 IPv4 位址（例如切換 WiFi 網路後）並更新 [address]；server 沒在跑
     * 就不做事——避免在還沒 start() 之前把 address 誤設成一個其實沒人在監聽的位址。
     */
    private fun startTlsProxyBestEffort(bindHost: String, lanIp: String) {
        runCatching {
            val material = tlsCertStore.getOrCreate(lanIp)
            val proxy = WorkbenchTlsProxy(
                bindHost = bindHost,
                httpsPort = HTTPS_PORT,
                upstreamHost = "127.0.0.1",
                upstreamPort = PORT,
                tlsMaterial = material,
            )
            val boundPort = proxy.start()
            tlsProxy?.stop()
            tlsProxy = proxy
            activeTlsMaterial = material
            _httpsAddress.value = "$lanIp:$boundPort"
            _tlsFingerprint.value = material.sha256Fingerprint
            Timber.i("WorkbenchServer HTTPS TLS proxy listening on %s:%d (SHA-256=%s)", lanIp, boundPort, material.sha256Fingerprint)
        }.onFailure { err ->
            Timber.w(err, "WorkbenchServer failed to start HTTPS proxy on port %d; HTTP remains available", HTTPS_PORT)
            _httpsAddress.value = null
            _tlsFingerprint.value = null
        }
    }

    fun refreshAddress() = synchronized(lifecycleLock) {
        if (server == null) return@synchronized
        val lanIp = localIpv4Address()
        _address.value = "$lanIp:$PORT"
        val currentProxy = tlsProxy
        val currentMaterial = activeTlsMaterial
        if (currentProxy != null && currentProxy.isRunning()) {
            if (currentMaterial != null && lanIp in currentMaterial.sanIps) {
                _httpsAddress.value = "$lanIp:${currentProxy.boundPort}"
            } else {
                // 區網 IP 切換後不在既有憑證 SAN 內，自動重建憑證並重啟 HTTPS 代理
                startTlsProxyBestEffort(bindHost = "0.0.0.0", lanIp = lanIp)
            }
        }
    }

    /**
     * 找裝置在區網（WiFi）上的實際 IPv4 位址；找不到就退回 loopback——不能退回 "0.0.0.0"，
     * 那個字串本來就是預設值，退回它等於繞了一圈又回到會觸發 dual-stack wildcard 那個 bug
     * 的起點（已在真機上驗證：退回 wildcard 時連 loopback 都連不上，不只是跨裝置連不上）。
     */
    internal fun localIpv4Address(): String = runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching "127.0.0.1"
        ifaces.asSequence()
            .filter { iface -> runCatching { iface.isUp }.getOrDefault(false) }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
            ?: "127.0.0.1"
    }.onFailure { err ->
        Timber.w(err, "WorkbenchServer.localIpv4Address failed; falling back to 127.0.0.1")
    }.getOrDefault("127.0.0.1")

    fun stop() {
        val (proxyToStop, serverToStop) = synchronized(lifecycleLock) {
            val p = tlsProxy
            val s = server
            tlsProxy = null
            server = null
            activeTlsMaterial = null
            _httpsAddress.value = null
            _tlsFingerprint.value = null
            _address.value = null
            p to s
        }
        proxyToStop?.let { p ->
            runCatching { p.stop() }.onFailure { Timber.w(it, "Failed to stop Workbench TLS proxy") }
        }
        serverToStop?.let { s ->
            runCatching { s.stop() }.onFailure { Timber.w(it, "Failed to stop Workbench HTTP server") }
        }
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { replManager.closeAll() }
                .onFailure { Timber.w(it, "Failed to close active REPL sessions on Workbench stop") }
        }
    }

    companion object {
        const val PORT = 8787
        const val HTTPS_PORT = 8788
        const val MAX_PAIR_BODY_BYTES = 4 * 1024
        const val MAX_WS_ECHO_CHARS = 64 * 1024
    }
}

/**
 * `templateCount`/`modifiedMs` 故意不給預設值：兩者的合法值都包含 0，kotlinx.serialization
 * 預設 `encodeDefaults = false` 會把等於預設值的欄位整個從 JSON 省略掉，讓 VS Code 端收到
 * `undefined` 而不是 `0`——不給預設值就永遠會序列化出來，不用另外configure 一份 Json。
 */
@Serializable
data class WorkbenchScriptSummary(
    val id: String,
    val name: String,
    /** [TemplateStore.list] 的大小——VS Code 端「編寫」清單顯示用，不用另外拉一次模板清單。 */
    val templateCount: Int,
    /** `main.lua` 與 `templates.json`（若存在）兩者 mtime 取大——粗略但夠用的「上次修改」。 */
    val modifiedMs: Long,
)

@Serializable
data class ScriptTreeEntry(
    val path: String,
    val size: Long,
    val mtimeMs: Long,
    val isDirectory: Boolean,
    val sha256: String,
)

@Serializable
data class RenameRequest(val from: String, val to: String, val overwrite: Boolean = false)

@Serializable
data class PairRequest(val pin: String = "")

/** `POST /scripts/{id}/vision-test` 的 request body，見 vision-test 合約。 */
@Serializable
data class VisionTestRequest(
    val displayId: Int,
    val image: String,
    val roi: TemplateRoi,
    val threshold: Double,
    val intervalMs: Long = 300,
)

@Serializable
enum class OcrTestMode {
    @SerialName("read") READ,
    @SerialName("read_lines") READ_LINES,
    @SerialName("find") FIND,
}

/** `POST /ocr-test` 的 request body。`read` 必須給 [roi]，`find` 必須給 [text]。 */
@Serializable
data class OcrTestRequest(
    val displayId: Int,
    val mode: OcrTestMode,
    val roi: TemplateRoi? = null,
    val text: String? = null,
    val exact: Boolean = false,
    val threshold: Double = 0.8,
    val intervalMs: Long = 500,
) {
    val isValid: Boolean
        get() = when (mode) {
            OcrTestMode.READ -> roi != null
            OcrTestMode.READ_LINES -> true
            OcrTestMode.FIND -> !text.isNullOrEmpty()
        }
}

@Serializable
data class PairResponse(val token: String)

@Serializable
data class WorkbenchAuthStatus(
    val authRequired: Boolean,
    val paired: Boolean,
    val pairingActive: Boolean,
    val pairedClientCount: Int,
    val hint: String,
)

@Serializable
data class WorkbenchAuthError(
    val code: String,
    val message: String,
    val paired: Boolean,
    val pairingActive: Boolean,
    val hint: String,
)

private fun buildAuthError(
    authStore: WorkbenchAuthStore,
    providedToken: String?,
): WorkbenchAuthError {
    val pairingActive = authStore.checkAndExpirePairingMode()
    val paired = authStore.authorizedTokens.value.isNotEmpty()
    val hasToken = !providedToken.isNullOrBlank()
    return when {
        !paired && !hasToken -> WorkbenchAuthError(
            code = "NOT_PAIRED",
            message = "Unauthorized: Workbench is not paired yet.",
            paired = false,
            pairingActive = pairingActive,
            hint = if (pairingActive) {
                "Call POST /pair with the 6-digit PIN shown in MoonClicker to obtain an access token."
            } else {
                "Enable pairing mode in MoonClicker Workbench settings, then call POST /pair with the 6-digit PIN."
            },
        )
        !paired -> WorkbenchAuthError(
            code = "NOT_PAIRED",
            message = "Unauthorized: Token is no longer valid because Workbench is unpaired or all tokens were revoked.",
            paired = false,
            pairingActive = pairingActive,
            hint = if (pairingActive) {
                "Re-pair via POST /pair using the active 6-digit PIN."
            } else {
                "Re-enable pairing mode in MoonClicker Workbench settings and call POST /pair to issue a new token."
            },
        )
        !hasToken -> WorkbenchAuthError(
            code = "TOKEN_MISSING",
            message = "Unauthorized: Missing Workbench access token.",
            paired = true,
            pairingActive = pairingActive,
            hint = "Provide 'Authorization: Bearer <token>' header or '?token=<token>' query parameter.",
        )
        else -> WorkbenchAuthError(
            code = "TOKEN_INVALID",
            message = "Unauthorized: Workbench access token is invalid or revoked.",
            paired = true,
            pairingActive = pairingActive,
            hint = if (pairingActive) {
                "Re-pair via POST /pair using the active 6-digit PIN."
            } else {
                "Check your saved token or re-pair in MoonClicker Workbench settings."
            },
        )
    }
}

/**
 * `GET /device`：[id] 是 [WorkbenchAuthStore.instanceId]，[name] 給人看。
 * [protocolVersion] 不給預設值，理由同 [WorkbenchScriptSummary]。
 */
@Serializable
data class WorkbenchDeviceInfo(
    val id: String,
    val name: String,
    val protocolVersion: Int,
)

@Serializable
data class WorkbenchTlsInfo(
    val enabled: Boolean,
    val httpPort: Int,
    val httpsPort: Int,
    val sha256Fingerprint: String? = null,
    val sanIps: List<String> = emptyList(),
    val mcpHttpUrl: String? = null,
    val mcpHttpsUrl: String? = null,
    val certDownloadPath: String = "/tls/cert",
)

/** 見 `proto/workbench_stream_event.proto` 的 `ProtocolVersion`。 */
val WORKBENCH_PROTOCOL_VERSION: Int = ProtocolVersion.PROTOCOL_VERSION_CURRENT.value

/**
 * [scriptsRoot] 拆成參數而不是內部自己算，是為了比照 [ScriptStore.scan] 的作法，讓
 * `WorkbenchServerTest` 能直接餵一個暫存目錄進來，不需要 Hilt 或真的 Android Context。
 */
fun Application.workbenchModule(
    scriptsRoot: File,
    scriptRunner: ScriptRunner,
    scriptStream: ScriptStream,
    displaySource: DisplaySource = object : DisplaySource {
        override suspend fun getDisplays(): List<WorkbenchDisplaySummary> = emptyList()
    },
    shizukuManager: ShizukuManager? = null,
    authStore: WorkbenchAuthStore? = null,
    repl: ReplRunner? = null,
    /** OCR 套件是否已安裝；未安裝時 `/ocr-test` 回 412。 */
    ocrAvailable: () -> Boolean = { false },
    deviceInfo: () -> WorkbenchDeviceInfo = {
        WorkbenchDeviceInfo("test-device", "Test Device", WORKBENCH_PROTOCOL_VERSION)
    },
    appVersion: String = "test",
    floatingScreenshots: FloatingScreenshotStore? = null,
    logStore: PersistentLogStore? = null,
    scheduleController: ScheduleController? = null,
    channelHealthController: ChannelHealthController? = shizukuManager?.let { mgr ->
        object : ChannelHealthController {
            override fun snapshot(): ChannelHealthSnapshot = mgr.channelHealthFlow.value
            override suspend fun recover(allowFailover: Boolean): ChannelRecoveryResult =
                mgr.triggerChannelRecovery(trigger = "mcp", allowFailover = allowFailover)
        }
    },
    displayReclaimController: DisplayReclaimController? = null,
    subscriptionController: SubscriptionController? = null,
    overlayStateController: OverlayStateController? = null,
    systemHealthController: SystemHealthController? = null,
    runHistoryController: ScriptRunHistoryController? = null,
    crashReportController: CrashReportController? = null,
    displayPreflightController: DisplayPreflightController? = null,
    auditStore: McpAuditStore? = null,
    bootAutoStartController: BootAutoStartController? = null,
    extensionsController: ExtensionsController? = null,
    calibrationCoordinator: DisplayCalibrationCoordinator? = null,
    tlsInfoProvider: () -> WorkbenchTlsInfo = {
        WorkbenchTlsInfo(
            enabled = false,
            httpPort = WorkbenchServer.PORT,
            httpsPort = WorkbenchServer.HTTPS_PORT,
        )
    },
    tlsPemProvider: () -> String? = { null },
    onScriptSourceChanged: (String) -> Unit = {},
) {
    install(WebSockets)
    // 誰透過 HTTP 單檔案 API 寫入，都要推給每個開著的 WebSocket——一個 VS Code client
    // 存檔，另一個開著同一顆腳本的 client 也要看到。
    val fileChanges = MutableSharedFlow<ScriptFileChange>(extraBufferCapacity = 64)
    install(CORS) {
        anyHost()
        exposeHeader("X-Display-Width")
        exposeHeader("X-Display-Height")
        exposeHeader("X-Image-Width")
        exposeHeader("X-Image-Height")
    }

    if (authStore != null) {
        intercept(ApplicationCallPipeline.Plugins) {
            val path = call.request.path()
            if (path != "/pair" && path != "/pair/token" && path != "/health" && path != "/auth/status" && path != "/web" && path != "/web/" && path != "/tls/info" && path != "/tls/cert") {
                val authHeader = call.request.headers["Authorization"]?.trim()
                val tokenFromHeader = when {
                    authHeader.isNullOrEmpty() -> null
                    authHeader.startsWith("Bearer ", ignoreCase = true) ->
                        authHeader.substring("Bearer ".length).trim().ifEmpty { null }
                    else -> authHeader
                }
                val tokenFromQuery = call.request.queryParameters["token"]?.trim()?.ifEmpty { null }
                val token = tokenFromHeader ?: tokenFromQuery

                if (!authStore.isValidToken(token)) {
                    val error = buildAuthError(authStore, token)
                    logStore?.append(
                        "_system_workbench",
                        "[AUTH] 401 ${error.code} path=$path paired=${error.paired} pairingActive=${error.pairingActive}",
                    )
                    call.response.header(
                        HttpHeaders.WWWAuthenticate,
                        "Bearer realm=\"MoonClicker Workbench\", error=\"${error.code.lowercase()}\"",
                    )
                    call.respondText(
                        Json.encodeToString(error),
                        ContentType.Application.Json,
                        HttpStatusCode.Unauthorized,
                    )
                    finish()
                }
            }
        }
    }

    routing {
        get("/health") {
            call.respondText("OK")
        }

        get("/tls/info") {
            call.respondText(Json.encodeToString(tlsInfoProvider()), ContentType.Application.Json)
        }

        get("/tls/cert") {
            val pem = tlsPemProvider()
            if (pem.isNullOrBlank()) {
                call.respondText("HTTPS certificate not available", status = HttpStatusCode.NotFound)
            } else {
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    "attachment; filename=\"moonclicker-workbench.pem\"",
                )
                call.respondText(pem, ContentType.parse("application/x-pem-file"), HttpStatusCode.OK)
            }
        }

        get("/auth/status") {
            val status = if (authStore == null) {
                WorkbenchAuthStatus(
                    authRequired = false,
                    paired = true,
                    pairingActive = false,
                    pairedClientCount = 0,
                    hint = "Authentication is disabled.",
                )
            } else {
                val pairingActive = authStore.checkAndExpirePairingMode()
                val count = authStore.authorizedTokens.value.size
                val paired = count > 0
                WorkbenchAuthStatus(
                    authRequired = true,
                    paired = paired,
                    pairingActive = pairingActive,
                    pairedClientCount = count,
                    hint = when {
                        paired -> "Workbench is paired. Send 'Authorization: Bearer <token>' or '?token=<token>'."
                        pairingActive -> "Pairing mode is active. Call POST /pair with the 6-digit PIN."
                        else -> "Not paired yet. Enable pairing mode in MoonClicker Workbench settings."
                    },
                )
            }
            call.respondText(Json.encodeToString(status), ContentType.Application.Json)
        }

        get("/device") {
            call.respondText(Json.encodeToString(deviceInfo()), ContentType.Application.Json)
        }

        post("/pair") {
            if (authStore == null) {
                call.respondText("Pairing unsupported", status = HttpStatusCode.NotImplemented)
                return@post
            }
            val bodyText = readBoundedUtf8Body(call, WorkbenchServer.MAX_PAIR_BODY_BYTES)
            if (bodyText == null) {
                call.respondText("Pairing request body too large", status = HttpStatusCode.PayloadTooLarge)
                return@post
            }
            val pin = bodyText.takeIf { it.isNotBlank() }?.let { body ->
                runCatching { Json.decodeFromString<PairRequest>(body).pin }.getOrNull()
            } ?: call.request.queryParameters["pin"] ?: ""

            when (val result = authStore.pairWithPin(pin)) {
                is PairResult.Success -> {
                    logStore?.append("_system_workbench", "[AUTH] Pairing succeeded; pairedClients=${authStore.authorizedTokens.value.size}")
                    call.respondText(
                        Json.encodeToString(PairResponse(result.token)),
                        ContentType.Application.Json,
                        HttpStatusCode.OK
                    )
                }
                is PairResult.InvalidPin -> {
                    call.respondText("Invalid PIN", status = HttpStatusCode.Unauthorized)
                }
                is PairResult.LockedOut -> {
                    logStore?.append("_system_workbench", "[AUTH] Pairing locked out for ${result.retryAfterSeconds}s")
                    call.respondText(
                        "Too many failed attempts. Try again in ${result.retryAfterSeconds} seconds.",
                        status = HttpStatusCode.TooManyRequests
                    )
                }
                is PairResult.PairingModeInactive -> {
                    call.respondText("Pairing mode is not active", status = HttpStatusCode.Forbidden)
                }
            }
        }

        // log + data.set 即時串流（見 #62），外加保留 #57 用來驗證連線本身的 echo。
        //
        // data 與 run state 都是 StateFlow 語意：新的 collector 一訂閱就先拿到目前值，重連時
        // 自然重送快照。log 是 live-only，斷線期間錯過的行不補。
        webSocket("/") {
            val clientVersion = call.request.queryParameters["protocol"]?.toIntOrNull()
            if (clientVersion != WORKBENCH_PROTOCOL_VERSION) {
                close(
                    CloseReason(
                        CloseReason.Codes.VIOLATED_POLICY,
                        "Workbench protocol mismatch: app $WORKBENCH_PROTOCOL_VERSION, extension ${clientVersion ?: "unknown"}",
                    )
                )
                return@webSocket
            }
            val dataJob = launch {
                val sent = HashMap<String, Map<String, Any>>()
                scriptStream.sharedData.collect { all ->
                    for ((scriptId, data) in all) {
                        dataFrame(scriptId, sent[scriptId], data)?.let { send(it) }
                        sent[scriptId] = data
                    }
                }
            }
            val logJob = launch {
                scriptStream.logLines.collect { send(logFrame(it.scriptId, it.line)) }
            }
            val fileChangeJob = launch {
                fileChanges.collect { send(fileChangeFrame(it)) }
            }
            val runStateJob = launch {
                scriptStream.runningScriptIds
                    .distinctUntilChanged()
                    .collect { send(runStateFrame(it)) }
            }
            val replJobs = if (repl == null) {
                emptyList()
            } else {
                listOf(
                    launch { repl.state.collect { send(replListFrame(it)) } },
                    launch { repl.logLines.collect { send(replLogFrame(it)) } },
                    launch { repl.chunks.collect { send(replChunkFrame(it)) } },
                    launch {
                        var sent: Map<String, Map<String, Any>> = emptyMap()
                        repl.sharedData.collect { data ->
                            for ((id, values) in data) replDataFrame(id, sent[id], values)?.let { send(it) }
                            sent = data
                        }
                    },
                )
            }
            try {
                for (frame in incoming) {
                    if (frame is Frame.Text) {
                        val txt = frame.readText()
                        val bounded = if (txt.length > WorkbenchServer.MAX_WS_ECHO_CHARS) {
                            txt.substring(0, WorkbenchServer.MAX_WS_ECHO_CHARS)
                        } else {
                            txt
                        }
                        send(Frame.Text(bounded))
                    }
                }
            } finally {
                dataJob.cancel()
                logJob.cancel()
                fileChangeJob.cancel()
                runStateJob.cancel()
                replJobs.forEach { it.cancel() }
            }
        }

        webPanelRoutes(authStore, logStore)
        displayRoutes(displaySource, shizukuManager)
        scriptRoutes(scriptsRoot, scriptRunner, fileChanges)
        visionRoutes(scriptsRoot, scriptRunner, fileChanges, ocrAvailable)
        if (repl != null) replRoutes(repl)
        mcpRoutes(
            this@workbenchModule,
            scriptsRoot,
            scriptRunner,
            scriptStream,
            displaySource,
            repl,
            appVersion,
            floatingScreenshots,
            logStore,
            scheduleController,
            channelHealthController,
            displayReclaimController,
            subscriptionController,
            overlayStateController,
            systemHealthController,
            runHistoryController,
            crashReportController,
            displayPreflightController,
            auditStore,
            calibrationCoordinator,
            bootAutoStartController,
            extensionsController,
            onScriptSourceChanged = { id ->
                fileChanges.tryEmit(ScriptFileChange(id, Script.MAIN_FILE, ScriptFileChangeKind.CHANGED))
                onScriptSourceChanged(id)
            },
            onTemplateChanged = { scriptId, templateName, kind ->
                fileChanges.tryEmit(ScriptFileChange(scriptId, templateName, kind))
                fileChanges.tryEmit(ScriptFileChange(scriptId, com.xaxaxax.moonclicker.script.TemplateStore.META_FILE, ScriptFileChangeKind.CHANGED))
                onScriptSourceChanged(scriptId)
            },
        )
        get("/mcp/audit") {
            val store = auditStore
            if (store == null) {
                call.respondText("[]", ContentType.Application.Json)
                return@get
            }
            val limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: McpAuditStore.DEFAULT_READ_LIMIT)
                .coerceIn(1, 500)
            val tool = call.request.queryParameters["tool"]?.takeIf { !it.any { ch -> ch.code < 0x20 } }
            val onlyErrors = call.request.queryParameters["onlyErrors"]?.toBooleanStrictOrNull() ?: false
            val records = store.readRecent(limit = limit, toolFilter = tool, onlyErrors = onlyErrors)
            call.respondText(Json.encodeToString(records), ContentType.Application.Json)
        }
        delete("/mcp/audit") {
            auditStore?.clear()
            call.respondText("OK")
        }
        get("/floating-screenshots/latest") {
            val shot = floatingScreenshots?.latest()
            if (shot == null) {
                call.respondText("No floating screenshot captured yet", status = HttpStatusCode.NotFound)
            } else {
                call.respondBytes(shot.png, ContentType.Image.PNG)
            }
        }
    }
}

/**
 * 有界读取小体积 HTTP 请求体（用于未认证配对等入口），超过 [maxBytes] 返回 null 防 OOM/DoS。
 */
internal suspend fun readBoundedUtf8Body(
    call: io.ktor.server.application.ApplicationCall,
    maxBytes: Int,
): String? {
    val limit = maxBytes.coerceAtLeast(1)
    val channel = call.receiveChannel()
    val packet = channel.readRemaining(limit.toLong() + 1L)
    val bytes = packet.readByteArray()
    if (bytes.size > limit) return null
    return bytes.toString(Charsets.UTF_8)
}
