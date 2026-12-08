package dev.kitty.app.features.items.system.predictive_back

import android.app.Activity
import android.os.Build
import androidx.annotation.RequiresApi
import com.tencent.mm.ui.widget.SwipeBackLayout
import dev.kitty.app.features.api.ui.WeLauncherBackApi

/**
 * What one opted-in activity's legacy BACK chain would do right now, for
 * [PredictiveBackController].
 */
interface BackHost {

    /** Whether a legacy BACK would leave the activity (finish it or move its task back). */
    fun isIdle(): Boolean

    /** The in-window chat's SwipeBackLayout when a BACK would leave that chat right now. */
    fun readyChatSwipeLayout(): SwipeBackLayout? = null

    /**
     * Whether the in-window chat is still foreground (a driven swipe commits instead of
     * cancelling).
     */
    fun isChatForeground(): Boolean = false

    /** Whether a BACK was consumed outside the key chain during the replay. */
    fun consumedOutsideKeyChain(): Boolean = false

    /**
     * Whether to still leave through the platform's default back when an untracked consumer took a
     * BACK the system had already animated as leaving. Only safe where leaving is non-destructive.
     */
    val leavesAfterUntrackedConsumer: Boolean
        get() = false

    /** State dump for diagnostics. */
    fun describe(): String

    /**
     * Whether the preview must run even while a legacy BACK would leave the page. Chat hosts ride
     * the platform's own leaving animation there; a page that covers another page needs its own
     * preview to show what is behind, and the platform has nothing to animate in its place.
     */
    val previewsWhileIdle: Boolean
        get() = false

    /**
     * Whether releasing the gesture leaves the page instead of springing the preview back. Chat
     * hosts commit only while the chat is foreground; pages that always close on BACK commit
     * unconditionally.
     */
    fun commitsOnRelease(): Boolean = isChatForeground()

    /**
     * Whether the callback has to sit above the page's own back callbacks. Viewers register their
     * own `OnBackInvokedCallback` (to close the page), which would otherwise receive the animation
     * instead of the preview.
     */
    val previewsAtOverlayPriority: Boolean
        get() = false

    /** WeChat's own swipe engine as the preview, or null when there is nothing to drag. */
    fun openPreview(x: Float, y: Float): PreviewDriver? {
        val layout = readyChatSwipeLayout() ?: return null
        return ChatSwipeDriver.start(layout, layout.targetContentView)
            ?: // A page whose gesture switch was just turned back on rejects the first synthetic
            // stream and accepts the next one, which is why a second swipe used to be needed. The
            // failed attempt already cancelled itself, so retrying here keeps the behaviour to one
            // swipe without leaving the engine displaced.
            ChatSwipeDriver.start(layout, layout.targetContentView)
    }

    /**
     * Preview that does not go through WeChat's swipe engine. [exit] runs the page's own legacy
     * back once the preview has animated out.
     */
    fun openCustomPreview(x: Float, y: Float, exit: () -> Unit): PreviewDriver? = null
}

/** LauncherUI: home screen, overlays and the in-window chat (`NewChattingTabUI`). */
class LauncherBackHost(private val activity: Activity) : BackHost {
    override fun isIdle() = PredictiveBackGestures.isHomeIdle(activity)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun readyChatSwipeLayout() =
        PredictiveBackGestures.readyLauncherChatSwipeLayout(activity)

    override fun isChatForeground() = PredictiveBackGestures.isLauncherChatForeground(activity)

    /**
     * Only when the in-window chat is in front: the page itself is full screen, so the layer search
     * must not run on the plain home screen where every child looks like a viewer.
     */
    override fun openCustomPreview(x: Float, y: Float, exit: () -> Unit): PreviewDriver? {
        if (!isChatForeground()) return null
        val layer = PredictiveBackGestures.inWindowOverlay(activity) ?: return null
        return SinglePageScaleDriver.start(layer, activity, exit)
    }

    override fun consumedOutsideKeyChain() = WeLauncherBackApi.isConsumedThisFrame(activity)

    // Leaving LauncherUI only moves the task back.
    override val leavesAfterUntrackedConsumer = true

    override fun describe() = PredictiveBackGestures.describeHomeState(activity)
}

/**
 * `BaseConversationUI` (folders, service/app-brand conversation lists): a list plus an in-window
 * chat.
 */
class ConversationBackHost(private val activity: Activity) : BackHost {
    override fun isIdle() = PredictiveBackGestures.isConversationIdle(activity)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun readyChatSwipeLayout() =
        PredictiveBackGestures.readyConversationChatSwipeLayout(activity)

    override fun isChatForeground() = PredictiveBackGestures.isConversationChatForeground(activity)

    override fun describe() = PredictiveBackGestures.describeStandardState(activity)
}

/**
 * Any other WeChat activity without back handling of its own: BACK finishes it unless a shared
 * consumer is active.
 */
class StandardBackHost(private val activity: Activity) : BackHost {
    override fun isIdle() = PredictiveBackGestures.areStandardConsumersIdle(activity)

    override fun describe() = PredictiveBackGestures.describeStandardState(activity)
}

/**
 * `ChattingUI`: the standalone chat activity reached from a notification, a floating window or any
 * other entry that bypasses the home screen. Once the page's own consumers are idle, BACK leaves for
 * the previous activity, so the platform previews it with its cross-activity animation.
 */
class ChattingBackHost(private val activity: Activity) : BackHost {
    @RequiresApi(Build.VERSION_CODES.R)
    override fun isIdle() = PredictiveBackGestures.isChattingIdle(activity)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun readyChatSwipeLayout() =
        PredictiveBackGestures.readyChattingChatSwipeLayout(activity)

    /** The whole activity is the chat page, so a driven swipe always commits instead of cancelling. */
    override fun isChatForeground() = true

    override fun commitsOnRelease() = true

    /** A viewer opened from this chat is a layer on top of the page, not a page of its own. */
    override fun openCustomPreview(x: Float, y: Float, exit: () -> Unit): PreviewDriver? =
        PredictiveBackGestures.inWindowOverlay(activity)?.let {
            SinglePageScaleDriver.start(it, activity, exit)
        }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun describe() = PredictiveBackGestures.describeChattingState(activity)
}

/**
 * The full-screen viewers (`ImageGalleryUI`, the Moments video page, the chat media history): the
 * page covers another page, so BACK always closes it and the preview shrinks the page onto what is
 * behind.
 */
class GalleryBackHost(private val activity: Activity) : BackHost {
    override fun isIdle() = PredictiveBackGestures.areStandardConsumersIdle(activity)

    /** The page underneath is what the preview reveals, so it has to run while BACK would leave. */
    override val previewsWhileIdle: Boolean
        get() = true

    override val previewsAtOverlayPriority: Boolean
        get() = true

    override fun commitsOnRelease() = true

    override fun openCustomPreview(x: Float, y: Float, exit: () -> Unit): PreviewDriver? =
        SinglePageScaleDriver.start(activity, exit)

    override fun describe() = PredictiveBackGestures.describeStandardState(activity)
}
