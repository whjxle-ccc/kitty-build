package dev.kitty.app.features.items.system.predictive_back

import android.app.Activity
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import com.tencent.mm.ui.widget.SwipeBackLayout
import dev.kitty.app.utils.WeLogger
import java.lang.ref.WeakReference

/**
 * One gesture only. Record the actual, already laid-out home hierarchy, even if its stopped window
 * no longer has a surface. Never read another task's pixels, persist a frame, or change the stack.
 * The foreground stays entirely under SwipeBackLayout's control, including the release animation.
 */
class ChatHomePreview private constructor(
    home: Activity,
    private val chat: Activity,
    private val content: View,
    private val node: RenderNode,
) : Drawable(), ViewTreeObserver.OnPreDrawListener {
    private val source = WeakReference(home)
    private val decor = chat.window.decorView
    private val position = IntArray(2)
    private val timeout = Runnable { close() }
    private var reveal = 0
    private var settling = false
    private var closed = false

    fun valid(): Boolean = !closed && content.isAttachedToWindow &&
        node.width == decor.width && node.height == decor.height &&
        source.get()?.let { canDraw(it, chat) } == true

    override fun onPreDraw(): Boolean {
        if (!valid()) {
            close()
            return true
        }
        content.getLocationInWindow(position)
        val edge = position[0].coerceIn(0, decor.width)
        if (settling && edge == 0) close()
        else if (edge != reveal) {
            reveal = edge
            invalidateSelf()
        }
        return true
    }

    override fun draw(canvas: Canvas) {
        if (closed || reveal <= 0 || !canvas.isHardwareAccelerated) return
        val save = canvas.save()
        canvas.clipRect(0, 0, reveal, bounds.height())
        canvas.drawRenderNode(node)
        canvas.restoreToCount(save)
    }

    fun settle() {
        if (closed || settling) return
        settling = true
        decor.postDelayed(timeout, 1000L)
        decor.postInvalidateOnAnimation()
    }

    fun close() {
        if (closed) return
        closed = true
        decor.removeCallbacks(timeout)
        decor.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
        decor.overlay.remove(this)
        node.discardDisplayList()
        source.clear()
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        fun canDraw(home: Activity, chat: Activity): Boolean {
            if (home.isFinishing || home.isDestroyed || home.isInMultiWindowMode ||
                chat.isInMultiWindowMode || chat.isFinishing || chat.isDestroyed) return false
            val flags = home.window.attributes.flags or chat.window.attributes.flags
            if (flags and WindowManager.LayoutParams.FLAG_SECURE != 0) return false
            val root = home.window.peekDecorView() ?: return false
            val decor = chat.window.decorView
            val from = root.resources.configuration
            val to = decor.resources.configuration
            return root.isAttachedToWindow && root.isLaidOut && decor.isHardwareAccelerated &&
                root.width > 0 && root.height > 0 && root.width == decor.width &&
                root.height == decor.height && root.display?.displayId == decor.display?.displayId &&
                from.uiMode == to.uiMode && from.densityDpi == to.densityDpi &&
                from.orientation == to.orientation && from.layoutDirection == to.layoutDirection
        }

        fun open(home: Activity, chat: Activity, layout: SwipeBackLayout): ChatHomePreview? {
            if (!canDraw(home, chat)) return null
            val root = home.window.decorView
            val body = root.findViewById<ViewGroup>(android.R.id.content) ?: return null
            if (body.childCount == 0 || body.width == 0 || body.height == 0 ||
                body.visibility != View.VISIBLE) return null
            val node = RenderNode("KittyHomeBack")
            node.setPosition(0, 0, root.width, root.height)
            try {
                val canvas = node.beginRecording()
                try {
                    root.draw(canvas)
                } finally {
                    node.endRecording()
                }
            } catch (e: RuntimeException) {
                node.discardDisplayList()
                WeLogger.w("PredictiveBackGestures", "Home frame unavailable: ${e.javaClass.simpleName}")
                return null
            }
            if (!node.hasDisplayList()) return null
            return ChatHomePreview(home, chat, layout.targetContentView, node).apply {
                setBounds(0, 0, root.width, root.height)
                decor.overlay.add(this)
                decor.viewTreeObserver.addOnPreDrawListener(this)
            }
        }
    }
}
