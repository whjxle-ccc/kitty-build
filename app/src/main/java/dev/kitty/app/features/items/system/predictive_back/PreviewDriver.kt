package dev.kitty.app.features.items.system.predictive_back

/**
 * One in-flight back preview: follows the gesture, then either leaves the page or springs back.
 *
 * Implemented by [ChatSwipeDriver] (WeChat's own chat swipe engine) and by [SinglePageScaleDriver]
 * (pages that cover another page, e.g. the image viewer).
 */
interface PreviewDriver {
    /** Whether the preview can still be driven (its views are attached). */
    val isAttached: Boolean

    /** Moves the preview to [progress] (0 = untouched, 1 = committed). */
    fun moveToProgress(progress: Float)

    /** The gesture was released with the page leaving. */
    fun commit()

    /** The gesture was cancelled, or the page stays: put the preview back. */
    fun cancel()
}
