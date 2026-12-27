package com.xaxaxax.moonclicker.script

import android.content.Context
import com.xaxaxax.moonclicker.core.OcrManager
import com.xaxaxax.moonclicker.engine.ReplResult
import com.xaxaxax.moonclicker.engine.ReplSession
import com.xaxaxax.moonclicker.engine.ReplStatus
import com.xaxaxax.moonclicker.engine.ReplTarget
import com.xaxaxax.moonclicker.notification.ScriptStatusNotifier
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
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
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** 一個 REPL 開在哪裡。[id] 由 [ReplManager] 配發，reset 後不變。[scriptId] 為 null 時以整個 scripts 資料夾為根。 */
data class ReplInfo(val id: String, val displayId: Int, val scriptId: String?)

/** [busy] 表示有程式碼正在跑或排隊。 */
data class ReplState(val info: ReplInfo, val busy: Boolean = false)

/** [replId] 的 REPL 以 `log(...)` 送出的一行。 */
data class ReplLogLine(val replId: String, val line: String)

/** 跑完的一段。[client] 是送出端自己帶的識別。 */
data class ReplChunk(val replId: String, val client: String, val code: String, val result: ReplResult)

class ReplLimitException : IllegalStateException("At most ${ReplManager.MAX_REPLS} REPLs can be open at once")

/**
 * App 裡所有開著的 REPL，各自一個 [ReplSession]、互不影響。VS Code 與 MCP 預設各開各的，
 * 也可以接上別人開的那個（以 id 指定）。每個開著的 REPL 持有一份 UserService 租約，
 * 並向 [VirtualDisplayReclaimer] 註冊活躍顯示器以防虛擬屏在 REPL 會話期間被誤回收。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ReplManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val shizukuManager: ShizukuManager,
    private val scriptStore: ScriptStore,
    private val notifier: ScriptStatusNotifier,
    private val ocrManager: OcrManager,
    private val logStore: PersistentLogStore,
    private val displayReclaimer: VirtualDisplayReclaimer,
) {
    private class Entry(val info: ReplInfo, val session: ReplSession, val logJob: Job)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 序列化開、重設、關。 */
    private val lifecycle = Mutex()
    private var nextId = 1

    private val entries = MutableStateFlow<Map<String, Entry>>(emptyMap())
    private val running = MutableStateFlow<Map<String, Int>>(emptyMap())

    init {
        displayReclaimer.registerActiveDisplayProvider {
            entries.value.values.map { it.info.displayId }.toSet()
        }
    }

    /** 所有開著的 REPL，依開啟順序。 */
    val state: StateFlow<List<ReplState>> =
        combine(entries, running) { current, counts ->
            current.values.map { ReplState(it.info, (counts[it.info.id] ?: 0) > 0) }
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _logLines = MutableSharedFlow<ReplLogLine>(extraBufferCapacity = 256)
    val logLines: SharedFlow<ReplLogLine> = _logLines.asSharedFlow()

    private val _chunks = MutableSharedFlow<ReplChunk>(extraBufferCapacity = 64)

    /** 每一段跑完的結果，不論是哪個 REPL、誰送的。 */
    val chunks: SharedFlow<ReplChunk> = _chunks.asSharedFlow()

    /** 每個 REPL 以 `data.set` 發佈的鍵值，key 是 REPL id；reset 後從空的開始。 */
    val sharedData: Flow<Map<String, Map<String, Any>>> =
        entries.flatMapLatest { current ->
            if (current.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(current.values.map { entry -> entry.session.sharedData.map { entry.info.id to it } }) { it.toMap() }
            }
        }

    /**
     * 開一個新的 REPL，不影響已經開著的。已經開了 [MAX_REPLS] 個時以 [ReplLimitException] 失敗：
     * 每個 REPL 是一條 Lua 執行緒，有影格來源時還各掛一個 sink。
     */
    suspend fun open(displayId: Int, scriptId: String?): Result<ReplInfo> = lifecycle.withLock {
        if (displayId < 0) return@withLock Result.failure(IllegalArgumentException("Invalid displayId: $displayId"))
        if (entries.value.size >= MAX_REPLS) return@withLock Result.failure(ReplLimitException())
        openLocked(ReplInfo((nextId++).toString(), displayId, scriptId))
    }

    /** 以同樣的 id 與目標重開，清空 state。沒有這個 REPL 時回 null。 */
    suspend fun reset(id: String): Result<ReplInfo>? = lifecycle.withLock {
        val info = entries.value[id]?.info ?: return@withLock null
        closeLocked(id, reason = "reset")
        openLocked(info).also { res ->
            if (res.isSuccess) {
                logStore.appendSystem(LOG_CHANNEL_ID, "REPL_RESET", "已重置 REPL #$id (display=${info.displayId}, script=${info.scriptId ?: "*"})")
            }
        }
    }

    /** 沒有這個 REPL 時回 false。 */
    suspend fun close(id: String): Boolean = lifecycle.withLock { closeLocked(id, reason = "close") }

    /** 對稱關閉全部已開啟的 REPL 會話並釋放對應租約，返回關閉數量。 */
    suspend fun closeAll(): Int = lifecycle.withLock {
        val ids = entries.value.keys.toList()
        var closed = 0
        for (id in ids) {
            if (closeLocked(id, reason = "close_all")) closed++
        }
        if (closed > 0) {
            logStore.appendSystem(LOG_CHANNEL_ID, "REPL_CLOSE_ALL", "已批量關閉 $closed 個 REPL 會話")
        }
        closed
    }

    /** 跑一段程式碼並等結果。沒有這個 REPL 時回 [ReplStatus.CLOSED]。 */
    suspend fun eval(id: String, code: String, client: String): ReplResult {
        val entry = entries.value[id] ?: return ReplResult(ReplStatus.CLOSED, "REPL $id is not open")
        running.update { it + (id to (it[id] ?: 0) + 1) }
        val result = try {
            entry.session.eval(code)
        } finally {
            running.update { counts ->
                val left = (counts[id] ?: 1) - 1
                if (left > 0) counts + (id to left) else counts - id
            }
        }
        if (result.status != ReplStatus.OK) {
            logStore.appendSystem(
                LOG_CHANNEL_ID,
                "REPL_EVAL",
                "REPL #$id ($client) status=${result.status}: ${result.output.take(240)}",
            )
        }
        _chunks.emit(ReplChunk(id, client, code, result))
        return result
    }

    /** 沒有這個 REPL 時回 false。 */
    fun interrupt(id: String): Boolean {
        val entry = entries.value[id] ?: return false
        entry.session.interrupt()
        logStore.appendSystem(LOG_CHANNEL_ID, "REPL_INTERRUPT", "已發送中斷信號至 REPL #$id")
        return true
    }

    private suspend fun openLocked(info: ReplInfo): Result<ReplInfo> {
        val baseDir = resolveReplBaseDir(scriptStore.root, info.scriptId).getOrElse { err ->
            Timber.w(err, "Failed to resolve REPL base dir for scriptId=%s", info.scriptId)
            return Result.failure(err)
        }
        val opened = shizukuManager.withService { service ->
            val display = runCatching { service.getDisplayInfo(info.displayId) }
                .onFailure { Timber.w(it, "Failed to query display %d for REPL", info.displayId) }
                .getOrNull()
                ?: return@withService Result.failure<ReplSession>(IllegalArgumentException("Display ${info.displayId} not found"))
            ReplSession.open(
                context = context,
                service = service,
                // 只有服務自己建的虛擬顯示有 distributor，同 ScriptTarget.hasVision。
                target = ReplTarget(info.displayId, baseDir, hasVision = display.isManaged, ocr = ocrManager.runtime()),
                onNotify = { title, text -> notifier.showScriptMessage(title, text) },
                onOpenUri = context::openIntentUri,
            ).onSuccess { shizukuManager.leases.acquire() }
        }.getOrElse { err ->
            Timber.w(err, "Shizuku service unavailable when opening REPL #%s", info.id)
            Result.failure(IllegalStateException("Shizuku service unavailable", err))
        }

        return opened.map { repl ->
            var logJob: Job? = null
            try {
                logJob = scope.launch {
                    repl.logLines.collect { line ->
                        logStore.append(LOG_CHANNEL_ID, formatReplLog(info.id, line))
                        _logLines.emit(ReplLogLine(info.id, line))
                    }
                }
                entries.update { it + (info.id to Entry(info, repl, logJob)) }
                logStore.appendSystem(
                    LOG_CHANNEL_ID,
                    "REPL_OPEN",
                    "已開啟 REPL #${info.id} (display=${info.displayId}, script=${info.scriptId ?: "*"})",
                )
                info
            } catch (t: Throwable) {
                entries.update { it - info.id }
                safeCloseResources(
                    closeSession = { repl.close() },
                    cancelLogJob = { logJob?.cancel() },
                    releaseLease = { shizukuManager.leases.release() },
                    onError = { Timber.w(it, "Failed to rollback REPL #%s after open failure", info.id) },
                )
                throw t
            }
        }
    }

    private fun closeLocked(id: String, reason: String): Boolean {
        val entry = entries.value[id] ?: return false
        entries.update { it - id }
        safeCloseResources(
            closeSession = { entry.session.close() },
            cancelLogJob = { entry.logJob.cancel() },
            releaseLease = { shizukuManager.leases.release() },
            onError = { Timber.w(it, "Failed to close REPL #%s session cleanly", id) },
        )
        logStore.appendSystem(
            LOG_CHANNEL_ID,
            "REPL_CLOSE",
            "已關閉 REPL #$id (reason=$reason, display=${entry.info.displayId})",
        )
        return true
    }

    companion object {
        const val MAX_REPLS = 4
        const val LOG_CHANNEL_ID = "_system_repl"

        /**
         * 經 [SafePath] 驗證後解析 REPL 工作根目錄（純函式，便於 JVM 測試）。
         * - [scriptId] 為 null 時返回 [scriptsRoot]；
         * - 否則拒絕路徑穿越與空白 ID，並確認目標腳本目錄與 `main.lua` 存在。
         */
        fun resolveReplBaseDir(scriptsRoot: File, scriptId: String?): Result<File> {
            if (scriptId == null) return Result.success(scriptsRoot)
            val trimmed = scriptId.trim()
            if (trimmed.isEmpty() || '/' in trimmed || '\\' in trimmed || trimmed.contains("..") || trimmed.any { it.code < 0x20 }) {
                return Result.failure(SecurityException("Invalid scriptId: $scriptId"))
            }
            val dir = SafePath.resolve(scriptsRoot, trimmed)
                ?: return Result.failure(SecurityException("Script path escapes scripts root: $scriptId"))
            if (!dir.isDirectory || !File(dir, Script.MAIN_FILE).isFile) {
                return Result.failure(IllegalArgumentException("Script not found: $trimmed"))
            }
            return Result.success(dir)
        }

        fun formatReplLog(replId: String, line: String): String = "[repl#$replId] $line"

        /** 確保即使 session.close() 拋出異常，日誌協程與 Shizuku 租約也必然釋放不洩漏。 */
        internal fun safeCloseResources(
            closeSession: () -> Unit,
            cancelLogJob: () -> Unit,
            releaseLease: () -> Unit,
            onError: (Throwable) -> Unit = {},
        ) {
            try {
                runCatching { closeSession() }.onFailure(onError)
            } finally {
                runCatching { cancelLogJob() }.onFailure(onError)
                runCatching { releaseLease() }.onFailure(onError)
            }
        }
    }
}
