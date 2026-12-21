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
 *   replaced by [IdleBridge] where WeChat needs legacy dispatch. Standalone chats keep the
 *   platform callback intact: replaying a key after a system preview can navigate elsewhere.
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
    private val standalone = host as? ChattingBackHost

    private var attached = false
    private var resumed = false
    private var callbackRegistered = false
    private var gestureActive = false
    private var driver: ChatSwipeDriver? = null
    private var replayingIdleBack = false
    private var leftDuringReplay = false

    private var stateReadFailed = false
    private var gestureProbeAvailable = true
    private var interrupted = false
    private val syncRunnable = Runnable { syncRegistration() }
    private val refreshRunnable = Runnable {
        if (attached && resumed && !gestureActive) {
            standalone?.refreshDestination()
            syncRegistration()
        }
    }
    private val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused && resumed) scheduleRefresh()
    }

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        syncRegistration()
        true
    }

    private val callback =
        object : OnBackAnimationCallback {
            override fun onBackStarted(backEvent: BackEvent) = guarded { startGesture(backEvent) }

            override fun onBackProgressed(backEvent: BackEvent) = guarded {
                val d = driver ?: return@guarded
                if (d.isAttached) {
                    d.moveToProgress(backEvent.progress)
                } else {
                    // Do not let the terminal event navigate the replacement window.
                    interrupted = true
                    abortGesture()
                }
            }

            override fun onBackCancelled() = guarded {
                val d = driver
                if (d != null) {
                    if (d.isAttached) d.cancel() else d.abort()
                    standalone?.finishPreview(d.isAttached)
                }
                endGesture()
            }

            override fun onBackInvoked() = guarded {
                if (interrupted) {
                    endGesture()
                    return@guarded
                }
                val d = driver
                if (d != null) {
                    if (d.isAttached) {
                        if (host.isChatForeground()) d.commit() else d.cancel()
                        standalone?.finishPreview(true)
                    } else {
                        d.abort()
                        standalone?.finishPreview(false)
                    }
                    endGesture()
                    return@guarded
                }
                endGesture()
                if (hideImeIfVisible(window)) return@guarded
                if (standalone != null && !stateReadFailed &&
                    runCatching { PredictiveBackGestures.isChattingIdle(activity) }.getOrDefault(false)) {
                    originalDefaultCallback.onBackInvoked()
                    return@guarded
                }
                @Suppress("DEPRECATION") replayLegacyBack(window) { activity.onBackPressed() }
            }
        }

    private fun attach() {
        if (standalone == null) {
            dispatcher.unregisterOnBackInvokedCallback(originalDefaultCallback)
            REGISTER_SYSTEM_CALLBACK.invoke(dispatcher, idleBridge)
            defaultCallbackField.set(idleBridge)
        }
        attached = true
        decor.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        decor.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
    }

    private fun scheduleRefresh() {
        decor.removeCallbacks(refreshRunnable)
        decor.post(refreshRunnable)
    }

    fun onResume() {
        if (!attached) return
        interrupted = false
        resumed = true
        scheduleRefresh()
    }

    fun onPause() {
        resumed = false
        decor.removeCallbacks(refreshRunnable)
        decor.removeCallbacks(syncRunnable)
        abortGesture()
        standalone?.reset()
    }

    fun detach() {
        if (!attached) return
        attached = false
        onPause()
        decor.viewTreeObserver.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(preDrawListener)
            it.removeOnWindowFocusChangeListener(focusListener)
        }
        if (callbackRegistered) dispatcher.unregisterOnBackInvokedCallback(callback)
        callbackRegistered = false
        if (standalone != null) return
        dispatcher.unregisterOnBackInvokedCallback(idleBridge)
        REGISTER_SYSTEM_CALLBACK.invoke(dispatcher, originalDefaultCallback)
        defaultCallbackField.set(originalDefaultCallback)
    }

    /**
     * Called when the activity starts leaving outside `finish()`: `Activity.moveTaskToBack`, or
     * Activity's own default back (`onBackInvoked`, which finishes it asynchronously via ATMS).
     */
    fun onLeaving() {
        if (replayingIdleBack) leftDuringReplay = true
    }

    private fun startGesture(backEvent: BackEvent) {
        if (gestureActive) abortGesture()
        interrupted = false
        gestureActive = true
        if (stateReadFailed || isButtonPress(backEvent)) return
        val layout = host.readyChatSwipeLayout()
        if (layout == null) {
            // Something consumes this back first; WeChat's own chain takes it on release.
            WeLogger.d(TAG, "no preview on ${activity.javaClass.name}: ${describeState()}")
            return
        }
        driver = ChatSwipeDriver.start(layout, layout.targetContentView)
        if (driver == null) {
            // A freshly enabled chat swipe engine may reject its first synthetic stream. Retry it
            // once after the cancelled attempt has returned the content to its origin.
            driver = ChatSwipeDriver.start(layout, layout.targetContentView)
        }
        if (driver == null) {
            standalone?.finishPreview(false)
            WeLogger.d(
                TAG,
                "preview capture rejected on ${activity.javaClass.name}: ${describeState()} " +
                    "layout=${layout.width}x${layout.height} content=${layout.targetContentView.width}x${layout.targetContentView.height} " +
                    "left=${layout.targetContentView.left} attached=${layout.isAttachedToWindow} shown=${layout.isShown}",
            )
        }
    }

    private fun endGesture() {
        interrupted = false
        gestureActive = false
        driver = null
        // Deferred: unregistering inside a callback re-enters onBackCancelled via the progress
        // animator.
        decor.removeCallbacks(syncRunnable)
        if (attached && resumed) decor.post(syncRunnable)
    }

    private fun abortGesture() {
        val current = driver
        driver = null
        gestureActive = false
        runCatching { current?.abort() }.onFailure { WeLogger.w(TAG, "Swipe interrupted", it) }
        standalone?.finishPreview(false)
    }

    private fun syncRegistration() {
        if (!attached || !resumed || gestureActive || activity.isFinishing || activity.isDestroyed ||
            !decor.isAttachedToWindow) return
        val needed = try {
            val idle = host.isIdle()
            stateReadFailed = false
            !idle
        } catch (e: Throwable) {
            if (!stateReadFailed) WeLogger.w(TAG, "Back state temporarily unavailable", e)
            stateReadFailed = true
            true
        }
        if (needed == callbackRegistered) return
        if (gestureProbeAvailable) {
            try {
                if (isSystemBackGestureInProgress()) {
                    // The page may stop drawing as soon as the platform finishes its animation.
                    decor.removeCallbacks(syncRunnable)
                    decor.postOnAnimationDelayed(syncRunnable, 64L)
                    return
                }
            } catch (e: Exception) {
                gestureProbeAvailable = false
                WeLogger.w(TAG, "System gesture query unavailable", e)
            }
        }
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
        if (!attached || !resumed) return
        try {
            block()
        } catch (e: Throwable) {
            WeLogger.w(TAG, "Back gesture interrupted on ${activity.javaClass.name}", e)
            abortGesture()
            endGesture()
        }
    }

    private fun describeState() = runCatching { host.describe() }.getOrElse { "unreadable: $it" }

    /**
     * Activity's default back callback with its body replaced: the system still sees a system
     * callback (and animates leaving), but the activity leaves through WeChat's own chain.
     */
    private inner class IdleBridge : OnBackInvokedCallback {
        override fun onBackInvoked() {
            if (!attached || !resumed) return
            WeLogger.d(TAG, "system back invoked on ${activity.javaClass.name}: ${describeState()}")
            replayingIdleBack = true
            leftDuringReplay = false
            try {
                @Suppress("DEPRECATION") replayLegacyBack(window) { activity.onBackPressed() }
            } finally {
                replayingIdleBack = false
            }
            if (leftDuringReplay || activity.isFinishing || host.consumedOutsideKeyChain()) return
            // The system has already animated leaving; an untracked consumer took the back instead.
            val state = describeState()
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
