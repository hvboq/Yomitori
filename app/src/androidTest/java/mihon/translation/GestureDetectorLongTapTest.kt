package mihon.translation

import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.ui.reader.viewer.GestureDetectorWithLongTap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class GestureDetectorLongTapTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val confirmed = Semaphore(0)
    private val timeout = ViewConfiguration.getLongPressTimeout().toLong()
    private lateinit var detector: GestureDetectorWithLongTap
    private var downTime = 0L

    @Before
    fun setUp() {
        assertEquals("app.yomitori.yakuyomi.audit", instrumentation.targetContext.packageName)
        instrumentation.runOnMainSync {
            detector = GestureDetectorWithLongTap(
                instrumentation.targetContext,
                object : GestureDetectorWithLongTap.Listener() {
                    override fun onLongTapConfirmed(ev: MotionEvent) = confirmed.release()
                },
            )
        }
    }

    @After
    fun tearDown() {
        if (::detector.isInitialized) instrumentation.runOnMainSync { detector.cancel() }
    }

    @Test
    fun scrollReleaseDoesNotSuppressNextLongPress() {
        instrumentation.runOnMainSync {
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_MOVE, x = 500f)
            touch(MotionEvent.ACTION_UP, x = 500f)
            touch(MotionEvent.ACTION_DOWN)
        }
        awaitLongPress()
    }

    @Test
    fun tappingElsewhereDoesNotSuppressLongPress() {
        val config = ViewConfiguration.get(instrumentation.targetContext)
        instrumentation.runOnMainSync {
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_UP)
            touch(MotionEvent.ACTION_DOWN, x = 100f + config.scaledDoubleTapSlop + 1)
        }
        awaitLongPress()
    }

    @Test
    fun pinchReleaseDoesNotSuppressNextLongPress() {
        instrumentation.runOnMainSync {
            touch(MotionEvent.ACTION_DOWN)
            addAndLiftSecondFinger()
            touch(MotionEvent.ACTION_UP)
            touch(MotionEvent.ACTION_DOWN)
        }
        awaitLongPress()
    }

    @Test
    fun secondPointerAfterLongPressDoesNotSuppressNextLongPress() {
        instrumentation.runOnMainSync { touch(MotionEvent.ACTION_DOWN) }
        awaitLongPress()
        instrumentation.runOnMainSync {
            addAndLiftSecondFinger()
            touch(MotionEvent.ACTION_UP)
            touch(MotionEvent.ACTION_DOWN)
        }
        awaitLongPress()
    }

    @Test
    fun tapThenHoldSuppressesLongPressAndReleaseAllowsNextHold() {
        instrumentation.runOnMainSync {
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_UP)
            touch(MotionEvent.ACTION_DOWN)
        }
        assertFalse("Tap then hold must allow quick scale", confirmed.tryAcquire(timeout + 500, TimeUnit.MILLISECONDS))
        instrumentation.runOnMainSync {
            touch(MotionEvent.ACTION_UP)
            touch(MotionEvent.ACTION_DOWN)
        }
        awaitLongPress()
    }

    private fun awaitLongPress() {
        assertTrue("Expected long press after gesture", confirmed.tryAcquire(timeout + 2000, TimeUnit.MILLISECONDS))
    }

    private fun addAndLiftSecondFinger() {
        val secondPointer = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        touch(MotionEvent.ACTION_POINTER_DOWN or secondPointer, pointers = 2)
        touch(MotionEvent.ACTION_POINTER_UP or secondPointer, pointers = 2)
    }

    private fun touch(action: Int, pointers: Int = 1, x: Float = 100f) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        val properties = Array(pointers) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(pointers) { i ->
            MotionEvent.PointerCoords().apply {
                this.x = x + i * 50f
                y = 100f
                pressure = 1f
                size = 1f
            }
        }
        val event = MotionEvent.obtain(downTime, now, action, pointers, properties, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        try {
            detector.onTouchEvent(event)
        } finally {
            event.recycle()
        }
    }
}
