package com.xaxaxax.moonclicker.script

import android.content.Context
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.core.OcrManager
import com.xaxaxax.moonclicker.engine.ScriptEngine
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.engine.state.EngineState
import com.xaxaxax.moonclicker.notification.ScriptStatusNotifier
import com.xaxaxax.moonclicker.overlay.VolumeKeyEmergencyStopper
import com.xaxaxax.moonclicker.overlay.VolumeKeyShortcutAction
import com.xaxaxax.moonclicker.overlay.VolumeKeyTriggerResult
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptSessionAndStopperHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ── VolumeKeyEmergencyStopper 加固契约 ───────────────────────────────

    @Test
    fun volumeStopper_backwardClockJumpDoesNotSuppressEmergencyStop() {
        var now = 10_000L
        val stopper = VolumeKeyEmergencyStopper(debounceMs = 600L) { now }

        assertEquals(
            VolumeKeyTriggerResult.STOPPED,
            stopper.onVolumeDownTriggered(
                VolumeKeyShortcutAction.STOP,
                isAnyScriptRunning = true,
                isAnyScriptPaused = false,
            ),
        )

        // 模拟 NTP / 手动调表导致系统壁钟向后跳变 5 秒，不得误拦截急停
        now = 5_000L
        assertEquals(
            VolumeKeyTriggerResult.STOPPED,
            stopper.onVolumeDownTriggered(
                VolumeKeyShortcutAction.STOP,
                isAnyScriptRunning = true,
                isAnyScriptPaused = false,
            ),
        )

        // 回拨后新的正向防抖窗口（5000..5600）仍正常生效
        now = 5_200L
        assertEquals(
            VolumeKeyTriggerResult.IGNORED,
            stopper.onVolumeDownTriggered(
                VolumeKeyShortcutAction.STOP,
                isAnyScriptRunning = true,
                isAnyScriptPaused = false,
            ),
        )
    }

    @Test
    fun volumeStopper_resetClearsDebounceWindowAndNegativeDebounceIsClamped() {
        var now = 1_000L
        val stopper = VolumeKeyEmergencyStopper(debounceMs = 600L) { now }

        assertEquals(
            VolumeKeyTriggerResult.PAUSED,
            stopper.onVolumeDownTriggered(
                VolumeKeyShortcutAction.PAUSE_RESUME,
                isAnyScriptRunning = true,
                isAnyScriptPaused = false,
            ),
        )
        assertEquals(
            VolumeKeyTriggerResult.IGNORED,
            stopper.onVolumeDownTriggered(
                VolumeKeyShortcutAction.PAUSE_RESUME,
                isAnyScriptRunning = true,
                isAnyScriptPaused = true,
            ),
        )

        stopper.reset()
        assertEquals(
            VolumeKeyTriggerResult.RESUMED,
            stopper.onVolumeDownTriggered(
                VolumeKeyShortcutAction.PAUSE_RESUME,
                isAnyScriptRunning = true,
                isAnyScriptPaused = true,
            ),
        )

        val zeroDebounce = VolumeKeyEmergencyStopper(debounceMs = -100L) { 0L }
        assertEquals(
            VolumeKeyTriggerResult.STOPPED,
            zeroDebounce.onVolumeDownTriggered(VolumeKeyShortcutAction.STOP, true, false),
        )
        assertEquals(
            VolumeKeyTriggerResult.STOPPED,
            zeroDebounce.onVolumeDownTriggered(VolumeKeyShortcutAction.STOP, true, false),
        )
    }

    @Test
    fun volumeShortcutAction_fromStorageIdNormalizesWhitespaceAndCase() {
        assertEquals(VolumeKeyShortcutAction.PAUSE_RESUME, VolumeKeyShortcutAction.fromStorageId("  PAUSE_RESUME "))
        assertEquals(VolumeKeyShortcutAction.OFF, VolumeKeyShortcutAction.fromStorageId("Off\n"))
        assertEquals(VolumeKeyShortcutAction.STOP, VolumeKeyShortcutAction.fromStorageId("unknown"))
        assertEquals(VolumeKeyShortcutAction.STOP, VolumeKeyShortcutAction.fromStorageId(null))
    }

    // ── ScriptSession 加固契约 ──────────────────────────────────────────

    private fun newSession(
        context: Context = mockk(relaxed = true),
        shizukuManager: ShizukuManager = mockk(relaxed = true),
        logStore: PersistentLogStore = mockk(relaxed = true),
    ): ScriptSession = ScriptSession(
        context = context,
        shizukuManager = shizukuManager,
        notifier = mockk<ScriptStatusNotifier>(relaxed = true),
        settings = mockk<AppSettings>(relaxed = true) {
            every { virtualDeviceEnabled } returns MutableStateFlow(false)
            every { emulatorAdaptMode } returns MutableStateFlow(false)
            every { workMode } returns MutableStateFlow(WorkMode.SHIZUKU)
            every { virtualDisplayMaxFps } returns MutableStateFlow(0)
            every { floatingControlEnabled } returns MutableStateFlow(false)
            every { autoOpenFullscreen } returns MutableStateFlow(false)
        },
        ocrManager = mockk<OcrManager>(relaxed = true),
        logStore = logStore,
        displayReclaimer = mockk<VirtualDisplayReclaimer>(relaxed = true),
        runHistoryStore = mockk<ScriptRunHistoryStore>(relaxed = true),
        crashLogManager = mockk<CrashLogManager>(relaxed = true),
    )

    private fun makeScript(id: String): Script {
        val dir = tempFolder.newFolder("script_$id")
        File(dir, "main.lua").writeText("log('ok')")
        return Script(id = id, name = "Script $id", description = "", dir = dir, display = null, uniqueId = id)
    }

    private fun injectRuns(session: ScriptSession, entries: List<Triple<Script, Int, ScriptEngine>>) {
        val runClass = ScriptSession::class.java.declaredClasses.first { it.simpleName == "Run" }
        val ctor = runClass.getDeclaredConstructor(
            Script::class.java,
            Int::class.javaPrimitiveType,
            ScriptEngine::class.java,
        ).apply { isAccessible = true }
        val runsField = ScriptSession::class.java.getDeclaredField("runs").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val runsFlow = runsField.get(session) as MutableStateFlow<Map<String, Any>>
        runsFlow.value = entries.associate { (script, displayId, engine) ->
            script.id to ctor.newInstance(script, displayId, engine)
        }
    }

    @Test
    fun pauseAndResume_areIdempotentAndSkipAlreadyMatchingState() {
        val session = newSession()
        val pausedFlow = MutableStateFlow(false)
        val engine = mockk<ScriptEngine>(relaxed = true) {
            every { isRunning } returns true
            every { isPaused } returns pausedFlow
            every { state } returns MutableStateFlow(EngineState(runState = EngineRunState.Running))
            every { pause() } answers { pausedFlow.value = true }
            every { resume() } answers { pausedFlow.value = false }
        }
        val script = makeScript("s1")
        injectRuns(session, listOf(Triple(script, 0, engine)))

        // 连续两次 pause，仅第一次生效
        session.pause("s1")
        session.pause("s1")
        verify(exactly = 1) { engine.pause() }

        // 连续两次 resume，仅第一次生效
        session.resume("s1")
        session.resume("s1")
        verify(exactly = 1) { engine.resume() }
    }

    @Test
    fun stopAndAwait_isolatesPerEngineFailureAndStopsRemainingScripts() = runBlocking {
        val logStore = mockk<PersistentLogStore>(relaxed = true)
        val session = newSession(logStore = logStore)

        val state1 = MutableStateFlow(EngineState(runState = EngineRunState.Running))
        val state2 = MutableStateFlow(EngineState(runState = EngineRunState.Running))
        var running2 = true

        val failingEngine = mockk<ScriptEngine>(relaxed = true) {
            every { isRunning } returns true
            every { isPaused } returns MutableStateFlow(false)
            every { state } returns state1
            coEvery { stop() } throws IllegalStateException("binder dead")
        }
        val healthyEngine = mockk<ScriptEngine>(relaxed = true) {
            every { isRunning } answers { running2 }
            every { isPaused } returns MutableStateFlow(false)
            every { state } returns state2
            coEvery { stop() } answers {
                running2 = false
                state2.value = EngineState(runState = EngineRunState.Stopped)
            }
        }

        val s1 = makeScript("bad")
        val s2 = makeScript("good")
        injectRuns(session, listOf(Triple(s1, 0, failingEngine), Triple(s2, 2, healthyEngine)))

        session.stopAndAwait(timeoutMs = 50L, reason = RunExitReason.MANUAL_STOP)

        coVerify(exactly = 1) { failingEngine.stop() }
        coVerify(exactly = 1) { healthyEngine.stop() }
        verify { logStore.appendSystem("bad", "SESSION", match { it.contains("收到停止指令") }, any()) }
        verify { logStore.appendSystem("good", "SESSION", match { it.contains("收到停止指令") }, any()) }
    }

    @Test
    fun openFullscreen_isolatesBackgroundActivityLaunchException() {
        val context = mockk<Context>(relaxed = true) {
            every { startActivity(any()) } throws SecurityException("BAL blocked")
        }
        val session = newSession(context = context)

        assertFalse(session.openFullscreen(0))
    }

    @Test
    fun preflightDisplay_rethrowsCancellationAndHandlesServiceFailure() = runBlocking {
        val shizuku = mockk<ShizukuManager>(relaxed = true) {
            every { service } returns null
            every { serviceFlow } returns MutableStateFlow(null)
            coEvery { triggerChannelRecovery(any(), any()) } throws IllegalStateException("no recovery")
        }
        every { shizuku.startUserService() } throws CancellationException("cancelled")
        val session = newSession(shizukuManager = shizuku)

        var caughtCancellation = false
        try {
            session.preflightDisplay(0)
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("CancellationException must not be swallowed", caughtCancellation)

        every { shizuku.startUserService() } throws IllegalStateException("disconnected")
        val res = session.preflightDisplay(0)
        assertFalse(res.ready)
        assertEquals(PreflightFailureCode.SERVICE_UNAVAILABLE, res.failureCode)
    }

    @Test
    fun openIntentUri_rejectsBlankAndControlCharacters() {
        assertFalse(isSafeIntentUri(""))
        assertFalse(isSafeIntentUri("   \t "))
        assertFalse(isSafeIntentUri("https://example.com\r\nX-Inject: 1"))
        assertFalse(isSafeIntentUri("intent://open\u0000bad"))
        assertTrue(isSafeIntentUri("https://example.com/path?a=1"))

        val context = mockk<Context>(relaxed = true)
        context.openIntentUri("   ")
        context.openIntentUri("https://example.com\nfoo")
        verify(exactly = 0) { context.startActivity(any()) }
    }
}
