package com.xaxaxax.moonclicker.update

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

class UpdateHardeningTest {

    @Test
    fun gitHubReleasesHandlesOverflowVersionsEmptyDigestAndOversizedResponses() {
        // 1. 超大版本号不抛 NumberFormatException，安全返回 null
        assertNull(Version.fromTag("v99999999999999999999.0.0"))
        assertNull(Version.fromVersionName("99999999999999999999.1.2"))

        // 2. 空的 sha256: 前缀安全视为 null，防止后续必然判为 CORRUPTED
        val emptyDigest = ReleaseAsset("a.apk", "https://example.test/a.apk", 10, "sha256:   ")
        assertNull(emptyDigest.sha256)

        // 3. 有界响应流超过上限时抛出 IOException 防 OOM
        val small = GitHubReleases.readBoundedUtf8(ByteArrayInputStream("ok".toByteArray()), maxBytes = 16)
        assertEquals("ok", small)
        var overflowCaught = false
        try {
            GitHubReleases.readBoundedUtf8(ByteArrayInputStream(ByteArray(32) { 'x'.code.toByte() }), maxBytes = 16)
        } catch (_: IOException) {
            overflowCaught = true
        }
        assertTrue(overflowCaught)
    }

    @Test
    fun updateDownloaderSanitizesFileNameRejectsBadUrlAndIsolatesBackendAndCallbackFailures() = runTest {
        val enqueuedNames = mutableListOf<String>()
        var enqueueThrows = false
        var removeThrows = false
        val statuses = mutableMapOf<Long, DownloadStatus>()
        val files = mutableMapOf<Long, ByteArray>()
        var nextId = 1L

        val backend = object : DownloadBackend {
            override fun enqueue(url: String, fileName: String, title: String): Long {
                if (enqueueThrows) throw SecurityException("DownloadManager disabled")
                enqueuedNames += fileName
                return nextId++.also { statuses[it] = DownloadStatus.InProgress(0, -1) }
            }
            override fun query(id: Long): DownloadStatus? = statuses[id]
            override fun remove(id: Long) {
                if (removeThrows) throw IllegalStateException("remove failed")
                statuses.remove(id)
                files.remove(id)
            }
            override fun open(id: Long): InputStream? = files[id]?.inputStream()
        }

        val store = MemoryUpdateStore()
        var callbackCount = 0
        val downloader = UpdateDownloader(
            backend = backend,
            store = store,
            installedVersionName = "1.0.0",
            title = { "MoonClicker $it" },
            onVerified = {
                callbackCount++
                throw SecurityException("POST_NOTIFICATIONS denied")
            },
        )

        // 1. 非法协议 URL 优雅进入 Failed，不崩溃
        val badUrlUpdate = AvailableUpdate(
            version = Version(1, 2, 0),
            prerelease = false,
            pageUrl = "https://example.test/v1.2.0",
            apk = ReleaseAsset("evil.apk", "file:///etc/passwd", 10, null),
        )
        downloader.start(badUrlUpdate)
        assertEquals(DownloadState.Failed(DownloadFailure.DOWNLOAD_FAILED, "https://example.test/v1.2.0"), downloader.state.value)
        assertTrue(enqueuedNames.isEmpty())

        // 2. enqueue 抛异常优雅进入 Failed
        enqueueThrows = true
        val payload = "apk-bytes".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val traversalUpdate = AvailableUpdate(
            version = Version(1, 2, 0),
            prerelease = false,
            pageUrl = "https://example.test/v1.2.0",
            apk = ReleaseAsset("../../escape/MoonClicker-v1.2.0.apk", "https://example.test/a.apk", payload.size.toLong(), "sha256:$sha"),
        )
        downloader.start(traversalUpdate)
        assertEquals(DownloadState.Failed(DownloadFailure.DOWNLOAD_FAILED, "https://example.test/v1.2.0"), downloader.state.value)

        // 3. 正常入队时文件名路径穿越被剥离；验证成功即使 onVerified 抛异常仍保持 Ready 与 verified=true
        enqueueThrows = false
        downloader.start(traversalUpdate)
        assertEquals(listOf("MoonClicker-v1.2.0.apk"), enqueuedNames)
        assertFalse(enqueuedNames.single().contains("/"))
        assertFalse(enqueuedNames.single().contains(".."))

        statuses[1L] = DownloadStatus.Successful
        files[1L] = payload
        val ready = downloader.refresh()
        assertEquals(DownloadState.Ready(Version(1, 2, 0), 1L), ready)
        assertTrue(store.download?.verified == true)
        assertEquals(1, callbackCount)

        // 4. cancel() 时即便 backend.remove 抛异常也必须清理本地持久化记录与状态
        removeThrows = true
        downloader.cancel()
        assertNull(store.download)
        assertEquals(DownloadState.None, downloader.state.value)
    }
}
