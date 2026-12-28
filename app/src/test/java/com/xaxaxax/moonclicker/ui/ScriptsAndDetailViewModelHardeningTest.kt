package com.xaxaxax.moonclicker.ui

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.script.BundledExamples
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptOrganizationStore
import com.xaxaxax.moonclicker.script.ScriptScheduler
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.script.ScriptSessionState
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.ScriptSubscriptionManager
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.ui.scriptdetail.cleanupDeletedScriptResources
import com.xaxaxax.moonclicker.ui.scripts.ScriptsViewModel
import com.xaxaxax.moonclicker.ui.scripts.sanitizeImportDisplayName
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ScriptsAndDetailViewModelHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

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
    fun scriptFromRejectsTraversalUniqueIdsOversizedJsonAndSanitizesDisplayConfig() {
        val dir = tempFolder.newFolder("demo_script")

        // 1. 拦截 "." / ".." / 包含 ".." 与超长 uniqueId
        assertFalse(Script.isValidUniqueId("."))
        assertFalse(Script.isValidUniqueId(".."))
        assertFalse(Script.isValidUniqueId("foo..bar"))
        assertFalse(Script.isValidUniqueId("a".repeat(Script.MAX_UNIQUE_ID_LENGTH + 1)))
        assertTrue(Script.isValidUniqueId("com.demo.my_script-1"))

        val traversalScript = Script.from(dir, """{"uniqueId":"..","name":"evil\nname"}""")
        assertNull(traversalScript.uniqueId)
        assertEquals("evil name", traversalScript.name)

        // 2. 超大 script.json 直接安全降级，不 OOM
        val oversizedJson = " ".repeat(Script.MAX_META_JSON_CHARS + 10)
        val oversizedScript = Script.from(dir, oversizedJson)
        assertNull(oversizedScript.uniqueId)
        assertEquals("demo_script", oversizedScript.name)

        // 3. 非法 display 尺寸/帧率被 DisplayConfig.sanitized() 归一化
        val rawMeta = """
            {
              "uniqueId": "com.demo.valid",
              "name": "Demo\r\nTitle",
              "display": { "width": -100, "height": 0, "densityDpi": -5, "maxFps": 999 }
            }
        """.trimIndent()
        val parsed = Script.from(dir, rawMeta)
        assertEquals("com.demo.valid", parsed.uniqueId)
        assertEquals("Demo Title", parsed.name)
        val display = parsed.display
        assertNotNull(display)
        assertTrue(display!!.width > 0)
        assertTrue(display.height > 0)
        assertTrue(display.densityDpi > 0)
        assertEquals(120, display.maxFps)
    }

    @Test
    fun sanitizeImportDisplayNameStripsDirectoriesAndTraversalSegments() {
        assertEquals("demo.zip", sanitizeImportDisplayName("primary:Download/demo.zip"))
        assertEquals("foo.zip", sanitizeImportDisplayName("a\\b\\foo.zip"))
        assertEquals("script", sanitizeImportDisplayName(".."))
        assertEquals("script", sanitizeImportDisplayName("."))
        assertEquals("script", sanitizeImportDisplayName("a/../b..c"))
        assertEquals("script", sanitizeImportDisplayName("   "))
        assertEquals("script", sanitizeImportDisplayName(null))
    }

    @Test
    fun scriptsViewModelIsolatesStoreOrganizationAndExampleFailures() = runTest(testDispatcher) {
        val scriptsRoot = tempFolder.newFolder("scripts_root")
        val context = mockk<Context>(relaxed = true)
        val store = mockk<ScriptStore>(relaxed = true)
        every { store.root } returns scriptsRoot
        every { store.scripts } returns MutableStateFlow(emptyList())
        every { store.refresh() } throws IllegalStateException("disk busy")

        val session = mockk<ScriptSession>(relaxed = true)
        every { session.states } returns MutableStateFlow(emptyMap())

        val shizuku = mockk<ShizukuManager>(relaxed = true)
        every { shizuku.statusFlow } returns MutableStateFlow(ShizukuConnectionStatus.NOT_RUNNING)

        val examples = mockk<BundledExamples>(relaxed = true)
        every { examples.list() } throws RuntimeException("asset corrupted")

        val subManager = mockk<ScriptSubscriptionManager>(relaxed = true)
        every { subManager.subscriptions } returns MutableStateFlow(emptyList())
        every { subManager.rollbackSnapshots } returns MutableStateFlow(emptyMap())
        every { subManager.removeSubscription(any()) } throws IllegalStateException("io fail")

        val settings = mockk<AppSettings>(relaxed = true)
        every { settings.workMode } returns MutableStateFlow(WorkMode.SHIZUKU)
        every { settings.portalBaseUrl } returns MutableStateFlow("https://hwsawf.asia")

        val orgStore = mockk<ScriptOrganizationStore>(relaxed = true)
        every { orgStore.entries } returns MutableStateFlow(emptyMap())
        every { orgStore.togglePin(any(), any()) } throws IllegalStateException("write fail")

        val scheduler = mockk<ScriptScheduler>(relaxed = true)
        val logStore = mockk<PersistentLogStore>(relaxed = true)

        val vm = ScriptsViewModel(
            context, store, session, shizuku, examples, subManager, settings, orgStore, scheduler, logStore,
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        )
        try {
            vm.refresh()
            vm.removeSubscription("sub-1")
            val dummyScript = Script("s1", File(scriptsRoot, "s1"), "Demo", "", null, "com.demo.s1")
            vm.togglePin(dummyScript)
            assertEquals("更新置顶状态失败", vm.message.value)

            vm.showExamples()
            advanceUntilIdle()
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun scriptDetailDeleteContinuesAllCleanupStepsWhenSingleSubsystemFails() {
        val scheduler = mockk<ScriptScheduler>(relaxed = true)
        every { scheduler.remove("demo") } throws IllegalStateException("scheduler io error")
        val orgStore = mockk<ScriptOrganizationStore>(relaxed = true)
        val runHistoryStore = mockk<com.xaxaxax.moonclicker.script.ScriptRunHistoryStore>(relaxed = true)
        every { runHistoryStore.clear("demo") } throws IllegalStateException("history io error")
        val session = mockk<ScriptSession>(relaxed = true)
        val subManager = mockk<ScriptSubscriptionManager>(relaxed = true)

        cleanupDeletedScriptResources(
            scriptId = "demo",
            scheduler = scheduler,
            organizationStore = orgStore,
            runHistoryStore = runHistoryStore,
            session = session,
            subscriptionManager = subManager,
        )

        verify { scheduler.remove("demo") }
        verify { orgStore.removeScript("demo") }
        verify { runHistoryStore.clear("demo") }
        verify { session.clearLogs("demo") }
        verify { subManager.deleteRollbackSnapshots("demo") }
    }
}
