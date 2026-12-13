package dev.kitty.app.features.items.system.predictive_back

import android.app.Activity
import android.view.View

/** Preview a page whose BACK can consume selection/search or navigate through a host router. */
class PageBackPreview private constructor(
    private val content: View,
    private val originalX: Float,
    private val home: HomeBackPreview.Session,
) {
    fun move(progress: Float) {
        content.translationX = originalX + content.width * progress.coerceIn(0f, 0.9f)
        home.update()
    }

    fun close() {
        content.translationX = originalX
        home.close()
    }

    companion object {
        fun start(activity: Activity): PageBackPreview? {
            val decor = activity.window.decorView as android.view.ViewGroup
            val content = activity.findViewById<View>(android.R.id.content) ?: return null
            if (!content.isAttachedToWindow || content.width <= 0) return null
            val home = HomeBackPreview.Session.create(activity, decor, content) ?: return null
            return PageBackPreview(content, content.translationX, home)
        }
    }
}
