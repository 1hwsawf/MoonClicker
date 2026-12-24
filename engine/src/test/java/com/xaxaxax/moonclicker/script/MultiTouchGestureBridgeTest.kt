package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.IMoonClickerService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.hypot

class MultiTouchGestureBridgeTest {

    data class RecordedSwipe(
        val pointerId: Int,
        val displayId: Int,
        val points: IntArray,
        val durationMs: Long,
        val keep: Boolean,
    )

    private fun fakeService(recorded: MutableList<RecordedSwipe>): IMoonClickerService =
        Proxy.newProxyInstance(
            IMoonClickerService::class.java.classLoader,
            arrayOf(IMoonClickerService::class.java),
        ) { _, method, args ->
            if (method.name == "multiTouchSwipe" && args != null) {
                recorded += RecordedSwipe(
                    pointerId = args[0] as Int,
                    displayId = args[1] as Int,
                    points = (args[2] as IntArray).copyOf(),
                    durationMs = args[3] as Long,
                    keep = args[4] as Boolean,
                )
            }
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        } as IMoonClickerService

    @Test
    fun pinchGeneratesSymmetricZoomTrajectories() {
        val recorded = CopyOnWriteArrayList<RecordedSwipe>()
        val bridge = MultiTouchGestureBridge(
            service = fakeService(recorded),
            displayId = 2,
            sleepFn = { _, _ -> true },
        )

        val resp = String(
            bridge.dispatch(
                "pinch",
                "{\"cx\":500,\"cy\":800,\"startRadius\":80,\"endRadius\":240,\"angleDeg\":0,\"durationMs\":300,\"steps\":6}",
            ),
            StandardCharsets.UTF_8,
        )
        assertTrue("pinch failed: $resp", resp.contains("\"ok\":true"))
        assertEquals(2, recorded.size)
        val a = recorded[0]
        val b = recorded[1]
        assertEquals(2, a.displayId)
        assertEquals(12, a.points.size)
        assertEquals(580, a.points[0])
        assertEquals(800, a.points[1])
        assertEquals(740, a.points[10])
        assertEquals(800, a.points[11])

        assertEquals(420, b.points[0])
        assertEquals(800, b.points[1])
        assertEquals(260, b.points[10])
        assertEquals(800, b.points[11])
    }

    @Test
    fun rotateMaintainsConstantRadiusAcrossArc() {
        val recorded = CopyOnWriteArrayList<RecordedSwipe>()
        val bridge = MultiTouchGestureBridge(
            service = fakeService(recorded),
            displayId = 0,
            sleepFn = { _, _ -> true },
        )

        val resp = String(
            bridge.dispatch(
                "rotate",
                "{\"cx\":500,\"cy\":500,\"radius\":100,\"startAngleDeg\":0,\"deltaAngleDeg\":90,\"steps\":5}",
            ),
            StandardCharsets.UTF_8,
        )
        assertTrue(resp.contains("\"ok\":true"))
        assertEquals(2, recorded.size)
        val a = recorded[0].points
        assertEquals(600, a[0])
        assertEquals(500, a[1])
        assertEquals(500, a[a.size - 2])
        assertEquals(600, a[a.size - 1])
        for (i in 0 until a.size step 2) {
            val dist = hypot((a[i] - 500).toDouble(), (a[i + 1] - 500).toDouble())
            assertTrue("radius drifted: $dist", dist in 98.0..102.0)
        }
    }

    @Test
    fun multiTouchTracksHeldPointersAndReleasesSymmetrically() {
        val recorded = CopyOnWriteArrayList<RecordedSwipe>()
        val bridge = MultiTouchGestureBridge(
            service = fakeService(recorded),
            displayId = 1,
            sleepFn = { _, _ -> true },
        )

        val payload = """
            [
              {"id":1,"points":[[100,200],[300,400]],"durationMs":200,"keep":true},
              {"id":2,"points":[[500,600],[700,800]],"durationMs":150,"delayMs":50,"keep":true},
              {"id":3,"points":[[50,50]],"durationMs":100,"keep":false}
            ]
        """.trimIndent()
        val resp = String(bridge.dispatch("multi_touch", payload), StandardCharsets.UTF_8)
        assertTrue("multi_touch failed: $resp", resp.contains("\"fingers\":3"))
        assertEquals(3, recorded.size)

        val active = String(bridge.dispatch("active_pointers"), StandardCharsets.UTF_8)
        assertTrue(active.contains("\"count\":2"))
        assertTrue(active.contains("[1,2]"))

        val relOne = String(bridge.dispatch("release", "{\"id\":1}"), StandardCharsets.UTF_8)
        assertTrue(relOne.contains("\"released\":true"))

        val relAll = String(bridge.dispatch("release_all"), StandardCharsets.UTF_8)
        assertTrue(relAll.contains("\"releasedCount\":1"))
        assertEquals(5, recorded.size)
        assertEquals(false, recorded[3].keep)
        assertEquals(false, recorded[4].keep)
    }

    @Test
    fun cancellationAbortsWaitAndReleasesTransientPointers() {
        val recorded = CopyOnWriteArrayList<RecordedSwipe>()
        val token = ScriptCancellationToken()
        val bridge = MultiTouchGestureBridge(
            service = fakeService(recorded),
            displayId = 0,
        )
        Thread {
            Thread.sleep(60)
            token.cancel()
        }.start()

        val resp = String(
            bridge.dispatch(
                "pinch",
                "{\"cx\":300,\"cy\":300,\"startRadius\":50,\"endRadius\":150,\"durationMs\":5000}",
                token,
            ),
            StandardCharsets.UTF_8,
        )
        assertTrue("expected cancelled=true: $resp", resp.contains("\"cancelled\":true"))
        // 2 个起始注入 + 2 个中断抬起清理
        assertEquals(4, recorded.size)
        assertEquals(0L, recorded[2].durationMs)
        assertEquals(0L, recorded[3].durationMs)
    }

    @Test
    fun invalidInputsReturnStructuredErrors() {
        val recorded = CopyOnWriteArrayList<RecordedSwipe>()
        val bridge = MultiTouchGestureBridge(service = fakeService(recorded), displayId = 0)

        assertTrue(String(bridge.dispatch("pinch", "{\"cx\":100,\"cy\":100,\"startRadius\":-10,\"endRadius\":50}"), StandardCharsets.UTF_8).contains("\"ok\":false"))
        assertTrue(String(bridge.dispatch("multi_touch", "[]"), StandardCharsets.UTF_8).contains("\"ok\":false"))
        assertTrue(String(bridge.dispatch("unknown"), StandardCharsets.UTF_8).contains("\"ok\":false"))
    }
}
