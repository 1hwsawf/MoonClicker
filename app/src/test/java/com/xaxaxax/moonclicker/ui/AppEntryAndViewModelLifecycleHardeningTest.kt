package com.xaxaxax.moonclicker.ui

import android.content.Context
import com.xaxaxax.moonclicker.NAV_TARGET_SCRIPTS
import com.xaxaxax.moonclicker.NAV_TARGET_SETTINGS
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.DisplayConfig
import com.xaxaxax.moonclicker.normalizeNavTarget
import com.xaxaxax.moonclicker.permission.HealthFixAction
import com.xaxaxax.moonclicker.permission.PermissionManager
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import com.xaxaxax.moonclicker.ui.displaydetail.DisplayThumbnailCache
import com.xaxaxax.moonclicker.ui.displays.DisplaysViewModel
import com.xaxaxax.moonclicker.ui.permission.HealthCheckViewModel
import com.xaxaxax.moonclicker.ui.setting.UpdateSettingsViewModel
import com.xaxaxax.moonclicker.ui.setting.UpdateToast
import com.xaxaxax.moonclicker.ui.setting.isValidEmulatorResolution
import com.xaxaxax.moonclicker.update.CheckResult
import com.xaxaxax.moonclicker.update.DownloadState
import com.xaxaxax.moonclicker.update.UpdateChecker
import com.xaxaxax.moonclicker.update.UpdateDownloader
import com.xaxaxax.moonclicker.update.UpdateInstaller
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppEntryAndViewModelLifecycleHardeningTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun normalizeNavTargetAcceptsOnlyKnownTopLevelTargets() {
        assertEquals(NAV_TARGET_SCRIPTS, normalizeNavTarget("scripts"))
        assertEquals(NAV_TARGET_SETTINGS, normalizeNavTarget("  settings  "))
        assertNull(normalizeNavTarget(null))
        assertNull(normalizeNavTarget(""))
        assertNull(normalizeNavTarget("   "))
        assertNull(normalizeNavTarget("unknown_route"))
        assertNull(normalizeNavTarget("../settings"))
    }

    @Test
    fun isValidEmulatorResolutionEnforcesSafeDimensionAndDpiBounds() {
        assertTrue(isValidEmulatorResolution(1080, 1920, 420))
        assertTrue(isValidEmulatorResolution(240, 240, 72))
        assertTrue(isValidEmulatorResolution(8192, 8192, 1200))

        assertFalse(isValidEmulatorResolution(0, 1920, 420))
        assertFalse(isValidEmulatorResolution(-1080, 1920, 420))
        assertFalse(isValidEmulatorResolution(1080, 100, 420))
        assertFalse(isValidEmulatorResolution(10000, 1920, 420))
        assertFalse(isValidEmulatorResolution(1080, 1920, 0))
        assertFalse(isValidEmulatorResolution(1080, 1920, 2000))
    }

    @Test
    fun displaysViewModelRejectsNegativeDisplayIdsAndIsolatesReclaimFailure() = runTest(testDispatcher) {
        val shizuku = mockk<ShizukuManager>(relaxed = true)
        every { shizuku.statusFlow } returns MutableStateFlow(ShizukuConnectionStatus.NOT_RUNNING)
        every { shizuku.status } returns ShizukuConnectionStatus.NOT_RUNNING

        val cache = mockk<DisplayThumbnailCache>(relaxed = true)
        every { cache.updates } returns MutableSharedFlow()

        val settings = mockk<AppSettings>(relaxed = true)
        every { settings.externalDisplaysVisible } returns MutableStateFlow(false)
        every { settings.virtualDisplayMaxFps } returns MutableStateFlow(0)
        every { settings.virtualDeviceEnabled } returns MutableStateFlow(false)

        val reclaimer = mockk<VirtualDisplayReclaimer>(relaxed = true)
        coEvery { reclaimer.reclaimOrphans(any(), any()) } throws IllegalStateException("ipc broken")

        val vm = DisplaysViewModel(shizuku, cache, settings, reclaimer)
        advanceUntilIdle()

        var frameRateApplied: Boolean? = null
        vm.setDisplayFrameRate(displayId = -1, fps = 60) { frameRateApplied = it }
        assertEquals(false, frameRateApplied)

        vm.toggleMirror(displayId = -2, enable = true)
        vm.destroyDisplay(displayId = -3)
        advanceUntilIdle()

        verify(exactly = 0) { cache.remove(any()) }
        verify(exactly = 0) { reclaimer.releaseVirtualDisplayLease(any()) }

        var reclaimed = -1
        vm.reclaimOrphanDisplays { reclaimed = it }
        advanceUntilIdle()
        assertEquals(0, reclaimed)

        // createDisplay 必须经过 DisplayConfig.sanitized() 清洗非法参数
        vm.createDisplay(DisplayConfig(name = "  ", width = -10, height = 0, densityDpi = -1, maxFps = 999))
        advanceUntilIdle()
        verify(atLeast = 1) { settings.setVirtualDisplayMaxFps(120) }
        vm.viewModelScope.cancel()
    }

    @Test
    fun updateSettingsViewModelEnforcesSymmetricLifecycleAndIsolatesFailures() = runTest(testDispatcher) {
        val settings = mockk<AppSettings>(relaxed = true)
        every { settings.autoCheckUpdates } returns MutableStateFlow(true)
        every { settings.includePrereleases } returns MutableStateFlow(false)

        val checker = mockk<UpdateChecker>(relaxed = true)
        every { checker.lastResult } returns MutableStateFlow<CheckResult>(CheckResult.NeverChecked)
        every { checker.isChecking } returns MutableStateFlow(false)
        coEvery { checker.check() } throws RuntimeException("network exploded")

        val downloader = mockk<UpdateDownloader>(relaxed = true)
        every { downloader.state } returns MutableStateFlow<DownloadState>(DownloadState.None)
        coEvery { downloader.refresh() } returns DownloadState.None
        coEvery { downloader.cancel() } throws IllegalStateException("dm dead")

        val installer = mockk<UpdateInstaller>(relaxed = true)
        every { installer.installRequested } returns MutableStateFlow(false)

        val vm = UpdateSettingsViewModel(settings, checker, downloader, installer)
        vm.onResume()
        advanceUntilIdle()
        verify { installer.setSettingsVisible(true) }

        // onRowClick 遇到未捕获异常时必须转化为 UpdateToast.Failed，而不是崩掉 viewModelScope
        vm.onRowClick()
        advanceUntilIdle()
        val toast = vm.toast.value
        assertTrue(toast is UpdateToast.Failed)
        assertEquals("network exploded", (toast as UpdateToast.Failed).reason)

        // cancelDownload 遇到异常时也不应崩溃
        vm.cancelDownload()
        advanceUntilIdle()
        coVerify { downloader.cancel() }

        // 对称释放：通过 onPause 复位 settingsVisible(false)
        vm.onPause()
        verify { installer.setSettingsVisible(false) }
        vm.viewModelScope.cancel()
    }

    @Test
    fun healthCheckViewModelIsolatesFixActionExceptions() = runTest(testDispatcher) {
        val context = mockk<Context>(relaxed = true)
        val settings = mockk<AppSettings>(relaxed = true)
        every { settings.workMode } returns MutableStateFlow(com.xaxaxax.moonclicker.backend.WorkMode.SHIZUKU)

        val shizuku = mockk<ShizukuManager>(relaxed = true)
        every { shizuku.statusFlow } returns MutableStateFlow(ShizukuConnectionStatus.NOT_RUNNING)
        every { shizuku.wirelessAdbStatusFlow } returns MutableStateFlow(
            com.xaxaxax.moonclicker.adb.WirelessAdbStatusSnapshot()
        )
        every { shizuku.startUserService() } throws SecurityException("shizuku bind denied")

        val permissionManager = PermissionManager(context)

        val vm = HealthCheckViewModel(context, settings, shizuku, permissionManager)
        advanceUntilIdle()

        vm.executeFix(HealthFixAction.CONNECT_SHIZUKU)
        assertEquals("拉起 Shizuku 服务失败，请检查 Shizuku 状态", vm.message.value)

        vm.consumeMessage()
        assertNull(vm.message.value)
        vm.viewModelScope.cancel()
    }
}
