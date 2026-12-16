package dev.kitty.app.features.items.system.predictive_back

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import dev.ujhhgtg.reflekt.reflekt
import java.lang.ref.WeakReference

/**
 * Drives WeChat's own chat swipe-back engine (`SwipeBackLayout` + its ViewDragHelper) with a
 * synthetic touch stream, so the predictive back gesture gets WeChat's slide, shadow, home parallax
 * and native release path instead of a reimplementation.
 *
 * Events use the layout's touch dispatcher in its local coordinates. Collect pages use its direct
 * helper dispatcher because their gesture switch is disabled. The engine captures a DOWN inside
 * its 20 dp left edge followed by a MOVE past touch slop.
 */
class ChatSwipeDriver
private constructor(
    private val layout: ViewGroup,
    content: View,
    private val useDirectTouchHandler: Boolean,
) {
    private var content = content
    private var originLeft = content.left
    private val processTouchEvent =
        if (useDirectTouchHandler)
            layout.reflekt().firstMethodOrNull {
                name = "b"
                parameters(MotionEvent::class)
                returnType = Boolean::class.javaPrimitiveType
            }
        else null
    private val downTime = SystemClock.uptimeMillis()
    private val y = layout.height / 2f
    private val stepPx = RELEASE_STEP_DP * layout.resources.displayMetrics.density
    private var captureX = 0f
    private var lastX = 0f
    private var lastTime = downTime

    /** Whether the layout can still receive the stream. */
    val isAttached: Boolean
        get() = layout.isAttachedToWindow

    /**
     * Finishes a throwaway probe through ViewDragHelper's release path without starting a settle.
     * The host's ACTION_CANCEL path also calls onViewReleased and can start a visible settling
     * animation, so first drag the capture probe back to its origin, then release at zero velocity.
     */
    fun finishProbe() {
        moveToProgress(0f)
        // Drop the capture/reverse MOVE samples so ACTION_UP has no fling velocity. The captured
        // view is already at its origin, making the host's release target identical to its position.
        dispatch(MotionEvent.ACTION_MOVE, lastX, lastTime + STOPPED_GAP_MS + 1)
        end(MotionEvent.ACTION_UP)
    }

    /** Slides the chat to [progress] of its width, capped below the engine's 0.99 pop-out. */
    fun moveToProgress(progress: Float) {
        val offset = (progress * content.width).coerceIn(0f, content.width * MAX_OFFSET_FRACTION)
        val x = captureX + offset
        if (x == lastX) return
        dispatch(MotionEvent.ACTION_MOVE, x, maxOf(SystemClock.uptimeMillis(), lastTime + 1))
    }

    /** Releases with a rightward fling: the engine settles off-screen and pops the chat. */
    fun commit() = release(stepPx)

    /**
     * Releases back to the start. After the platform springs progress to 0 the chat is already
     * there and a plain UP settles it; a cancel that skipped the spring gets a leftward fling
     * first.
     */
    fun cancel() {
        if (content.left > originLeft) release(-stepPx) else end(MotionEvent.ACTION_UP)
    }

    private fun start(): Boolean {
        if (useDirectTouchHandler && processTouchEvent == null) {
            lastCaptureAttempt = "directTouchMethodMissing"
            return false
        }
        val helper = readField(layout, "m")
        val initialHelperState = readField(helper, "a") as? Int
        if (useDirectTouchHandler && initialHelperState != 0) {
            lastCaptureAttempt = "helperNotIdle,state=$initialHelperState"
            return false
        }
        val slop = ViewConfiguration.get(layout.context).scaledTouchSlop.toFloat()
        originLeft = content.left
        // Claim the engine before the first synthetic event: on 15+ the system's own CANCEL arrives
        // right after onBackStarted, and while nothing is claimed it reaches the engine and resets
        // the drag the stream is building — which is why a rejected first attempt kept failing.
        session = WeakReference(layout)
        val downHandled = dispatch(MotionEvent.ACTION_DOWN, 0f, downTime)
        val thresholdHandled = dispatch(MotionEvent.ACTION_MOVE, slop + 1, downTime + 1)
        // The first MOVE claims a child and the next sample confirms the active drag.
        val probeHandled = dispatch(MotionEvent.ACTION_MOVE, slop + 2, downTime + 2)
        val swipeGestureEnabled = readField(layout, "h") as? Boolean
        val probeLeft = content.left
        val movedBy = probeLeft - originLeft
        val helperState = readField(helper, "a") as? Int
        val captured = helperState == 1 || movedBy > 0
        captureX = lastX - movedBy
        lastCaptureAttempt =
            "captured=$captured,originLeft=$originLeft,probeLeft=$probeLeft,movedBy=$movedBy," +
                "helperState=$helperState,gestureEnabled=$swipeGestureEnabled," +
                "dispatch=${if (useDirectTouchHandler) "directHelper" else "layout"}," +
                "handled=$downHandled/$thresholdHandled/$probeHandled"
        if (!captured) {
            end(MotionEvent.ACTION_CANCEL)
            session = null
            return false
        }
        return true
    }

    private fun release(step: Float) {
        // A gap longer than VelocityTracker's ASSUME_POINTER_STOPPED_TIME (40 ms) drops the earlier
        // samples, so the release velocity (clamped by the engine to 100..300 dp/s) comes only from
        // these steps.
        var time = lastTime + STOPPED_GAP_MS
        repeat(RELEASE_SAMPLES) {
            dispatch(MotionEvent.ACTION_MOVE, lastX + step, time)
            time += SAMPLE_INTERVAL_MS
        }
        end(MotionEvent.ACTION_UP)
    }

    private fun end(action: Int) {
        dispatch(action, lastX, lastTime + 1)
        if (session?.get() === layout) session = null
    }

    private fun dispatch(action: Int, x: Float, time: Long): Boolean {
        val event = MotionEvent.obtain(downTime, time, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        injecting = true
        val handled =
            try {
                if (useDirectTouchHandler) {
                    processTouchEvent?.invoke(event) as? Boolean ?: false
                } else {
                    layout.dispatchTouchEvent(event)
                }
            } finally {
                injecting = false
                event.recycle()
            }
        lastX = x
        lastTime = time
        return handled
    }

    private fun readField(instance: Any?, name: String): Any? {
        val target = instance ?: return null
        return target.reflekt().firstFieldOrNull {
            this.name = name
            superclass()
        }?.get()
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

        /** Details captured before a rejected probe is cancelled. */
        var lastCaptureAttempt = "not-started"
            private set

        /** When the user last touched the page for real, so priming can keep out of their way. */
        var lastRealTouchAt = 0L
            private set

        fun noteRealTouch() {
            lastRealTouchAt = SystemClock.uptimeMillis()
        }

        private var session: WeakReference<ViewGroup>? = null

        /** Whether [layout] is being driven, so real touches must not reach its engine. */
        fun isDriving(layout: View): Boolean = session?.get() === layout

        /**
         * Captures [content] in [layout]'s engine, or returns null when the engine did not drag.
         */
        fun start(layout: ViewGroup, content: View): ChatSwipeDriver? =
            start(layout, content, useDirectTouchHandler = false)

        fun startCollect(layout: ViewGroup, content: View): ChatSwipeDriver? =
            start(layout, content, useDirectTouchHandler = true)

        private fun start(
            layout: ViewGroup,
            content: View,
            useDirectTouchHandler: Boolean,
        ): ChatSwipeDriver? {
            lastCaptureAttempt = "starting"
            val driver = ChatSwipeDriver(layout, content, useDirectTouchHandler)
            return driver.takeIf { it.start() }
        }
    }
}
