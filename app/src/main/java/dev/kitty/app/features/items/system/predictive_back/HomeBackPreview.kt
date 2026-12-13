package dev.kitty.app.features.items.system.predictive_back

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import com.tencent.mm.ui.LauncherUI
import dev.ujhhgtg.reflekt.reflekt
import dev.kitty.app.utils.WeLogger
import java.lang.ref.WeakReference

/** In-memory home frames only. Never close a background chat just to prepare a preview. */
object HomeBackPreview {
    private const val TAG = "PredictiveBackGestures"
    private const val CAPTURE_INTERVAL_MS = 700L
    private const val MAX_FRAME_AGE_MS = 60_000L
    private val handler = Handler(Looper.getMainLooper())
    private var launcher = WeakReference<Activity>(null)
    private var observer: ViewTreeObserver.OnPreDrawListener? = null
    private var frame: Frame? = null
    private var copying = false
    private var lastCapture = 0L
    private var generation = 0
    private var returning = false

    private class Frame(
        val bitmap: Bitmap,
        val taskId: Int,
        val width: Int,
        val height: Int,
        val configuration: android.content.res.Configuration,
        val capturedAt: Long,
    )

    /** Paint only the area revealed by the native swipe; the foreground chat remains untouched. */
    class Session private constructor(
        private val activity: Activity,
        private val layout: ViewGroup,
        private val content: View,
        private val image: Bitmap,
    ) {
        private val decor = activity.window.decorView
        private val drawable = FrameDrawable(image)
        private var closed = false

        init {
            decor.overlay.add(drawable)
            update()
        }

        fun update() {
            if (closed) return
            val viewLocation = IntArray(2)
            val decorLocation = IntArray(2)
            layout.getLocationInWindow(viewLocation)
            decor.getLocationInWindow(decorLocation)
            drawable.reveal = (viewLocation[0] - decorLocation[0] + content.left + content.translationX.toInt())
                .coerceIn(0, decor.width)
            drawable.setBounds(0, 0, decor.width, decor.height)
            drawable.invalidateSelf()
        }

        fun close() {
            if (closed) return
            closed = true
            decor.overlay.remove(drawable)
        }

        /** Commit to the same home represented by this frame, not to the covered old chat. */
        fun commit(): Boolean {
            if (closed) return false
            val home = launcher.get() ?: return false
            if (!usable(home, activity)) return false
            returning = true
            try {
                activity.startActivity(
                    Intent(activity, LauncherUI::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    ),
                )
            } catch (error: Exception) {
                returning = false
                WeLogger.w(TAG, "home preview navigation failed: ${error.javaClass.simpleName}")
                return false
            }
            return true
        }

        companion object {
            fun create(activity: Activity, layout: ViewGroup, content: View): Session? {
                val home = launcher.get() ?: return null
                val saved = frame ?: return null
                if (!usable(home, activity) || !matches(saved, activity)) return null
                return Session(activity, layout, content, saved.bitmap)
            }
        }
    }

    private class FrameDrawable(private val bitmap: Bitmap) : Drawable() {
        var reveal = Int.MAX_VALUE
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        override fun draw(canvas: Canvas) {
            val save = canvas.save()
            canvas.clipRect(0, 0, reveal, bounds.height())
            canvas.drawBitmap(bitmap, null, bounds, paint)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.OPAQUE
    }

    fun observe(activity: Activity) {
        if (launcher.get() === activity) return
        clear()
        launcher = WeakReference(activity)
        val decor = activity.window.decorView
        val listener = ViewTreeObserver.OnPreDrawListener {
            if (!returning && !copying && SystemClock.uptimeMillis() - lastCapture >= CAPTURE_INTERVAL_MS &&
                decor.hasWindowFocus() && decor.isShown && decor.width > 0 && decor.height > 0 &&
                !activity.isFinishing && !activity.isDestroyed &&
                activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0 &&
                runCatching { PredictiveBackGestures.isHomeIdle(activity) }.getOrDefault(false)
            ) {
                lastCapture = SystemClock.uptimeMillis()
                // Copy after this home frame has actually been committed, not after a layout check.
                if (decor.isHardwareAccelerated) {
                    val token = generation
                    decor.viewTreeObserver.registerFrameCommitCallback {
                        decor.post { if (token == generation) capture(activity, token) }
                    }
                }
            }
            true
        }
        observer = listener
        decor.viewTreeObserver.addOnPreDrawListener(listener)
        decor.invalidate()
    }

    private fun capture(activity: Activity, token: Int) {
        val decor = activity.window.decorView
        if (copying || returning || launcher.get() !== activity || !decor.hasWindowFocus() ||
            !runCatching { PredictiveBackGestures.isHomeIdle(activity) }.getOrDefault(false)) return
        val width = decor.width
        val height = decor.height
        if (width <= 0 || height <= 0 || activity.isDestroyed) return
        val image = Bitmap.createBitmap(maxOf(1, width / 2), maxOf(1, height / 2), Bitmap.Config.ARGB_8888)
        val configuration = android.content.res.Configuration(decor.resources.configuration)
        copying = true
        try {
            PixelCopy.request(activity.window, image, { result ->
                if (token == generation) {
                    copying = false
                    if (result == PixelCopy.SUCCESS && !returning && decor.hasWindowFocus() &&
                        runCatching { PredictiveBackGestures.isHomeIdle(activity) }.getOrDefault(false)) {
                        frame = Frame(image, activity.taskId, width, height, configuration, SystemClock.uptimeMillis())
                    } else image.recycle()
                } else image.recycle()
            }, handler)
        } catch (error: IllegalArgumentException) {
            copying = false
            image.recycle()
        }
    }

    private fun usable(home: Activity, chat: Activity): Boolean =
        !home.isDestroyed && !home.isFinishing && home.taskId == chat.taskId &&
            !home.isInMultiWindowMode && !chat.isInMultiWindowMode &&
            chat.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0

    private fun matches(saved: Frame, activity: Activity): Boolean {
        val decor = activity.window.decorView
        return saved.taskId == activity.taskId && saved.width == decor.width && saved.height == decor.height &&
            saved.configuration == decor.resources.configuration &&
            SystemClock.uptimeMillis() - saved.capturedAt <= MAX_FRAME_AGE_MS
    }

    /** The target home is now resumed: close its inline chat with a real traversal available. */
    fun onResumed(activity: Activity) {
        if (!returning || launcher.get() !== activity) return
        returning = false
        val decor = activity.window.decorView
        val saved = frame
        val cover = saved?.takeIf { matches(it, activity) }?.let { FrameDrawable(it.bitmap) }
        if (cover != null) {
            cover.setBounds(0, 0, decor.width, decor.height)
            decor.overlay.add(cover)
        }
        try {
            activity.reflekt().firstMethod {
                name = "closeChatting"
                parameters(Boolean::class)
            }.invoke(false)
            decor.requestLayout()
            decor.requestApplyInsets()
            decor.invalidate()
        } catch (error: Exception) {
            WeLogger.w(TAG, "resumed home restoration failed: ${error.javaClass.simpleName}")
        }
        // Remove only after the resumed home has submitted a new frame. Bound the cover lifetime.
        var removed = false
        var traversals = 0
        lateinit var listener: ViewTreeObserver.OnPreDrawListener
        val remove = Runnable {
            if (!removed) {
                removed = true
                if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(listener)
                if (cover != null) decor.overlay.remove(cover)
                decor.invalidate()
            }
        }
        listener = ViewTreeObserver.OnPreDrawListener {
            if (++traversals >= 2) {
                decor.viewTreeObserver.removeOnPreDrawListener(listener)
                if (decor.isHardwareAccelerated) decor.viewTreeObserver.registerFrameCommitCallback { decor.post(remove) }
                else decor.post(remove)
            }
            decor.postInvalidateOnAnimation()
            true
        }
        decor.viewTreeObserver.addOnPreDrawListener(listener)
        decor.postDelayed(remove, 1_000L)
    }

    fun onDestroyed(activity: Activity) {
        if (launcher.get() === activity) clear()
    }

    fun clear() {
        launcher.get()?.window?.decorView?.let { decor ->
            observer?.let { if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(it) }
        }
        generation++
        launcher.clear()
        observer = null
        frame = null
        copying = false
        returning = false
    }
}
