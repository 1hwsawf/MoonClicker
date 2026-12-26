package com.xaxaxax.moonclicker.service

import android.view.MotionEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

class PointerState(
    val logicalId: Int,
    val physicalId: Int, // 0-9
    var x: Float,
    var y: Float,
    var downTime: Long = 0,
)

/**
 * 每個 display 各自一組 pointer：swipe 內插與 ACTION_(POINTER_)DOWN/MOVE/UP 的狀態機。
 * 腳本給的 pointer id 只在自己的 display 內有意義，所以 job 與狀態都以 (displayId, pointerId) 為 key。
 * 不碰 MotionEvent 實體，由 [send] 組事件，方便在 JVM 上測。
 */
class TouchPointers(
    private val scope: CoroutineScope,
    private val uptimeMillis: () -> Long,
    private val send: (action: Int, eventTime: Long, displayId: Int, pointers: List<PointerState>) -> Unit,
) {
    companion object {
        const val DELAY_MS = 16 // 60fps
        const val MAX_INTERPOLATE_STEPS = 10_000
    }

    private data class Key(val displayId: Int, val pointerId: Int)

    private val stateLock = Any()
    private val nextInternalPointerId = AtomicInteger(-100)
    private val swipeJobs = ConcurrentHashMap<Key, Job>()
    private val activePointersByDisplay = HashMap<Int, MutableList<PointerState>>()

    fun activePointerCount(displayId: Int): Int = synchronized(stateLock) {
        activePointersByDisplay[displayId]?.size ?: 0
    }

    fun swipe(
        pointerId: Int,
        displayId: Int,
        points: IntArray,
        duration: Long,
        keep: Boolean,
    ) {
        val pairCount = points.size / 2
        if (pairCount < 1) return

        val safeDuration = duration.coerceAtLeast(0L)
        val logId = if (pointerId == -1) nextInternalPointerId.getAndDecrement() else pointerId
        val key = Key(displayId, logId)

        swipeJobs[key]?.cancel()

        val job = scope.launch {
            try {
                val state = synchronized(stateLock) {
                    val pointers = activePointersByDisplay.getOrPut(displayId) { mutableListOf() }
                    var s = pointers.find { it.logicalId == logId }
                    val now = uptimeMillis()

                    if (s == null) {
                        val usedPhysIds = pointers.map { it.physicalId }.toSet()
                        val physId =
                            (0..9).firstOrNull { it !in usedPhysIds } ?: return@synchronized null

                        s = PointerState(
                            logId,
                            physId,
                            points[0].toFloat(),
                            points[1].toFloat(),
                            now,
                        )
                        pointers.add(s)

                        val actionIndex = pointers.indexOf(s)
                        val action = if (pointers.size == 1) MotionEvent.ACTION_DOWN
                        else MotionEvent.ACTION_POINTER_DOWN or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

                        try {
                            send(action, now, displayId, pointers.toList())
                        } catch (ce: CancellationException) {
                            pointers.remove(s)
                            if (pointers.isEmpty()) activePointersByDisplay.remove(displayId)
                            throw ce
                        } catch (t: Throwable) {
                            Timber.w(t, "TouchPointers: ACTION_DOWN send failed on display#%d", displayId)
                            pointers.remove(s)
                            if (pointers.isEmpty()) activePointersByDisplay.remove(displayId)
                            return@synchronized null
                        }
                    }
                    s
                } ?: return@launch

                if (pairCount >= 2 && safeDuration > 0L) {
                    interpolate(state, points, pairCount, safeDuration, displayId)
                } else {
                    val endX = points[(pairCount - 1) * 2].toFloat()
                    val endY = points[(pairCount - 1) * 2 + 1].toFloat()
                    synchronized(stateLock) {
                        val pointers = activePointersByDisplay[displayId] ?: return@synchronized
                        if (!pointers.contains(state)) return@synchronized
                        state.x = endX
                        state.y = endY
                        sendSafely(MotionEvent.ACTION_MOVE, uptimeMillis(), displayId, pointers.toList())
                    }
                }

                if (!keep) {
                    synchronized(stateLock) {
                        val pointers = activePointersByDisplay[displayId] ?: return@synchronized
                        if (!pointers.contains(state)) return@synchronized

                        val actionIndex = pointers.indexOf(state)
                        val action = if (pointers.size == 1) MotionEvent.ACTION_UP
                        else MotionEvent.ACTION_POINTER_UP or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

                        try {
                            sendSafely(action, uptimeMillis(), displayId, pointers.toList())
                        } finally {
                            pointers.remove(state)
                            if (pointers.isEmpty()) {
                                activePointersByDisplay.remove(displayId)
                            }
                        }
                    }
                }
            } finally {
                swipeJobs.remove(key, coroutineContext[Job])
            }
        }
        swipeJobs[key] = job
    }

    /**
     * 对称取消指定显示器上的全部在途滑动协程与活跃指针，必要时补发 `ACTION_CANCEL` 防止幽灵触点。
     */
    fun cancelDisplay(displayId: Int): Int {
        val jobsToCancel = swipeJobs.entries
            .filter { it.key.displayId == displayId }
            .mapNotNull { entry ->
                if (swipeJobs.remove(entry.key, entry.value)) entry.value else null
            }
        jobsToCancel.forEach { it.cancel() }

        return synchronized(stateLock) {
            val pointers = activePointersByDisplay.remove(displayId) ?: return@synchronized 0
            if (pointers.isEmpty()) return@synchronized 0
            val count = pointers.size
            sendSafely(MotionEvent.ACTION_CANCEL, uptimeMillis(), displayId, pointers.toList())
            count
        }
    }

    /**
     * 对称取消全部显示器上的在途滑动与活跃指针（服务退出时调用）。
     */
    fun cancelAll(): Int {
        val displayIds = synchronized(stateLock) {
            (activePointersByDisplay.keys + swipeJobs.keys.map { it.displayId }).toSet()
        }
        var total = 0
        for (displayId in displayIds) {
            total += cancelDisplay(displayId)
        }
        return total
    }

    private fun sendSafely(
        action: Int,
        eventTime: Long,
        displayId: Int,
        snapshot: List<PointerState>,
    ) {
        try {
            send(action, eventTime, displayId, snapshot)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "TouchPointers: send(action=%d) failed on display#%d", action, displayId)
        }
    }

    private suspend fun interpolate(
        state: PointerState,
        points: IntArray,
        numPoints: Int,
        duration: Long,
        displayId: Int,
    ) {
        val segLen = DoubleArray(numPoints - 1)
        var total = 0.0
        for (i in 0 until numPoints - 1) {
            val x1 = points[i * 2]
            val y1 = points[i * 2 + 1]
            val x2 = points[(i + 1) * 2]
            val y2 = points[(i + 1) * 2 + 1]
            val len = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble())
            segLen[i] = len
            total += len
        }

        val steps = (duration / DELAY_MS)
            .coerceIn(1L, MAX_INTERPOLATE_STEPS.toLong())
            .toInt()
        val endX = points[(numPoints - 1) * 2].toFloat()
        val endY = points[(numPoints - 1) * 2 + 1].toFloat()

        for (i in 1..steps) {
            val newX: Float
            val newY: Float
            if (i == steps || total <= 0.0) {
                newX = endX
                newY = endY
            } else {
                val t = i.toDouble() / steps
                var dist = t * total
                var segIdx = 0
                while (segIdx < segLen.size - 1 && dist > segLen[segIdx]) {
                    dist -= segLen[segIdx]
                    segIdx++
                }
                val xA = points[segIdx * 2]
                val yA = points[segIdx * 2 + 1]
                val xB = points[(segIdx + 1) * 2]
                val yB = points[(segIdx + 1) * 2 + 1]
                val u = if (segLen[segIdx] > 0.0) (dist / segLen[segIdx]).coerceIn(0.0, 1.0) else 1.0
                newX = (xA + (xB - xA) * u).toFloat()
                newY = (yA + (yB - yA) * u).toFloat()
            }

            synchronized(stateLock) {
                val pointers = activePointersByDisplay[displayId] ?: return
                if (!pointers.contains(state)) return
                state.x = newX
                state.y = newY
                sendSafely(MotionEvent.ACTION_MOVE, uptimeMillis(), displayId, pointers.toList())
            }
            delay(DELAY_MS.milliseconds)
        }
    }
}
