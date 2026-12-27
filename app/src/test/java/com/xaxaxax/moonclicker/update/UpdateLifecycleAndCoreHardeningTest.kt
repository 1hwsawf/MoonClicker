package com.xaxaxax.moonclicker.update

import com.xaxaxax.moonclicker.core.AppLocale
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.DisplayConfig
import com.xaxaxax.moonclicker.core.buildDisplayInfoOrNull
import com.xaxaxax.moonclicker.core.normalizeDisplayRotation
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.hours

class UpdateLifecycleAndCoreHardeningTest {

    @Test
    fun updateCheckerRecoversFromClockRollbackDeduplicatesConcurrentChecksAndClearsSkip() = runTest {
        val store = MemoryUpdateStore()
        var nowMs = 100.hours.inWholeMilliseconds
        val fetches = AtomicInteger(0)
        val firstFetchStarted = CountDownLatch(1)
        val releaseFetch = CountDownLatch(1)

        val checker = UpdateChecker(
            releases = GitHubReleases {
                fetches.incrementAndGet()
                firstFetchStarted.countDown()
                releaseFetch.await(5, TimeUnit.SECONDS)
                """{"tag_name":"v1.2.0","html_url":"https://example.test/v1.2.0"}"""
            },
            appSettings = mockk<AppSettings> {
                every { autoCheckUpdates } returns MutableStateFlow(true)
                every { includePrereleases } returns MutableStateFlow(false)
            },
            store = store,
            installedVersionName = "1.0.0",
            abis = listOf("arm64-v8a"),
            now = { nowMs },
        )

        // 1. 未检查或异常负时间戳不视为 recent
        assertFalse(checker.isRecent())
        store.lastCheckedAtMs = -500L
        assertFalse(checker.isRecent())
        store.lastCheckedAtMs = 0L

        // 2. 并发 checkIfDue 在互斥锁内二次校验，只发起 1 次远端请求
        val job1 = async(Dispatchers.IO) { checker.checkIfDue() }
        assertTrue(firstFetchStarted.await(5, TimeUnit.SECONDS))
        val job2 = async(Dispatchers.IO) { checker.checkIfDue() }
        Thread.sleep(50)
        releaseFetch.countDown()
        job1.await()
        job2.await()
        assertEquals(1, fetches.get())
        assertTrue(checker.isRecent())
        assertTrue(checker.hasPendingUpdate.value)

        // 3. 系统壁钟回拨（now < lastCheckedAtMs）不应永久锁死自动检查
        nowMs -= 1.hours.inWholeMilliseconds
        assertFalse(checker.isRecent())

        // 4. 对称 skip / clearSkip
        checker.skip(Version(1, 2, 0))
        assertFalse(checker.hasPendingUpdate.value)
        checker.clearSkip()
        assertTrue(checker.hasPendingUpdate.value)
    }

    @Test
    fun updateStoreCodecRejectsOversizedAndCorruptedJsonSafely() {
        val record = DownloadRecord(
            id = 42L,
            version = Version(1, 2, 0),
            fileName = "MoonClicker.apk",
            sha256 = "abc123",
            pageUrl = "https://example.test/v1.2.0",
            verified = true,
        )
        val encoded = UpdateStoreCodec.encodeOrNull(record, "download")
        assertNotNull(encoded)
        assertEquals(record, UpdateStoreCodec.decodeOrNull<DownloadRecord>(encoded, "download"))

        // 损坏 JSON 与超长载荷安全返回 null 不崩溃
        assertNull(UpdateStoreCodec.decodeOrNull<DownloadRecord>("{broken-json", "download"))
        val oversized = "x".repeat(UpdateStoreCodec.MAX_STORED_JSON_CHARS + 1)
        assertNull(UpdateStoreCodec.decodeOrNull<DownloadRecord>(oversized, "download"))
        assertNull(UpdateStoreCodec.encodeOrNull<DownloadRecord>(null, "download"))
    }

    @Test
    fun updateInstallerIsolatesQueryNotifierAndLaunchFailuresAndRejectsNegativeDownloadId() {
        val scriptQueryThrows = true
        val notifyThrows = true
        val cancelThrows = true
        val launchThrows = true
        val launchedIds = mutableListOf<Long>()
        var notifyAttempts = 0

        val installer = UpdateInstaller(
            isScriptRunning = {
                if (scriptQueryThrows) throw IllegalStateException("session unavailable")
                false
            },
            notifier = object : ReadyNotifier {
                override fun notifyReady(version: Version) {
                    notifyAttempts++
                    if (notifyThrows) throw SecurityException("denied")
                }

                override fun cancelReady() {
                    if (cancelThrows) throw RuntimeException("nm down")
                }
            },
            canRequestInstalls = { throw SecurityException("pm restricted") },
            launchInstaller = {
                launchedIds += it
                if (launchThrows) throw IllegalStateException("no package installer")
            },
        )

        // 1. canInstall 异常安全回退 false
        assertFalse(installer.canInstall())

        // 2. isScriptRunning 抛异常时保守视作运行中（不打断脚本），转通知且隔离通知异常
        installer.setSettingsVisible(true)
        installer.onVerified(Version(1, 2, 0))
        assertFalse(installer.installRequested.value)
        assertEquals(1, notifyAttempts)

        // 3. 负数 downloadId 被直接拦截
        installer.install(-1L)
        assertTrue(launchedIds.isEmpty())

        // 4. cancelReady 抛异常不阻断启动安装器，launchInstaller 抛异常也不向外崩溃
        installer.install(99L)
        assertEquals(listOf(99L), launchedIds)
    }

    @Test
    fun updateDownloadReceiverIsolatesErrorsAlwaysFinishesAndRethrowsCancellation() = runTest {
        var finished = 0
        var handled = 0

        // 1. 负数 ID 直接忽略但仍必调用 onFinish
        UpdateDownloadReceiver.handleDownloadCompleteSafely(
            id = -1L,
            onComplete = { handled++ },
            onFinish = { finished++ },
        )
        assertEquals(0, handled)
        assertEquals(1, finished)

        // 2. 业务异常被隔离且保证 pending.finish() 对称释放
        UpdateDownloadReceiver.handleDownloadCompleteSafely(
            id = 7L,
            onComplete = {
                handled++
                throw IllegalStateException("disk full")
            },
            onFinish = { finished++ },
        )
        assertEquals(1, handled)
        assertEquals(2, finished)

        // 3. CancellationException 必须显式透传且同样调用 onFinish
        var cancelledCaught = false
        try {
            UpdateDownloadReceiver.handleDownloadCompleteSafely(
                id = 8L,
                onComplete = { throw CancellationException("cancelled") },
                onFinish = { finished++ },
            )
        } catch (_: CancellationException) {
            cancelledCaught = true
        }
        assertTrue(cancelledCaught)
        assertEquals(3, finished)
    }

    @Test
    fun coreLocaleDisplayConfigAndDisplayInfoEnforceSafeBounds() {
        // 1. AppLocale 拒绝空白、控制字符、过长与无效语言标签
        assertNull(AppLocale.resolveLocaleOrNull(""))
        assertNull(AppLocale.resolveLocaleOrNull("   "))
        assertNull(AppLocale.resolveLocaleOrNull("zh\nCN"))
        assertNull(AppLocale.resolveLocaleOrNull("!!!"))
        assertNull(AppLocale.resolveLocaleOrNull("und"))
        assertNull(AppLocale.resolveLocaleOrNull("a".repeat(40)))
        assertEquals("zh", AppLocale.resolveLocaleOrNull("zh-CN")?.language)
        assertEquals("en", AppLocale.resolveLocaleOrNull(" en-US ")?.language)

        // 2. DisplayConfig.sanitized() 清洗控制字符并钳制尺寸、DPI 与帧率
        val sanitized = DisplayConfig(
            name = "  \n\t  ",
            width = -100,
            height = 99999,
            densityDpi = 10,
            maxFps = 999,
        ).sanitized()
        assertEquals(DisplayConfig.DEFAULT_NAME, sanitized.name)
        assertEquals(DisplayConfig.MIN_DIMENSION, sanitized.width)
        assertEquals(DisplayConfig.MAX_DIMENSION, sanitized.height)
        assertEquals(DisplayConfig.MIN_DPI, sanitized.densityDpi)
        assertEquals(120, sanitized.maxFps)

        // 3. VirtualDisplays buildDisplayInfoOrNull 与旋转归一化
        assertNull(buildDisplayInfoOrNull(-1, "Main", 1080, 1920, 420, 0))
        assertNull(buildDisplayInfoOrNull(0, "Main", 0, 1920, 420, 0))
        assertNull(buildDisplayInfoOrNull(0, "Main", 1080, -1, 420, 0))

        val info = buildDisplayInfoOrNull(2, "Virt\n\rScreen", 720, 1280, 0, -1)
        assertNotNull(info)
        assertEquals("VirtScreen", info!!.name)
        assertEquals(320, info.densityDpi)
        assertEquals(3, info.rotation)
        assertEquals(1, normalizeDisplayRotation(5))
    }
}
