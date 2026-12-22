package com.xaxaxax.moonclicker.overlay

import android.content.Context
import com.xaxaxax.moonclicker.workbench.DisplayScreenshot
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FloatingScreenshotStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun record_evictsOldEntriesWhenMemoryByteBudgetExceeded() {
        val dir = tempFolder.newFolder("ext")
        val context = mockk<Context>(relaxed = true) {
            every { getExternalFilesDir(null) } returns dir
        }
        val store = FloatingScreenshotStore(context).apply {
            maxMemoryBytes = 1000L
        }

        fun makeShot(size: Int) = DisplayScreenshot(
            png = ByteArray(size) { 1 },
            width = 1080,
            height = 1920,
            imageWidth = 540,
            imageHeight = 960,
        )

        store.record(0, makeShot(450))
        store.record(0, makeShot(450))
        assertEquals(2, store.list().size)
        assertEquals(900L, store.memoryBytes())

        store.record(0, makeShot(450))
        assertEquals(2, store.list().size)
        assertEquals(900L, store.memoryBytes())
        assertNotNull(store.latest())

        store.record(0, makeShot(1500))
        assertEquals(1, store.list().size)
        assertEquals(1500L, store.memoryBytes())

        store.clearMemoryCache()
        assertEquals(0, store.list().size)
        assertEquals(0L, store.memoryBytes())
    }
}
