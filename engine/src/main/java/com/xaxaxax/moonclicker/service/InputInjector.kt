package com.xaxaxax.moonclicker.service

import android.hardware.input.InputManagerHidden
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.KeyEventHidden
import android.view.MotionEvent
import android.view.MotionEventHidden
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import dev.rikka.tools.refine.Refine
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

private fun MotionEvent.setDisplayId(displayId: Int): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        Refine.unsafeCast<MotionEventHidden>(this).setDisplayId(displayId)
        true
    } else {
        Timber.d("Cannot associate a display id to the input event")
        false
    }

private fun KeyEvent.setDisplayId(displayId: Int): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        Refine.unsafeCast<KeyEventHidden>(this).setDisplayId(displayId)
        true
    } else {
        Timber.d("Cannot associate a display id to the input event")
        false
    }

/** 觸控與按鍵注入。pointer 狀態機在 [TouchPointers]，這裡只負責組 MotionEvent 與送進系統。 */
internal class InputInjector(
    private val inputManager: InputManagerHidden,
    private val virtualDisplayLifecycle: VirtualDisplayLifecycle,
) {
    private val touchScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val touchPointers = TouchPointers(
        scope = touchScope,
        uptimeMillis = SystemClock::uptimeMillis,
        send = ::sendMultiTouchMotionEvent,
    )

    fun multiTouchSwipe(
        pointerId: Int,
        displayId: Int,
        points: IntArray,
        duration: Long,
        keep: Boolean,
    ) = touchPointers.swipe(pointerId, displayId, points, duration, keep)

    /** 對稱清理指定顯示器的在途觸控與喚醒節流快取（虛擬屏銷毀時呼叫）。 */
    fun onDisplayDestroyed(displayId: Int) {
        touchPointers.cancelDisplay(displayId)
        lastWakeByDisplayMs.remove(displayId)
    }

    /** 對稱釋放全部觸控狀態機與背景協程（服務銷毀時呼叫）。 */
    fun close() {
        touchPointers.cancelAll()
        lastWakeByDisplayMs.clear()
        touchScope.cancel()
    }

    private fun sendMultiTouchMotionEvent(
        action: Int,
        eventTime: Long,
        displayId: Int,
        pointers: List<PointerState>,
    ) {
        if (pointers.isEmpty()) return
        val pointerCount = pointers.size
        val properties = Array(pointerCount) { i ->
            MotionEvent.PointerProperties().apply {
                id = pointers[i].physicalId
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pointerCount) { i ->
            MotionEvent.PointerCoords().apply {
                x = pointers[i].x
                y = pointers[i].y
                pressure = 1.0f
                size = 1.0f
            }
        }

        val event = MotionEvent.obtain(
            pointers[0].downTime, eventTime, action, pointerCount,
            properties, coords, 0, 0, 1.0f, 1.0f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            injectMotionEvent(event, displayId)
        } finally {
            event.recycle()
        }
    }

    private val lastWakeByDisplayMs = ConcurrentHashMap<Int, Long>()

    /** 節流喚醒虛擬顯示器（每 3 秒最多一次），避免滑動/連點期間高頻 Binder 阻塞 InputDispatcher 導致導覽列按鍵遲鈍。 */
    private fun wakeDisplayThrottled(displayId: Int) {
        if (displayId <= 0) return
        val now = SystemClock.uptimeMillis()
        val prev = lastWakeByDisplayMs[displayId] ?: 0L
        if (now - prev >= WAKE_THROTTLE_MS) {
            lastWakeByDisplayMs[displayId] = now
            virtualDisplayLifecycle.wakeDisplayGroupIfOwned(displayId)
        }
    }

    fun injectMotionEvent(event: MotionEvent, displayId: Int): Boolean {
        return try {
            if (displayId != 0 && !event.setDisplayId(displayId))
                return false
            wakeDisplayThrottled(displayId)
            inputManager.injectInputEvent(event, 0)
        } catch (t: Throwable) {
            Timber.d(t, "Failed to inject $event on display#$displayId.")
            false
        }
    }

    /**
     * @return 系統拒絕注入時為 false。
     * @throws UnsupportedOperationException API 28 以下無法把按鍵送到主螢幕以外的顯示器。
     * @throws IllegalStateException 注入本身失敗（hidden API、權限），見 [toBinderException]。
     */
    fun injectKeyEvent(event: KeyEvent, displayId: Int): Boolean {
        val targetEvent = if (event.source == InputDevice.SOURCE_UNKNOWN) {
            KeyEvent(
                event.downTime,
                event.eventTime,
                event.action,
                event.keyCode,
                event.repeatCount,
                event.metaState,
                event.deviceId,
                event.scanCode,
                event.flags,
                InputDevice.SOURCE_KEYBOARD,
            )
        } else {
            event
        }
        if (displayId != 0 && !targetEvent.setDisplayId(displayId)) {
            throw UnsupportedOperationException("this device can't send key events to display#$displayId")
        }
        return try {
            wakeDisplayThrottled(displayId)
            inputManager.injectInputEvent(targetEvent, 0)
        } catch (t: Throwable) {
            Timber.w(t, "Failed to inject $targetEvent on display#$displayId.")
            throw t.toBinderException("injectKeyEvent")
        }
    }

    companion object {
        private const val WAKE_THROTTLE_MS = 3_000L
    }
}
