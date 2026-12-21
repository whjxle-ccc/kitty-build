package dev.kitty.app.features.items.system.predictive_back

import android.app.Activity
import android.app.ActivityManager
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi
import com.tencent.mm.ui.LauncherUI
import com.tencent.mm.ui.widget.SwipeBackLayout
import dev.kitty.app.features.api.ui.WeLauncherBackApi
import dev.kitty.app.utils.WeLogger
import java.lang.ref.WeakReference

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
 * Never infer the destination from a notification flag or a running LauncherUI. Only a task of
 * exactly [LauncherUI, ChattingUI] proves that the launcher is immediately below this chat.
 * Otherwise keep Android's own callback for BOTH the preview and the eventual navigation.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class ChattingBackHost(private val activity: Activity) : BackHost {
    private enum class Route(val label: String) {
        CONSUMER("consumer"),
        HOME_SWIPE("home-swipe"),
        SYSTEM("system"),
    }

    private var home: WeakReference<Activity>? = null
    private var preview: ChatHomePreview? = null
    private var route: Route? = null

    // TaskInfo is a binder call. Read on resume/focus and revalidate at capture, never per frame.
    private fun directHome(): Activity? {
        if (activity.isInMultiWindowMode || activity.isTaskRoot) return null
        val launcher = LauncherUI.getInstance() ?: return null
        val id = activity.taskId
        if (id < 0 || launcher.taskId != id || launcher.isFinishing || launcher.isDestroyed) return null
        val manager = activity.getSystemService(ActivityManager::class.java) ?: return null
        val task =
            manager.appTasks.firstNotNullOfOrNull { appTask ->
                appTask.taskInfo?.takeIf { it.taskId == id }
            } ?: return null
        if (
            task.numActivities != 2 || task.baseActivity != launcher.componentName ||
                task.topActivity != activity.componentName
        ) return null
        return launcher
    }

    private fun verifiedHome(): Activity? =
        runCatching { directHome()?.takeIf { PredictiveBackGestures.isHomeIdle(it) } }
            .onFailure { WeLogger.w(TAG, "Cannot confirm home destination: ${it.javaClass.simpleName}") }
            .getOrNull()

    fun refreshDestination() {
        home = verifiedHome()?.let { WeakReference(it) }
        // Nudge a visible, started home only. Never launch, resume or close a page for a preview.
        home?.get()?.window?.peekDecorView()?.takeIf { it.windowVisibility == View.VISIBLE }
            ?.postInvalidateOnAnimation()
    }

    private fun candidate(): SwipeBackLayout? {
        val launcher = home?.get() ?: return null
        if (!ChatHomePreview.canDraw(launcher, activity)) return null
        return PredictiveBackGestures.readyStandaloneSwipe(activity)
    }

    override fun isIdle(): Boolean {
        val next =
            when {
                !PredictiveBackGestures.isChattingIdle(activity) -> Route.CONSUMER
                candidate() != null -> Route.HOME_SWIPE
                else -> Route.SYSTEM
            }
        if (route != next) {
            route = next
            WeLogger.d(
                TAG,
                "standalone route=${next.label} task=${activity.taskId} directHome=${home?.get() != null}",
            )
        }
        return next == Route.SYSTEM
    }

    override fun readyChatSwipeLayout(): SwipeBackLayout? {
        if (route != Route.HOME_SWIPE || !PredictiveBackGestures.isChattingIdle(activity)) return null
        val launcher = home?.get() ?: return null
        val layout = candidate() ?: return null
        if (verifiedHome() !== launcher) {
            home = null
            return null
        }
        preview?.close()
        preview = ChatHomePreview.open(launcher, activity, layout)
        if (preview == null) {
            home = null
            return null
        }
        return layout
    }

    override fun isChatForeground(): Boolean =
        !activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus() &&
            preview?.valid() == true

    fun finishPreview(captured: Boolean) {
        if (captured) {
            preview?.settle()
        } else {
            if (preview != null) home = null // rejected capture: let Android own the next gesture
            preview?.close()
            preview = null
        }
    }

    fun reset() {
        preview?.close()
        preview = null
        home = null
        route = null
    }

    override fun describe() = PredictiveBackGestures.describeChattingState(activity)

    companion object {
        private const val TAG = "PredictiveBackGestures"
    }
}
