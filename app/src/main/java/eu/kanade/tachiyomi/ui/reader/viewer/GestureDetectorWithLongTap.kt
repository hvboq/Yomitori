package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * A custom gesture detector that also implements an on long tap confirmed, because the built-in
 * one conflicts with the quick scale feature.
 */
open class GestureDetectorWithLongTap(
    context: Context,
    listener: Listener,
) : GestureDetector(context, listener) {

    private val handler = Handler(Looper.getMainLooper())
    private val config = ViewConfiguration.get(context)
    private val slop = config.scaledTouchSlop
    private val doubleTapSlop = config.scaledDoubleTapSlop.toFloat()
    private val longTapTime = ViewConfiguration.getLongPressTimeout().toLong()
    private val doubleTapTime = ViewConfiguration.getDoubleTapTimeout().toLong()

    private var downX = 0f
    private var downY = 0f
    internal var lastTapUp: Long? = null
        private set
    private var lastDownEvent: MotionEvent? = null
    private var tapEligible = false

    /**
     * Runnable to execute when a long tap is confirmed.
     */
    private val longTapFn = Runnable {
        tapEligible = false
        listener.onLongTapConfirmed(lastDownEvent!!)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                tapEligible = true
                lastDownEvent?.recycle()
                lastDownEvent = MotionEvent.obtain(ev)

                val previousTapUp = lastTapUp
                val dx = ev.x - downX
                val dy = ev.y - downY
                downX = ev.x
                downY = ev.y
                // Reserve tap-then-hold near the first tap for quick scale.
                if (previousTapUp == null || ev.downTime - previousTapUp > doubleTapTime ||
                    dx * dx + dy * dy > doubleTapSlop * doubleTapSlop
                ) {
                    handler.postDelayed(longTapFn, longTapTime)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop) {
                    tapEligible = false
                    handler.removeCallbacks(longTapFn)
                }
            }
            MotionEvent.ACTION_UP -> {
                lastTapUp = if (tapEligible && ev.eventTime - ev.downTime < longTapTime) ev.eventTime else null
                tapEligible = false
                handler.removeCallbacks(longTapFn)
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                tapEligible = false
                lastTapUp = null
                handler.removeCallbacks(longTapFn)
            }
        }
        return super.onTouchEvent(ev)
    }

    /**
     * Cancels pending delayed tap and long-tap callbacks when the owning view detaches.
     */
    open fun cancel() {
        lastTapUp = null
        tapEligible = false
        handler.removeCallbacks(longTapFn)
        lastDownEvent?.recycle()
        lastDownEvent = null
        val now = SystemClock.uptimeMillis()
        val cancelEvent = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try {
            super.onTouchEvent(cancelEvent)
        } finally {
            cancelEvent.recycle()
        }
    }

    /**
     * Custom listener to also include a long tap confirmed
     */
    open class Listener : SimpleOnGestureListener() {
        /**
         * Notified when a long tap occurs with the initial on down [ev] that triggered it.
         */
        open fun onLongTapConfirmed(ev: MotionEvent) {
        }
    }
}
