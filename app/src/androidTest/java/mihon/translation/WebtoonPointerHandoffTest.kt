package mihon.translation

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonFrame
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonRecyclerView
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Screen-free dispatch through the real Frame/ViewGroup coordinate transforms and recycler detector.
 * The handoff controls start already zoomed. The focal-point test scales through the frame's detector.
 */
@RunWith(AndroidJUnit4::class)
class WebtoonPointerHandoffTest {

    @Test
    fun pinchedPagePointFollowsStationaryAndMovingFocus() = fixture(initialScale = 1f) {
        val x = 390f
        val y = 960f
        val page = checkNotNull(recycler.findChildViewUnder(x, y))
        val localY = y - page.top
        fun checkPoint(expectedX: Float, expectedY: Float) {
            assertTrue("The original page must still be displayed", page.parent === recycler)
            val point = floatArrayOf(x, page.top + localY)
            recycler.matrix.mapPoints(point)
            assertEquals("Horizontal pinch focus", expectedX, point[0], 2f)
            assertEquals("Vertical pinch focus", expectedY, point[1], 2f)
        }
        fun fingers(cx: Float, cy: Float, radius: Float) =
            listOf(Finger(11, cx, cy - radius), Finger(19, cx, cy + radius))

        val startRadius = max(85, minimumScalingSpan() / 2 + 40)
        val endRadius = min(860, startRadius * 2)
        val step = max(10, (endRadius - startRadius) / 15)
        val start = fingers(x, y, startRadius.toFloat())
        dispatch(MotionEvent.ACTION_DOWN, start.take(1))
        dispatch(MotionEvent.ACTION_POINTER_DOWN, start, actionIndex = 1)
        for (radius in (startRadius + step)..endRadius step step) {
            dispatch(MotionEvent.ACTION_MOVE, fingers(x, y, radius.toFloat()))
        }
        dispatch(MotionEvent.ACTION_MOVE, fingers(x, y, endRadius.toFloat()))
        assertTrue("The two fingers must enlarge the page", recycler.scaleX > 1.3f)
        checkPoint(x, y)

        for (moveStep in 1..6) {
            dispatch(MotionEvent.ACTION_MOVE, fingers(x + 6f * moveStep, y + 10f * moveStep, endRadius.toFloat()))
        }
        checkPoint(x + 36f, y + 60f)
    }

    @Test
    fun pinchRespectsZoomLimitsAndKeepsZoomedOutPagesCentered() {
        for (disableZoomOut in listOf(false, true)) {
            fixture(initialScale = 1f) {
                frame.zoomOutDisabled = disableZoomOut
                val minSpan = minimumScalingSpan()
                val minRadius = max(60, (minSpan + 1) / 2 + 20)
                val startRadius = min(940, minRadius * 2 + 120)
                fun fingers(radius: Int) = listOf(Finger(11, 540f, 1000f - radius), Finger(19, 540f, 1000f + radius))
                dispatch(MotionEvent.ACTION_DOWN, fingers(startRadius).take(1))
                dispatch(MotionEvent.ACTION_POINTER_DOWN, fingers(startRadius), actionIndex = 1)
                for (radius in (startRadius - 15) downTo minRadius step 15) {
                    dispatch(MotionEvent.ACTION_MOVE, fingers(radius))
                    measureAndLayout()
                }
                dispatch(MotionEvent.ACTION_MOVE, fingers(minRadius))
                measureAndLayout()
                val floor = if (disableZoomOut) 1f else 0.5f
                assertEquals("Zoom-out preference sets the scale floor", floor, recycler.scaleX, EPSILON)
                assertEquals((recycler.originalHeight / floor).toInt(), recycler.height)
                assertPosition("Zoomed-out pages are centered", 0f, (recycler.originalHeight - recycler.height) / 2f)
                dispatch(MotionEvent.ACTION_POINTER_UP, fingers(minRadius), actionIndex = 1)
                dispatch(MotionEvent.ACTION_UP, fingers(minRadius).take(1))
                repeat(2) {
                    val zoomEnd = min(920, max(480, minRadius * 4))
                    dispatch(MotionEvent.ACTION_DOWN, fingers(minRadius).take(1), newGesture = true)
                    dispatch(MotionEvent.ACTION_POINTER_DOWN, fingers(minRadius), actionIndex = 1)
                    for (radius in (minRadius + 20)..zoomEnd step 20) {
                        dispatch(MotionEvent.ACTION_MOVE, fingers(radius))
                        measureAndLayout()
                    }
                    dispatch(MotionEvent.ACTION_MOVE, fingers(zoomEnd))
                    measureAndLayout()
                    dispatch(MotionEvent.ACTION_POINTER_UP, fingers(zoomEnd), actionIndex = 1)
                    dispatch(MotionEvent.ACTION_UP, fingers(zoomEnd).take(1))
                }
                assertEquals("Pinch must stop at maximum zoom", 3f, recycler.scaleX, EPSILON)
                assertEquals(recycler.originalHeight, recycler.height)
            }
        }
    }

    @Test
    fun resizedViewportKeepsHalfScalePagesFillingTheFrame() = fixture(initialScale = 0.5f) {
        for (height in listOf(1427, 0, 2211, 2000)) {
            measureAndLayout(height = height)
            val edges = floatArrayOf(0f, 0f, 0f, recycler.height.toFloat())
            recycler.matrix.mapPoints(edges)
            assertEquals("Unscaled height must follow the frame", frame.height, recycler.originalHeight)
            assertEquals(frame.height * 2, recycler.measuredHeight)
            assertEquals(recycler.measuredHeight, recycler.height)
            assertEquals(0.5f, recycler.scaleY, EPSILON)
            assertEquals(0f, edges[1], 1f)
            assertEquals(height.toFloat(), edges[3], 1f)
        }
    }

    @Test
    fun narrowerViewportClampsExistingZoomPan() = fixture(initialScale = 2f) {
        val finger = Finger(11, 250f, 1000f)
        dispatch(MotionEvent.ACTION_DOWN, listOf(finger))
        dispatch(MotionEvent.ACTION_MOVE, listOf(finger.copy(x = 950f)))
        val before = recycler.translationX
        assertTrue("Pan must exceed the future horizontal limit", before > 150f)
        measureAndLayout(width = 300, height = 1500)
        assertEquals("Zoomed page must cover the narrow frame", 150f, recycler.translationX, EPSILON)
        assertEquals(frame.height, recycler.height)
        assertEquals(2f, recycler.scaleX, EPSILON)
        measureAndLayout()
        assertEquals("A later expansion preserves an in-bounds pan", 150f, recycler.translationX, EPSILON)
    }

    @Test
    fun disablingZoomOutRestoresTheViewportThroughoutTheReset() {
        data class Geometry(val scale: Float, val height: Int, val top: Float, val bottom: Float)
        val view = onMain { newFixture(0.5f) }
        try {
            val viewportHeight = onMain { view.recycler.originalHeight }
            fun sample() = onMain {
                view.measureAndLayout()
                val recycler = view.recycler
                val edges = floatArrayOf(0f, 0f, 0f, recycler.height.toFloat())
                recycler.matrix.mapPoints(edges)
                Geometry(recycler.scaleX, recycler.height, edges[1], edges[3])
            }
            val before = sample()
            assertEquals(viewportHeight * 2, before.height)
            onMain { view.frame.zoomOutDisabled = true }
            val deadline = SystemClock.uptimeMillis() + 3_000
            val samples = mutableListOf(sample())
            while (samples.last().scale < 1f && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(8)
                samples += sample()
            }
            val final = samples.last()
            val midFrames = samples.count { it.scale > 0.5f && it.scale < 1f }
            val edgeError = samples.maxOf { maxOf(abs(it.top), abs(it.bottom - viewportHeight)) }
            emitOnlineReaderFlow(
                "webtoonZoomResetFrames",
                JSONObject().put("viewportHeight", viewportHeight).put("initialScale", before.scale)
                    .put("initialHeight", before.height).put("finalScale", final.scale)
                    .put("finalHeight", final.height).put("maxEdgeErrorPx", edgeError)
                    .put("intermediateSamples", midFrames),
            )
            assertEquals(1f, final.scale, EPSILON)
            assertEquals("The unscaled recycler must fit the original viewport", viewportHeight, final.height)
            assertTrue("A reset moved a visible edge by ${edgeError}px", edgeError <= 2f)
            if (InstrumentationRegistry.getArguments().getString("requireAnimatedZoomSamples") == "true") {
                assertTrue("Timed run must observe the animation between its endpoints", midFrames > 0)
            }
        } finally {
            onMain { view.close() }
        }
    }

    @Test
    fun liftingTrackedPointerKeepsRemainingFingerZoomPanResponsive() = fixture {
        val first = Finger(11, 300f, 1000f)
        val tracked = Finger(19, 700f, 1000f)
        dispatch(MotionEvent.ACTION_DOWN, listOf(first))
        dispatch(MotionEvent.ACTION_POINTER_DOWN, listOf(first, tracked), actionIndex = 1)

        val beforeLiftX = recycler.translationX
        val beforeLiftY = recycler.translationY
        dispatch(MotionEvent.ACTION_POINTER_UP, listOf(first, tracked), actionIndex = 1)
        assertPosition("Pointer handoff itself must not move the image", beforeLiftX, beforeLiftY)

        dispatch(MotionEvent.ACTION_MOVE, listOf(first))
        assertPosition("A stationary remaining pointer must not jump", beforeLiftX, beforeLiftY)

        dispatch(MotionEvent.ACTION_MOVE, listOf(first.copy(x = 480f)))
        assertTrue(
            "The remaining pointer must continue actual zoom pan without a fresh DOWN",
            recycler.translationX > beforeLiftX + 1f,
        )
        assertEquals("Handoff must preserve zoom", 2f, recycler.scaleX, EPSILON)
    }

    @Test
    fun liftingUntrackedPointerKeepsTrackedFingerZoomPanResponsive() = fixture {
        val first = Finger(11, 300f, 1000f)
        val tracked = Finger(19, 700f, 1000f)
        dispatch(MotionEvent.ACTION_DOWN, listOf(first))
        dispatch(MotionEvent.ACTION_POINTER_DOWN, listOf(first, tracked), actionIndex = 1)

        val beforeLiftX = recycler.translationX
        val beforeLiftY = recycler.translationY
        dispatch(MotionEvent.ACTION_POINTER_UP, listOf(first, tracked), actionIndex = 0)
        assertPosition("Lifting an untracked pointer must not move the image", beforeLiftX, beforeLiftY)

        dispatch(MotionEvent.ACTION_MOVE, listOf(tracked))
        assertPosition("The stationary tracked pointer must not jump", beforeLiftX, beforeLiftY)

        dispatch(MotionEvent.ACTION_MOVE, listOf(tracked.copy(x = 880f)))
        assertTrue(
            "The original tracked pointer must continue actual zoom pan",
            recycler.translationX > beforeLiftX + 1f,
        )
        assertEquals("Pointer removal must preserve zoom", 2f, recycler.scaleX, EPSILON)
    }

    @Test
    fun cancelThenFreshDownAllowsZoomPanAgain() = fixture {
        val first = Finger(11, 300f, 1000f)
        val tracked = Finger(19, 700f, 1000f)
        dispatch(MotionEvent.ACTION_DOWN, listOf(first))
        dispatch(MotionEvent.ACTION_POINTER_DOWN, listOf(first, tracked), actionIndex = 1)
        dispatch(MotionEvent.ACTION_CANCEL, listOf(first, tracked))

        val beforeFreshX = recycler.translationX
        val fresh = Finger(23, 350f, 1000f)
        dispatch(MotionEvent.ACTION_DOWN, listOf(fresh), newGesture = true)
        dispatch(MotionEvent.ACTION_MOVE, listOf(fresh.copy(x = 530f)))
        assertTrue(
            "A new gesture after CANCEL must pan the zoomed recycler",
            recycler.translationX > beforeFreshX + 1f,
        )
        assertEquals("Cancellation must preserve prepared zoom", 2f, recycler.scaleX, EPSILON)
    }

    private fun fixture(initialScale: Float = 2f, block: PointerFixture.() -> Unit) =
        onMain { newFixture(initialScale).use(block) }

    private fun newFixture(initialScale: Float): PointerFixture {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Pointer audit must target the isolated app", "app.yomitori.yakuyomi.audit", context.packageName)
        return PointerFixture(context, initialScale)
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private data class Finger(val id: Int, val x: Float, val y: Float)

    private class PointerFixture(context: Context, initialScale: Float) : AutoCloseable {
        val frame = WebtoonFrame(context)
        val recycler = WebtoonRecyclerView(context)
        private var downTime = SystemClock.uptimeMillis()
        private var eventTime = downTime
        private var activePointers = emptyList<Finger>()

        init {
            recycler.layoutManager = LinearLayoutManager(context)
            recycler.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val view = View(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 600)
                    }
                    return object : RecyclerView.ViewHolder(view) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit

                override fun getItemCount() = 20
            }
            frame.addView(
                recycler,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            // Avoid double-tap/quick-scale animations; this fixture checks pointer ownership while zoomed.
            frame.doubleTapZoom = false
            measureAndLayout()
            assertTrue("Neutral adapter must have real laid-out children", recycler.childCount > 0)
            recycler.onScale(initialScale)
            measureAndLayout()
            assertEquals("Prepare actual recycler zoom", initialScale, recycler.scaleX, EPSILON)
        }

        fun dispatch(
            action: Int,
            fingers: List<Finger>,
            actionIndex: Int = 0,
            newGesture: Boolean = false,
        ) {
            eventTime += 16
            if (newGesture) downTime = eventTime
            val properties = fingers.map { finger ->
                MotionEvent.PointerProperties().apply {
                    id = finger.id
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            }.toTypedArray()
            val coordinates = fingers.map { finger ->
                MotionEvent.PointerCoords().apply {
                    x = finger.x
                    y = finger.y
                    pressure = 1f
                    size = 1f
                }
            }.toTypedArray()
            val event = MotionEvent.obtain(
                downTime,
                eventTime,
                action or (actionIndex shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                fingers.size,
                properties,
                coordinates,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
            try {
                assertTrue("The real frame must dispatch the gesture", frame.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
            activePointers = when (action) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> emptyList()
                MotionEvent.ACTION_POINTER_UP -> fingers.filterIndexed { index, _ -> index != actionIndex }
                else -> fingers
            }
        }

        fun minimumScalingSpan(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ViewConfiguration.get(recycler.context).scaledMinimumScalingSpan
        } else {
            0
        }

        fun assertPosition(message: String, x: Float, y: Float) {
            assertEquals("$message (x)", x, recycler.translationX, EPSILON)
            assertEquals("$message (y)", y, recycler.translationY, EPSILON)
        }

        override fun close() {
            try {
                // Both frame detectors and the custom recycler detector receive cancellation.
                if (activePointers.isNotEmpty()) dispatch(MotionEvent.ACTION_CANCEL, activePointers)
            } finally {
                recycler.stopScroll()
                recycler.adapter = null
                recycler.layoutManager = null
                frame.removeAllViews()
            }
        }

        fun measureAndLayout(width: Int = 1080, height: Int = 2000) {
            frame.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
            )
            frame.layout(0, 0, width, height)
        }
    }

    private companion object {
        const val EPSILON = 0.01f
    }
}
