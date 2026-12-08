package dev.kitty.app.features.items.system.predictive_back

import android.app.Activity
import android.view.View
import dev.kitty.app.utils.WeLogger

/**
 * Preview for a page that covers another page: the image viewer and the Moments video player. The
 * content shrinks and fades as the gesture progresses, so the page underneath shows through, and on
 * release it either finishes fading out and leaves, or springs back.
 *
 * WeChat's own swipe engine is not involved: these pages have no `SwipeBackLayout` that means
 * "leave", and driving their pager would fight the gesture. Only the transform is animated here;
 * the page still leaves through its own legacy back chain ([exit]).
 */
class SinglePageScaleDriver
private constructor(
    private val activity: Activity,
    private val content: View,
    private val exit: () -> Unit,
) : PreviewDriver {

    private var committed = false

    override val isAttached: Boolean
        get() = content.isAttachedToWindow && !activity.isFinishing

    override fun moveToProgress(progress: Float) {
        if (committed) return
        val value = progress.coerceIn(0f, 1f)
        content.scaleX = 1f - SHRINK * value
        content.scaleY = 1f - SHRINK * value
        content.translationX = value * content.width * FOLLOW_FRACTION
        content.alpha = 1f - FADE * value
    }

    override fun commit() {
        if (committed) return
        committed = true
        // The page's own finish animation would play on top of a transformed window, so the preview
        // takes itself out first and then hands the page back to its legacy chain.
        content
            .animate()
            .scaleX(1f - EXIT_SHRINK)
            .scaleY(1f - EXIT_SHRINK)
            .translationX(content.width * FOLLOW_FRACTION)
            .alpha(0f)
            .setDuration(EXIT_MS)
            .withEndAction {
                exit()
                // A page that shared this activity with something else (a selection mode, a
                // player's own "stay" state) may not leave at all; put it back rather than leave a
                // blank window behind.
                content.postDelayed(
                    {
                        if (!activity.isFinishing && !activity.isDestroyed) {
                            WeLogger.w(TAG, "back did not leave, restoring the viewer")
                            restore()
                        }
                    },
                    RESCUE_MS,
                )
            }
    }

    override fun cancel() {
        if (committed) return
        restore()
    }

    private fun restore() {
        content.animate().scaleX(1f).scaleY(1f).translationX(0f).alpha(1f).setDuration(CANCEL_MS)
    }

    companion object {
        private const val TAG = "PredictiveBackGestures"
        private const val SHRINK = 0.15f
        private const val EXIT_SHRINK = 0.22f
        private const val FOLLOW_FRACTION = 0.04f
        private const val FADE = 0.25f
        private const val EXIT_MS = 140L
        private const val CANCEL_MS = 180L
        private const val RESCUE_MS = 400L

        /** Null when the page has no content view to transform. */
        fun start(activity: Activity, exit: () -> Unit): SinglePageScaleDriver? {
            val content = activity.findViewById<View>(android.R.id.content) ?: return null
            return start(content, activity, exit)
        }

        /** Scales [layer]: the page content, or an in-window viewer laid over the chat. */
        fun start(layer: View, activity: Activity, exit: () -> Unit): SinglePageScaleDriver {
            WeLogger.d(
                TAG,
                "viewer preview on ${layer.javaClass.simpleName} ${layer.width}x${layer.height}",
            )
            return SinglePageScaleDriver(activity, layer, exit)
        }
    }
}
