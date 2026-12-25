package com.xaxaxax.moonclicker.shizuku

import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.IOException

/** 虚拟屏/镜像回收器使用的轻量显示描述符（无 Android Context 依赖，便于单测）。 */
data class ManagedDisplayDescriptor(
    val displayId: Int,
    val name: String,
    val isPhysical: Boolean,
    val isManaged: Boolean,
    val isMirrorActive: Boolean,
)

/** 孤儿显示检测报告。 */
data class OrphanDisplayReport(
    val orphanVirtualDisplayIds: List<Int>,
    val orphanMirrorDisplayIds: List<Int>,
    val activeDisplayIds: Set<Int>,
    val trackedVirtualDisplayIds: Set<Int>,
    val trackedMirrorDisplayIds: Set<Int>,
) {
    val totalOrphans: Int get() = orphanVirtualDisplayIds.size + orphanMirrorDisplayIds.size
}

/** 孤儿显示回收结果。 */
data class DisplayReclaimResult(
    val destroyedVirtualDisplayIds: List<Int>,
    val releasedMirrorDisplayIds: List<Int>,
    val failedDisplayIds: List<Int>,
    val report: OrphanDisplayReport,
) {
    val reclaimedCount: Int get() = destroyedVirtualDisplayIds.size + releasedMirrorDisplayIds.size
}

/** 抽象底层显示服务端口，便于单元测试注入假实现。 */
interface DisplayReclaimPort {
    suspend fun listDisplays(): List<ManagedDisplayDescriptor>
    suspend fun activeDisplayIds(): Set<Int>
    suspend fun destroyVirtualDisplay(displayId: Int): Boolean
    suspend fun releaseDisplayMirror(displayId: Int): Boolean
}

@Serializable
data class PersistedDisplayLeases(
    val virtualDisplays: Map<Int, String> = emptyMap(),
    val mirrorDisplays: Map<Int, String> = emptyMap(),
)

/**
 * 持久化虚拟屏与镜像租约表（JSON 落盘，支持 App 强杀/重启后识别残留孤儿显示）。
 */
class FileDisplayLeaseStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    fun read(): PersistedDisplayLeases = synchronized(lock) {
        if (!file.isFile) return@synchronized PersistedDisplayLeases()
        runCatching { json.decodeFromString<PersistedDisplayLeases>(file.readText(Charsets.UTF_8)) }
            .onFailure { Timber.w(it, "Failed to read display lease store %s", file.name) }
            .getOrDefault(PersistedDisplayLeases())
    }

    fun update(transform: (PersistedDisplayLeases) -> PersistedDisplayLeases): PersistedDisplayLeases =
        synchronized(lock) {
            val next = transform(read())
            val encoded = json.encodeToString(next)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            try {
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (e: IOException) {
                runCatching { tmp.delete() }
                    .onFailure { Timber.w(it, "Failed to cleanup lease temp file %s", tmp.name) }
                Timber.w(e, "Failed to persist display lease store %s", file.name)
                throw e
            }
            next
        }

    /** 对称清空持久化租约表及残留 `.tmp` 临时文件。 */
    fun clear(): Boolean = synchronized(lock) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        runCatching { if (tmp.exists()) tmp.delete() }
            .onFailure { Timber.w(it, "Failed to delete lease temp file %s", tmp.name) }
        if (!file.exists()) return@synchronized true
        runCatching { file.delete() }
            .onFailure { Timber.w(it, "Failed to delete display lease store %s", file.name) }
            .getOrDefault(false)
    }

    /** 回收异常中断遗留的 `${file.name}.tmp` 孤儿临时文件。 */
    fun cleanupOrphanTemps(): Int = synchronized(lock) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        if (!tmp.isFile) return@synchronized 0
        if (runCatching { tmp.delete() }.getOrDefault(false)) 1 else 0
    }
}

/**
 * 虚拟屏生命周期清理与孤儿显示回收器（AUD-A3）：
 * - 对称登记/注销脚本创建的虚拟屏租约与实体屏镜像租约，持久化至磁盘以跨越进程重启。
 * - 自动检测（App 启动/脚本异常退出）或手动一键回收（UI / MCP）无活跃脚本/REPL 占用的孤儿虚拟屏与残留镜像。
 * - 严格保护当前有活跃脚本运行的显示，所有检测与回收结果均落盘至 [PersistentLogStore]。
 */
class VirtualDisplayReclaimer(
    private val port: DisplayReclaimPort,
    private val leaseStore: FileDisplayLeaseStore,
    private val logStore: PersistentLogStore,
    private val onDisplayCleaned: (Int) -> Unit = {},
) {
    private val mutex = Mutex()
    private val providersLock = Any()
    private val extraActiveProviders = mutableListOf<() -> Set<Int>>()

    /** 注册活跃显示提供者（如 ScriptSession / ReplManager），防止回收正在执行脚本的显示。 */
    fun registerActiveDisplayProvider(provider: () -> Set<Int>) {
        synchronized(providersLock) {
            if (provider !in extraActiveProviders) {
                extraActiveProviders += provider
            }
        }
    }

    /** 对称注销活跃显示提供者，防止测试/组件销毁后遗留悬空回调。 */
    fun unregisterActiveDisplayProvider(provider: () -> Set<Int>): Boolean = synchronized(providersLock) {
        extraActiveProviders.remove(provider)
    }

    fun recordVirtualDisplayLease(displayId: Int, ownerTag: String) {
        if (displayId <= 0) return
        leaseStore.update { cur -> cur.copy(virtualDisplays = cur.virtualDisplays + (displayId to ownerTag)) }
        logStore.appendSystem(DISPLAY_LOG_ID, "DISPLAY", "登记虚拟屏租约 display=$displayId owner=$ownerTag")
    }

    fun releaseVirtualDisplayLease(displayId: Int) {
        if (displayId <= 0) return
        leaseStore.update { cur -> cur.copy(virtualDisplays = cur.virtualDisplays - displayId) }
    }

    fun recordMirrorLease(displayId: Int, ownerTag: String) {
        leaseStore.update { cur -> cur.copy(mirrorDisplays = cur.mirrorDisplays + (displayId to ownerTag)) }
        logStore.appendSystem(DISPLAY_LOG_ID, "DISPLAY", "登记镜像租约 display=$displayId owner=$ownerTag")
    }

    fun releaseMirrorLease(displayId: Int) {
        leaseStore.update { cur -> cur.copy(mirrorDisplays = cur.mirrorDisplays - displayId) }
    }

    /**
     * 检测孤儿虚拟屏与残留镜像。
     * @param includeAllIdleManaged 为 false 时仅针对已登记租约但无活跃占用的遗留显示（用于启动自清理，不误伤用户手动创建的空闲屏）；
     *                              为 true 时涵盖所有当前无活跃脚本占用的托管虚拟屏与开启中的实体屏镜像（用于一键/MCP 回收）。
     */
    suspend fun inspectOrphans(includeAllIdleManaged: Boolean = true): OrphanDisplayReport = mutex.withLock {
        computeOrphanReport(includeAllIdleManaged)
    }

    /**
     * 回收孤儿虚拟屏与残留镜像并落盘日志。
     */
    suspend fun reclaimOrphans(
        trigger: String,
        includeAllIdleManaged: Boolean = false,
    ): DisplayReclaimResult = mutex.withLock {
        leaseStore.cleanupOrphanTemps()
        val report = computeOrphanReport(includeAllIdleManaged)
        val destroyed = mutableListOf<Int>()
        val releasedMirrors = mutableListOf<Int>()
        val failed = mutableListOf<Int>()

        for (vdId in report.orphanVirtualDisplayIds) {
            val ok = try {
                port.destroyVirtualDisplay(vdId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w(e, "destroyVirtualDisplay failed for display=%d", vdId)
                false
            }
            if (ok) {
                destroyed += vdId
                leaseStore.update { cur ->
                    cur.copy(
                        virtualDisplays = cur.virtualDisplays - vdId,
                        mirrorDisplays = cur.mirrorDisplays - vdId,
                    )
                }
                runCatching { onDisplayCleaned(vdId) }
                    .onFailure { Timber.w(it, "onDisplayCleaned callback failed for display=%d", vdId) }
                logStore.appendSystem(
                    DISPLAY_LOG_ID,
                    "DISPLAY",
                    "已回收孤儿虚拟屏 display=$vdId (trigger=$trigger)",
                )
            } else {
                failed += vdId
                logStore.appendSystem(
                    DISPLAY_LOG_ID,
                    "DISPLAY",
                    "WARN 回收孤儿虚拟屏失败 display=$vdId (trigger=$trigger)",
                )
            }
        }

        for (mirrorId in report.orphanMirrorDisplayIds) {
            val ok = try {
                port.releaseDisplayMirror(mirrorId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w(e, "releaseDisplayMirror failed for display=%d", mirrorId)
                false
            }
            if (ok) {
                releasedMirrors += mirrorId
                leaseStore.update { cur -> cur.copy(mirrorDisplays = cur.mirrorDisplays - mirrorId) }
                runCatching { onDisplayCleaned(mirrorId) }
                    .onFailure { Timber.w(it, "onDisplayCleaned callback failed for mirror display=%d", mirrorId) }
                logStore.appendSystem(
                    DISPLAY_LOG_ID,
                    "DISPLAY",
                    "已释放残留镜像 display=$mirrorId (trigger=$trigger)",
                )
            } else {
                failed += mirrorId
                logStore.appendSystem(
                    DISPLAY_LOG_ID,
                    "DISPLAY",
                    "WARN 释放残留镜像失败 display=$mirrorId (trigger=$trigger)",
                )
            }
        }

        // 同步清理已不存在于底层服务中的陈旧租约记录，避免死记录累积
        pruneStaleLeases(report)

        if (destroyed.isNotEmpty() || releasedMirrors.isNotEmpty() || failed.isNotEmpty()) {
            logStore.appendSystem(
                DISPLAY_LOG_ID,
                "DISPLAY",
                "孤儿显示回收完成 (trigger=$trigger): destroyed=$destroyed releasedMirrors=$releasedMirrors failed=$failed",
            )
        }

        DisplayReclaimResult(
            destroyedVirtualDisplayIds = destroyed,
            releasedMirrorDisplayIds = releasedMirrors,
            failedDisplayIds = failed,
            report = report,
        )
    }

    private suspend fun computeOrphanReport(includeAllIdleManaged: Boolean): OrphanDisplayReport {
        val displays = try {
            port.listDisplays()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "VirtualDisplayReclaimer listDisplays failed")
            emptyList()
        }
        val baseActive = try {
            port.activeDisplayIds()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "VirtualDisplayReclaimer activeDisplayIds failed")
            emptySet()
        }
        val extraActive = synchronized(providersLock) { extraActiveProviders.toList() }
            .flatMap { p ->
                runCatching { p() }
                    .onFailure { Timber.w(it, "Active display provider threw exception") }
                    .getOrDefault(emptySet())
            }
        val activeIds = baseActive + extraActive
        val leases = leaseStore.read()

        val orphanVds = displays
            .filter { d ->
                d.isManaged && !d.isPhysical && d.displayId !in activeIds &&
                    (includeAllIdleManaged || d.displayId in leases.virtualDisplays)
            }
            .map { it.displayId }

        val orphanMirrors = displays
            .filter { d ->
                d.isPhysical && d.isMirrorActive && d.displayId !in activeIds &&
                    (includeAllIdleManaged || d.displayId in leases.mirrorDisplays)
            }
            .map { it.displayId }

        return OrphanDisplayReport(
            orphanVirtualDisplayIds = orphanVds,
            orphanMirrorDisplayIds = orphanMirrors,
            activeDisplayIds = activeIds,
            trackedVirtualDisplayIds = leases.virtualDisplays.keys,
            trackedMirrorDisplayIds = leases.mirrorDisplays.keys,
        )
    }

    private suspend fun pruneStaleLeases(report: OrphanDisplayReport) {
        val liveIds = try {
            port.listDisplays().map { it.displayId }.toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "VirtualDisplayReclaimer pruneStaleLeases listDisplays failed")
            return
        }
        // 底层服务瞬时断连返回空列表时（连主屏 0 都未返回）绝不误删已持久化租约
        if (liveIds.isEmpty()) return
        val staleVds = report.trackedVirtualDisplayIds - liveIds
        val staleMirrors = report.trackedMirrorDisplayIds - liveIds
        if (staleVds.isNotEmpty() || staleMirrors.isNotEmpty()) {
            leaseStore.update { cur ->
                cur.copy(
                    virtualDisplays = cur.virtualDisplays - staleVds,
                    mirrorDisplays = cur.mirrorDisplays - staleMirrors,
                )
            }
        }
    }

    companion object {
        const val DISPLAY_LOG_ID = "_system_display"
    }
}
