package com.xaxaxax.moonclicker.update

import android.content.Context
import android.os.Build
import com.xaxaxax.moonclicker.BuildConfig
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.portal.PortalApkRelease
import com.xaxaxax.moonclicker.portal.PortalRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.hours

/** 上一次成功檢查的結果；檢查失敗不會改變它。 */
sealed interface CheckResult {
    data object NeverChecked : CheckResult
    data class UpToDate(val checkedAtMs: Long) : CheckResult
    data class Available(val update: AvailableUpdate, val checkedAtMs: Long) : CheckResult
}

/** 單次檢查的結果，給手動檢查決定跳對話框還是 toast。 */
sealed interface CheckOutcome {
    data object UpToDate : CheckOutcome
    data class Available(val update: AvailableUpdate) : CheckOutcome
    data class Failed(val reason: String) : CheckOutcome
}

/**
 * 檢查 GitHub Releases 上有沒有比目前安裝更新的版本。手動檢查一律查；自動檢查一天最多一次。
 *
 * 找到的新版會存下來：一天只查一次，App 重啟後小紅點不能因此消失。
 */
@Singleton
class UpdateChecker internal constructor(
    private val releases: GitHubReleases,
    private val appSettings: AppSettings,
    private val store: UpdateStore,
    private val installedVersionName: String,
    /** 依偏好排序，見 [toUpdateFor]。 */
    private val abis: List<String>,
    private val now: () -> Long,
    private val portalRepository: PortalRepository? = null,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        appSettings: AppSettings,
        portalRepository: PortalRepository,
    ) : this(
        releases = GitHubReleases(),
        appSettings = appSettings,
        store = PrefsUpdateStore(context),
        installedVersionName = BuildConfig.VERSION_NAME,
        abis = Build.SUPPORTED_ABIS.toList(),
        now = System::currentTimeMillis,
        portalRepository = portalRepository,
    )

    private val installed = Version.fromVersionName(installedVersionName)
    private val mutex = Mutex()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _lastResult = MutableStateFlow(storedResult())
    val lastResult: StateFlow<CheckResult> = _lastResult.asStateFlow()

    private val _hasPendingUpdate = MutableStateFlow(false)

    /** 有新版且沒被略過：設定的導覽項目顯示小紅點。 */
    val hasPendingUpdate: StateFlow<Boolean> = _hasPendingUpdate.asStateFlow()

    init {
        refreshPending()
    }

    /** 不看間隔，也不看略過的版本。 */
    suspend fun check(): CheckOutcome = mutex.withLock {
        checkLocked()
    }

    /** App 進前景時呼叫。距上次成功檢查不到 [CHECK_INTERVAL] 就不查；並發呼叫在鎖內二次校驗防重複請求。 */
    suspend fun checkIfDue(): CheckOutcome? {
        if (!appSettings.autoCheckUpdates.value || isRecent()) return null
        return mutex.withLock {
            if (!appSettings.autoCheckUpdates.value || isRecent()) return@withLock null
            checkLocked()
        }
    }

    /** 检查某版本是否已被用户手动跳过。 */
    fun isSkipped(version: Version): Boolean = store.skippedVersion == version.toString()

    private suspend fun checkLocked(): CheckOutcome {
        _isChecking.value = true
        return try {
            val includePrereleases = appSettings.includePrereleases.value
            var portalError: Throwable? = null
            val portalUpdate = if (portalRepository != null) {
                val res = portalRepository.fetchLatestApk(
                    abis = abis,
                    includeDebug = includePrereleases,
                )
                portalError = res.exceptionOrNull()
                res.getOrNull()?.toAvailableUpdateIfNewer(installed)
            } else {
                null
            }

            // 优先使用自建资源站（hwsawf.asia）返回的更高版本；若资源站未返回更新或不可达则回退 GitHub Releases
            val update = if (portalUpdate != null) {
                portalUpdate
            } else {
                val ghResult = runCatching {
                    releases.newest(includePrereleases)?.toUpdateFor(installed, abis)
                }
                if (ghResult.isFailure) {
                    val ghErr = ghResult.exceptionOrNull()
                    if (ghErr is CancellationException) throw ghErr
                    // 若资源站成功返回（只是暂无更新），不因 GitHub 网络受限而报错
                    if (portalRepository != null && portalError == null) {
                        Timber.i("Portal is up-to-date; ignoring GitHub fallback error: %s", ghErr?.message)
                        null
                    } else {
                        throw (portalError ?: ghErr!!)
                    }
                } else {
                    ghResult.getOrNull()
                }
            }

            val checkedAt = now().coerceAtLeast(1L)
            store.lastCheckedAtMs = checkedAt
            store.lastAvailable = update
            _lastResult.value = storedResult()
            refreshPending()
            update?.let { CheckOutcome.Available(it) } ?: CheckOutcome.UpToDate
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Update check failed")
            CheckOutcome.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            _isChecking.value = false
        }
    }

    private fun PortalApkRelease.toAvailableUpdateIfNewer(installed: Version?): AvailableUpdate? {
        val ver = parsedVersion ?: return null
        if (installed != null && ver <= installed) return null
        val digest = sha256.takeIf { it.length == 64 }?.let { "sha256:$it" }
        val asset = ReleaseAsset(
            name = filename,
            downloadUrl = downloadUrl,
            size = sizeBytes,
            digest = digest,
        )
        val notesHtml = changelog.takeIf { it.isNotBlank() }?.let { raw ->
            raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\n", "<br/>")
        }
        return AvailableUpdate(
            version = ver,
            prerelease = buildType.equals("debug", ignoreCase = true),
            pageUrl = pageUrl,
            apk = asset,
            notesHtml = notesHtml,
        )
    }

    /**
     * 上次成功檢查在 [CHECK_INTERVAL] 之內。
     * 同時防護壁鐘回撥（elapsed < 0）與未檢查/異常負時間戳（last <= 0），避免永久阻斷自動檢查。
     */
    fun isRecent(): Boolean {
        val last = store.lastCheckedAtMs
        if (last <= 0L) return false
        val elapsed = now() - last
        return elapsed in 0L until CHECK_INTERVAL.inWholeMilliseconds
    }

    /** 小紅點不再為這個版本亮；更新的版本照樣亮。 */
    fun skip(version: Version) {
        store.skippedVersion = version.toString()
        refreshPending()
    }

    /** 對稱清除已略過版本標記，讓既有可用版本重新顯示提醒。 */
    fun clearSkip() {
        store.skippedVersion = null
        refreshPending()
    }

    /** 切換 prerelease 後，舊的結果不再代表新的範圍。 */
    fun invalidate() {
        store.lastCheckedAtMs = 0L
        store.lastAvailable = null
        _lastResult.value = CheckResult.NeverChecked
        refreshPending()
    }

    /** 已裝上的版本不算新版，即使紀錄是在舊版 App 裡存的。 */
    private fun storedResult(): CheckResult {
        val checkedAt = store.lastCheckedAtMs
        if (checkedAt <= 0L) return CheckResult.NeverChecked
        val available = store.lastAvailable?.takeIf { installed == null || it.version > installed }
        return available?.let { CheckResult.Available(it, checkedAt) } ?: CheckResult.UpToDate(checkedAt)
    }

    private fun refreshPending() {
        val available = (_lastResult.value as? CheckResult.Available)?.update
        _hasPendingUpdate.value = available != null && available.version.toString() != store.skippedVersion
    }

    private companion object {
        val CHECK_INTERVAL = 24.hours
    }
}
