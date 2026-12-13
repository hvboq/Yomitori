package mihon.translation

import android.app.Instrumentation
import android.graphics.PointF
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import kotlinx.coroutines.delay

/** Synchronous [InputDevice.SOURCE_TOUCHSCREEN] multi-pointer helper with guaranteed cancel cleanup. */
internal class MultiTouchInjector(private val instrumentation: Instrumentation) : AutoCloseable {
    private val active = mutableListOf<Pair<Int, PointF>>()
    private var downTime = -1L
    private var lastEventTime = -1L

    var injectedEventCount = 0
        private set

    var terminatedCleanly = false
        private set

    fun send(action: Int, vararg pointers: Pair<Int, PointF>) {
        check(pointers.isNotEmpty())
        val masked = action and MotionEvent.ACTION_MASK
        if (masked == MotionEvent.ACTION_DOWN) {
            downTime = SystemClock.uptimeMillis()
            lastEventTime = downTime - 1L
            terminatedCleanly = false
        }
        val count = pointers.size
        val props = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = pointers[i].first
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            MotionEvent.PointerCoords().apply {
                x = pointers[i].second.x
                y = pointers[i].second.y
                pressure = 1f
                size = 1f
            }
        }
        val now = SystemClock.uptimeMillis()
        val eventTime = if (lastEventTime >= 0L && now <= lastEventTime) lastEventTime + 1L else now
        lastEventTime = eventTime
        val event = MotionEvent.obtain(
            downTime, eventTime, action, count, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        try {
            check(instrumentation.uiAutomation.injectInputEvent(event, true)) {
                "Touch injection rejected for action=$action pointers=$count"
            }
            injectedEventCount++
        } finally {
            event.recycle()
        }
        active.clear()
        when (masked) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> terminatedCleanly = true
            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = (action and MotionEvent.ACTION_POINTER_INDEX_MASK) shr
                    MotionEvent.ACTION_POINTER_INDEX_SHIFT
                pointers.forEachIndexed { index, pair -> if (index != upIndex) active += pair }
            }
            else -> active.addAll(pointers)
        }
    }

    suspend fun moveTwo(
        steps: Int,
        id0: Int,
        from0: PointF,
        to0: PointF,
        id1: Int,
        from1: PointF,
        to1: PointF,
    ) {
        for (step in 1..steps) {
            delay(16)
            val t = step.toFloat() / steps
            send(
                MotionEvent.ACTION_MOVE,
                id0 to PointF(from0.x + (to0.x - from0.x) * t, from0.y + (to0.y - from0.y) * t),
                id1 to PointF(from1.x + (to1.x - from1.x) * t, from1.y + (to1.y - from1.y) * t),
            )
        }
        delay(32)
        instrumentation.waitForIdleSync()
    }

    override fun close() {
        if (active.isNotEmpty()) {
            send(MotionEvent.ACTION_CANCEL, *active.toTypedArray())
        } else if (injectedEventCount > 0) {
            terminatedCleanly = true
        }
    }
}
