package dev.kitty.app.features.items.system.predictive_back

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.tencent.mm.ui.widget.SwipeBackLayout
import java.lang.ref.WeakReference

/**
 * Drives WeChat's own chat swipe-back engine (`SwipeBackLayout` + its ViewDragHelper) with a
 * synthetic touch stream, so the predictive back gesture gets WeChat's slide, shadow, home parallax
 * and native release path instead of a reimplementation.
 *
 * Events go straight to the layout's `dispatchTouchEvent` in its local coordinates. The engine only
 * captures a DOWN inside its 20 dp left edge that is followed by a MOVE past touch slop; once it
 * has captured, children see just that DOWN and an immediate CANCEL.
 */
class ChatSwipeDriver
private constructor(
    private val layout: SwipeBackLayout,
    private val content: View,
) {
    private val downTime = SystemClock.uptimeMillis()
    private val y = layout.height / 2f
    private val stepPx = RELEASE_STEP_DP * layout.resources.displayMetrics.density
    private var captureX = 0f
    private var lastX = 0f
    private var lastTime = downTime
    private var ended = false

    /** Whether the layout can still receive the stream. */
    val isAttached: Boolean
        get() = layout.isAttachedToWindow && content.isAttachedToWindow

    /** Slides the chat to [progress] of its width, capped below the engine's 0.99 pop-out. */
    fun moveToProgress(progress: Float) {
        if (ended) return
        val offset = (progress * content.width).coerceIn(0f, content.width * MAX_OFFSET_FRACTION)
        val x = captureX + offset
        if (x == lastX) return
        dispatch(MotionEvent.ACTION_MOVE, x, maxOf(SystemClock.uptimeMillis(), lastTime + 1))
    }

    /** Releases with a rightward fling: the engine settles off-screen and pops the chat. */
    fun commit() {
        if (!ended) release(stepPx)
    }

    /** Releases back to the start when the platform cancels the gesture. */
    fun cancel() {
        if (ended) return
        release(-stepPx)
    }

    /**
     * Ends an interrupted stream before the activity is covered or destroyed. Rewind before CANCEL:
     * the host's release callback can otherwise interpret a displaced view as a completed swipe.
     * Session ownership is cleared even if the host throws while handling the terminal event.
     */
    fun abort() {
        if (ended) return
        try {
            if (isAttached) moveToProgress(0f)
        } finally {
            end(MotionEvent.ACTION_CANCEL)
        }
    }

    private fun start(): Boolean {
        val slop = ViewConfiguration.get(layout.context).scaledTouchSlop.toFloat()
        captureX = slop + 1
        dispatch(MotionEvent.ACTION_DOWN, 0f, downTime)
        dispatch(MotionEvent.ACTION_MOVE, captureX, downTime + 1)
        // The capture MOVE only claims the content; the next pixel proves the engine is dragging.
        dispatch(MotionEvent.ACTION_MOVE, captureX + 1, downTime + 2)
        return content.left == 1
    }

    private fun release(step: Float) {
        // A gap longer than VelocityTracker's ASSUME_POINTER_STOPPED_TIME (40 ms) drops the earlier
        // samples, so the release velocity (clamped by the engine to 100..300 dp/s) comes only from
        // these steps.
        var time = lastTime + STOPPED_GAP_MS
        repeat(RELEASE_SAMPLES) {
            if (ended) return
            dispatch(MotionEvent.ACTION_MOVE, lastX + step, time)
            time += SAMPLE_INTERVAL_MS
        }
        end(MotionEvent.ACTION_UP)
    }

    private fun end(action: Int) {
        if (ended) return
        ended = true
        try {
            if (layout.isAttachedToWindow) dispatch(action, lastX, lastTime + 1)
        } finally {
            if (session?.get() === this) session = null
        }
    }

    private fun dispatch(action: Int, x: Float, time: Long) {
        val event = MotionEvent.obtain(downTime, time, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        val wasInjecting = injecting
        injecting = true
        try {
            layout.dispatchTouchEvent(event)
        } finally {
            injecting = wasInjecting
            event.recycle()
        }
        lastX = x
        lastTime = time
    }

    companion object {
        private const val MAX_OFFSET_FRACTION = 0.9f
        private const val RELEASE_STEP_DP = 4f
        private const val RELEASE_SAMPLES = 4
        private const val SAMPLE_INTERVAL_MS = 8L
        private const val STOPPED_GAP_MS = 41L

        /** True while one of our synthetic events is being dispatched. */
        var injecting = false
            private set

        private var session: WeakReference<ChatSwipeDriver>? = null

        /** Whether [layout] is being driven, so real touches must not reach its engine. */
        fun isDriving(layout: View): Boolean = session?.get()?.layout === layout

        /** Captures one engine exclusively; a rejected or failed capture always ends its stream. */
        fun start(layout: SwipeBackLayout, content: View): ChatSwipeDriver? {
            if (session?.get() != null) return null
            if (!layout.isAttachedToWindow || !content.isAttachedToWindow) return null
            if (layout.width <= 0 || layout.height <= 0 || content.width <= 0 || content.left != 0)
                return null
            val driver = ChatSwipeDriver(layout, content)
            // Own the stream before dispatching DOWN, including synchronous host callbacks.
            session = WeakReference(driver)
            try {
                layout.setOnceDisEnableGesture(false)
                if (driver.start()) return driver
            } catch (error: Throwable) {
                runCatching { driver.abort() }.onFailure { error.addSuppressed(it) }
                throw error
            }
            driver.abort()
            return null
        }
    }
}
