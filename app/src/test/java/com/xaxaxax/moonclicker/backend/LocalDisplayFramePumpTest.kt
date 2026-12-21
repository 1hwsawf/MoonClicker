package com.xaxaxax.moonclicker.backend

import android.graphics.Bitmap
import android.os.IBinder
import android.view.Surface
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocalDisplayFramePumpTest {

    @Test
    fun `rapid detach and reattach keeps pumping frames without stale thread killing new worker`() {
        val captureCount = AtomicInteger(0)
        val firstFrameLatch = CountDownLatch(1)
        val resumedLatch = CountDownLatch(1)
        val blockFirstCapture = CountDownLatch(1)

        val pump = LocalDisplayFramePump(intervalMs = 30L) {
            val n = captureCount.incrementAndGet()
            if (n == 1) {
                firstFrameLatch.countDown()
                // 模拟旧线程仍阻塞在截屏中，此时外部已执行 detach + 重新 attach
                blockFirstCapture.await(2, TimeUnit.SECONDS)
            } else if (n >= 3) {
                resumedLatch.countDown()
            }
            null
        }

        val surface = mockk<Surface>(relaxed = true) {
            every { isValid } returns true
        }
        val token1 = mockk<IBinder>(relaxed = true)
        val token2 = mockk<IBinder>(relaxed = true)

        assertTrue(pump.attach(surface, token1))
        assertTrue(firstFrameLatch.await(2, TimeUnit.SECONDS))

        // 卸载旧 sink 并立即挂载新 sink，启动新一代工作线程
        assertTrue(pump.detach(token1))
        assertTrue(pump.attach(surface, token2))

        // 放行旧线程，验证其退出不会误杀新线程
        blockFirstCapture.countDown()

        assertTrue("Reattached sink should continue receiving capture cycles", resumedLatch.await(3, TimeUnit.SECONDS))
        pump.shutdown()
    }
}
