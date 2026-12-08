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
}

/** LauncherUI: home screen, overlays and the in-window chat (`NewChattingTabUI`). */
class LauncherBackHost(private val activity: Activity) : BackHost {
    override fun isIdle() = PredictiveBackGestures.isHomeIdle(activity)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun readyChatSwipeLayout() =
        PredictiveBackGestures.readyLauncherChatSwipeLayout(activity)

    override fun isChatForeground() = PredictiveBackGestures.isLauncherChatForeground(activity)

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
 * `RecordDetailUI`: the merged chat-record page behind a forwarded "chat history" card. It is a
 * plain fragment-activity screen, so BACK leaves it and its own swipe engine can drive the same
 * slide-out the chat pages get instead of the platform's window transition.
 */
class RecordDetailBackHost(private val activity: Activity) : BackHost {
    @RequiresApi(Build.VERSION_CODES.R)
    override fun isIdle() = PredictiveBackGestures.isRecordIdle(activity)

    @RequiresApi(Build.VERSION_CODES.R)
    override fun readyChatSwipeLayout() = PredictiveBackGestures.readyRecordSwipeLayout(activity)

    /** The whole activity is the page, so a driven swipe commits. */
    override fun isChatForeground() = true

    @RequiresApi(Build.VERSION_CODES.R)
    override fun describe() = PredictiveBackGestures.describeRecordState(activity)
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

    @RequiresApi(Build.VERSION_CODES.R)
    override fun describe() = PredictiveBackGestures.describeChattingState(activity)
}
