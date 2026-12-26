package com.xaxaxax.moonclicker.service

import com.xaxaxax.moonclicker.engine.state.EngineEventType
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.engine.state.EngineStateRepository
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EngineServiceMutingMirrorStateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ─── DisplayMirrorRegistry ───

    @Test
    fun displayMirrorRegistry_legacyMirrorIncrementsRefCountInsteadOfLeaking() {
        val registry = DisplayMirrorRegistry<String>()

        // API < 34: 首次建立 Legacy SurfaceControl 镜像
        assertFalse(registry.tryIncrementExisting(0))
        registry.registerLegacyMirror(0, "token-0")
        assertTrue(registry.isDisplayMirrorActive(0))
        assertEquals(1, registry.refCount(0))
        assertEquals(0, registry.resolveDistributorId(0))

        // 第二次 acquire 必须命中已有 Legacy 镜像并递增引用计数，而非重新创建覆盖旧 token
        assertTrue(registry.tryIncrementExisting(0))
        assertEquals(2, registry.refCount(0))

        // 首次 release 仅递减计数，不销毁
        assertEquals(DisplayMirrorRegistry.ReleaseAction.Decremented(1), registry.release(0))
        assertTrue(registry.isDisplayMirrorActive(0))

        // 第二次 release 归零后返回 DestroyLegacy
        assertEquals(DisplayMirrorRegistry.ReleaseAction.DestroyLegacy(0, "token-0"), registry.release(0))
        assertFalse(registry.isDisplayMirrorActive(0))
        assertEquals(DisplayMirrorRegistry.ReleaseAction.None, registry.release(0))
    }

    @Test
    fun displayMirrorRegistry_virtualMirrorAndDrainAllSymmetry() {
        val registry = DisplayMirrorRegistry<String>()
        registry.registerVirtualMirror(sourceDisplayId = 0, mirrorVdId = 50)
        registry.registerLegacyMirror(sourceDisplayId = 1, token = "legacy-1")

        assertEquals(setOf(50), registry.internalMirrorDisplayIds())
        assertEquals(50, registry.resolveDistributorId(0))
        assertEquals(1, registry.resolveDistributorId(1))
        assertTrue(registry.tryIncrementExisting(0))
        assertEquals(2, registry.refCount(0))

        val drained = registry.drainAll()
        assertEquals(2, drained.size)
        assertTrue(drained.contains(DisplayMirrorRegistry.ReleaseAction.DestroyVirtualDisplay(50)))
        assertTrue(drained.contains(DisplayMirrorRegistry.ReleaseAction.DestroyLegacy(1, "legacy-1")))
        assertFalse(registry.isDisplayMirrorActive(0))
        assertFalse(registry.isDisplayMirrorActive(1))
        assertTrue(registry.internalMirrorDisplayIds().isEmpty())
    }

    // ─── AppMutingRecordStore ───

    @Test
    fun appMutingRecordStore_roundTripMalformedEntryResilienceBoundsAndTempCleanup() {
        val recordFile = File(tempFolder.root, "muted-apps.json")
        val tempFile = File(recordFile.path + ".tmp")
        val store = AppMutingRecordStore(recordFile, maxRecordFileBytes = 4096L)

        // 孤儿 .tmp 清理
        tempFile.writeText("orphan")
        assertEquals(1, store.cleanupOrphanTemps())
        assertFalse(tempFile.exists())

        // 正常读写回环（兼容既有 JSON 数组结构）
        val input = mapOf(
            "com.demo.game" to mapOf(
                "android:play_audio" to 0,
                "android:take_audio_focus" to 3,
            ),
        )
        store.write(input)
        assertTrue(recordFile.exists())
        assertFalse(tempFile.exists())
        assertEquals(input, store.read())

        // 混入畸形条目时跳过坏条目，保留合法记录
        recordFile.writeText(
            """[{"package":"com.ok.app","op":"android:play_audio","mode":0},{"package":"","op":"x","mode":1},{"bad":true},"not-obj"]"""
        )
        assertEquals(mapOf("com.ok.app" to mapOf("android:play_audio" to 0)), store.read())

        // 超大文件拦截防 OOM
        recordFile.writeText("[" + " ".repeat(5000) + "]")
        assertTrue(store.read().isEmpty())

        // 空表写盘对称删除记录文件与残留 .tmp
        tempFile.writeText("stale")
        store.write(emptyMap())
        assertFalse(recordFile.exists())
        assertFalse(tempFile.exists())
    }

    // ─── ViewTreeQuery ───

    @Test
    fun viewTreeQuery_truncatesOversizedAccessibilityText() {
        val short = "hello"
        assertEquals(short, ViewTreeQuery.truncateAccessibilityText(short, maxChars = 16))
        val huge = "a".repeat(5000)
        assertEquals(ViewTreeQuery.MAX_TEXT_CHARS, ViewTreeQuery.truncateAccessibilityText(huge).length)
    }

    // ─── EngineStateRepository ───

    @Test
    fun engineStateRepository_latchesTerminalStateTruncatesErrorAndIsolatesBadVisionEntries() {
        val repo = EngineStateRepository("script-1")
        assertEquals(EngineRunState.Starting, repo.state.value.runState)

        // 正常视觉结果 + 畸形/NaN 条目混合 -> 跳过坏条目并保留有效结果
        val mixedVision = """[
            {"name":"btn","found":true,"x":10,"y":20,"width":30,"height":40,"cx":25,"cy":40,"confidence":0.95},
            {"name":"bad_nan","found":true,"x":"NaN","y":0,"width":1,"height":1,"cx":0,"cy":0,"confidence":0.5},
            {"name":"missing_fields","found":true}
        ]"""
        repo.onEvent(EngineEventType.VISION_RESULT, mixedVision)
        assertEquals(1, repo.state.value.lastVisionResult.size)
        assertEquals("btn", repo.state.value.lastVisionResult[0].name)
        assertEquals(0.95, repo.state.value.lastVisionResult[0].confidence, 1e-6)

        // 正常进入 Running -> Finished，随后迟到的 RUNNING 不可回退终态
        repo.onEvent(EngineEventType.RUNNING, "")
        assertEquals(EngineRunState.Running, repo.state.value.runState)
        repo.onEvent(EngineEventType.FINISHED, "")
        assertEquals(EngineRunState.Finished, repo.state.value.runState)
        repo.onEvent(EngineEventType.RUNNING, "")
        assertEquals(EngineRunState.Finished, repo.state.value.runState)

        // 超长错误载荷截断至 MAX_ERROR_CHARS
        val hugeError = "E".repeat(EngineStateRepository.MAX_ERROR_CHARS + 500)
        repo.onEvent(EngineEventType.ERROR, hugeError)
        val errState = repo.state.value.runState as EngineRunState.Error
        assertEquals(EngineStateRepository.MAX_ERROR_CHARS, errState.message.length)
    }
}
