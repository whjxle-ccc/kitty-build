package dev.kitty.app.features.items.system.predictive_back

import android.app.Activity
import android.os.Build
import android.view.ViewTreeObserver
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.annotation.RequiresApi
import dev.ujhhgtg.reflekt.reflekt
import dev.kitty.app.utils.WeLogger

/**
 * Predictive back for one opted-in WeChat activity.
 *
 * - While [host] is idle (a legacy BACK would leave the activity), Activity's own system callback
 *   stays on top so the platform plays its back-to-home / cross-activity animation; its body is
 *   replaced by [IdleBridge], which runs WeChat's legacy back chain.
 * - Whenever something would consume BACK first, [callback] is registered above it. It drives
 *   WeChat's chat swipe for a plain in-window chat and otherwise replays the legacy chain on
 *   release.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class PredictiveBackController
private constructor(
    private val activity: Activity,
    private val host: BackHost,
    private val originalDefaultCallback: OnBackInvokedCallback,
) {
    private val window = activity.window
    private val decor = window.decorView
    private val dispatcher = activity.onBackInvokedDispatcher
    private val defaultCallbackField =
        activity.reflekt().firstField {
            name = "mDefaultBackCallback"
            superclass()
        }
    private val idleBridge = IdleBridge()

    private var attached = false
    private var paused = true
    private var callbackRegistered = false
    private var gestureActive = false
    private val syncRunnable = Runnable { syncRegistration() }
    private var driver: ChatSwipeDriver? = null
    private var replayingBack = false
    private var leftDuringReplay = false
    private var stateReadFailed = false

    /** The system already owns the exit. A second WeChat transition can expose the task backdrop. */
    fun ownsCloseAnimation(): Boolean =
        attached && !paused && (replayingBack || leftDuringReplay) && activity.isFinishing &&
            !activity.isTaskRoot

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        syncRegistration()
        true
    }

    private val callback =
        object : OnBackAnimationCallback {
            override fun onBackStarted(backEvent: BackEvent) = guarded { startGesture(backEvent) }

            override fun onBackProgressed(backEvent: BackEvent) = guarded {
                val d = driver ?: return@guarded
                if (d.isAttached) d.moveToProgress(backEvent.progress)
                else {
                    d.abort()
                    endGesture()
                }
            }

            override fun onBackCancelled() = guarded {
                val d = driver
                if (d != null) {
                    if (d.isAttached) d.cancel() else d.abort()
                }
                endGesture()
            }

            override fun onBackInvoked() = guarded {
                val d = driver
                if (d != null) {
                    // A native release may synchronously pause this activity. Do not rewind that
                    // already committing stream from the lifecycle callback.
                    driver = null
                    try {
                        if (!d.isAttached) d.abort()
                        else if (host.shouldCommitSwipe()) d.commit() else d.cancel()
                    } catch (error: Throwable) {
                        runCatching { d.abort() }.onFailure { error.addSuppressed(it) }
                        throw error
                    } finally {
                        endGesture()
                    }
                    return@guarded
                }
                endGesture()
                if (hideImeIfVisible(window)) return@guarded
                replayingBack = true
                leftDuringReplay = false
                try {
                    @Suppress("DEPRECATION") replayLegacyBack(window) { activity.onBackPressed() }
                } finally {
                    replayingBack = false
                }
            }
        }

    private fun attach() {
        dispatcher.unregisterOnBackInvokedCallback(originalDefaultCallback)
        REGISTER_SYSTEM_CALLBACK.invoke(dispatcher, idleBridge)
        defaultCallbackField.set(idleBridge)
        attached = true
        decor.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        decor.post(syncRunnable)
    }

    fun onResume() {
        if (!attached) return
        paused = false
        decor.post(syncRunnable)
    }

    fun onPause() {
        if (!attached) return
        paused = true
        leftDuringReplay = false
        decor.removeCallbacks(syncRunnable)
        abortGesture()
    }

    /** End the old chat's stream before a reused activity handles a notification/share Intent. */
    fun onNewIntent() {
        if (!attached) return
        abortGesture()
        leftDuringReplay = false
        if (!paused) decor.post(syncRunnable)
    }

    fun detach() {
        if (!attached) return
        attached = false
        decor.removeCallbacks(syncRunnable)
        abortGesture()
        decor.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
        if (callbackRegistered) dispatcher.unregisterOnBackInvokedCallback(callback)
        callbackRegistered = false
        dispatcher.unregisterOnBackInvokedCallback(idleBridge)
        REGISTER_SYSTEM_CALLBACK.invoke(dispatcher, originalDefaultCallback)
        defaultCallbackField.set(originalDefaultCallback)
    }

    /**
     * Called when the activity starts leaving outside `finish()`: `Activity.moveTaskToBack`, or
     * Activity's own default back (`onBackInvoked`, which finishes it asynchronously via ATMS).
     */
    fun onLeaving() {
        if (replayingBack) leftDuringReplay = true
    }

    private fun startGesture(backEvent: BackEvent) {
        abortGesture()
        gestureActive = true
        if (isButtonPress(backEvent)) return
        val layout = host.readyChatSwipeLayout()
        if (layout == null) {
            // Something consumes this back first; WeChat's own chain takes it on release.
            WeLogger.d(TAG, "no preview on ${activity.javaClass.name}: ${host.describe()}")
            return
        }
        val content = layout.targetContentView ?: return
        var started = ChatSwipeDriver.start(layout, content)
        if (started == null && canRetryChatSwipe(layout, content)) {
            WeLogger.d(TAG, "retrying rejected chat swipe capture on ${activity.javaClass.name}")
            started = ChatSwipeDriver.start(layout, content)
        }
        if (started == null) {
            WeLogger.d(
                TAG,
                "chat swipe capture rejected on ${activity.javaClass.name}: " +
                    "attached=${layout.isAttachedToWindow} shown=${layout.isShown} " +
                    "layout=${layout.width}x${layout.height} content=${content.width}x${content.height} " +
                    "left=${content.left}",
            )
        }
        // Synthetic dispatch can synchronously cover/destroy this activity before start returns.
        if (attached && !paused && !activity.isFinishing && !activity.isDestroyed) {
            driver = started
        } else started?.abort()
    }

    private fun canRetryChatSwipe(
        layout: com.tencent.mm.ui.widget.SwipeBackLayout,
        content: android.view.View,
    ): Boolean =
        attached && !paused && !activity.isFinishing && !activity.isDestroyed &&
            content.isAttachedToWindow && content.left == 0 &&
            host.readyChatSwipeLayout() === layout

    private fun endGesture() {
        gestureActive = false
        driver = null
        // Deferred: unregistering inside a callback re-enters onBackCancelled via the progress
        // animator.
        if (attached && !paused) decor.post(syncRunnable)
    }

    private fun abortGesture() {
        val d = driver
        driver = null
        gestureActive = false
        if (d != null) {
            try {
                d.abort()
            } catch (error: Throwable) {
                logFailure(error)
            }
        }
    }

    private fun syncRegistration() {
        if (!attached || paused || gestureActive || activity.isFinishing || activity.isDestroyed) return
        val needed =
            try {
                val idle = host.isIdle()
                stateReadFailed = false
                !idle
            } catch (e: Throwable) {
                if (!stateReadFailed) logFailure(e)
                stateReadFailed = true
                true
            }
        if (needed == callbackRegistered || isSystemBackGestureInProgress()) return
        if (needed) {
            dispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
        } else {
            dispatcher.unregisterOnBackInvokedCallback(callback)
        }
        callbackRegistered = needed
    }

    /** Toggling the top callback mid-gesture would retarget the system's own back animation. */
    private fun isSystemBackGestureInProgress(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return false
        val viewRoot =
            decor
                .reflekt()
                .firstMethod {
                    name = "getViewRootImpl"
                    superclass()
                }
                .invoke() ?: return false
        val windowDispatcher =
            viewRoot.reflekt().firstMethod { name = "getOnBackInvokedDispatcher" }.invoke()!!
        return windowDispatcher.reflekt().firstMethod { name = "isBackGestureInProgress" }.invoke()
            as Boolean
    }

    private inline fun guarded(block: () -> Unit) {
        if (!attached || paused) return
        try {
            block()
        } catch (e: Throwable) {
            // Keep this gesture on WeChat's legacy chain, then retry predictive state next frame.
            logFailure(e)
            abortGesture()
            endGesture()
        }
    }

    private fun logFailure(e: Throwable) {
        WeLogger.e(
            TAG,
            "predictive back failed on ${activity.javaClass.name}, falling back to legacy back",
            e,
        )
    }

    /**
     * Activity's default back callback with its body replaced: the system still sees a system
     * callback (and animates leaving), but the activity leaves through WeChat's own chain.
     */
    private inner class IdleBridge : OnBackInvokedCallback {
        override fun onBackInvoked() {
            if (!attached || paused) return
            replayingBack = true
            leftDuringReplay = false
            try {
                @Suppress("DEPRECATION") replayLegacyBack(window) { activity.onBackPressed() }
            } finally {
                replayingBack = false
            }
            if (leftDuringReplay || activity.isFinishing || host.consumedOutsideKeyChain()) return
            // The system has already animated leaving; an untracked consumer took the back instead.
            val state = runCatching { host.describe() }.getOrElse { "unreadable: $it" }
            WeLogger.w(TAG, "legacy back did not leave ${activity.javaClass.name}: $state")
            if (host.leavesAfterUntrackedConsumer) originalDefaultCallback.onBackInvoked()
        }
    }

    companion object {
        private const val TAG = "PredictiveBackGestures"

        /** `BackEvent.EDGE_NONE` (API 36), used for key presses. */
        private const val EDGE_NONE = 2

        private val REGISTER_SYSTEM_CALLBACK =
            OnBackInvokedDispatcher::class.reflekt().firstMethod {
                name = "registerSystemOnBackInvokedCallback"
            }

        /**
         * Key presses start with a zero-coordinate event (EDGE_LEFT on 34/35, EDGE_NONE on 36+).
         */
        private fun isButtonPress(e: BackEvent): Boolean =
            e.swipeEdge == EDGE_NONE || e.touchX == 0f && e.touchY == 0f

        /** Returns null when [activity] did not opt into predictive back (no default callback). */
        fun attachTo(activity: Activity, host: BackHost): PredictiveBackController? {
            val original =
                activity
                    .reflekt()
                    .firstField {
                        name = "mDefaultBackCallback"
                        superclass()
                    }
                    .get() as? OnBackInvokedCallback? ?: return null
            return PredictiveBackController(activity, host, original).also { it.attach() }
        }
    }
}
