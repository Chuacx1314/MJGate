package com.mjgate.model

object ZoomMath {
    fun clampScale(scale: Float, minScale: Float = 1f, maxScale: Float = 4f): Float =
        scale.coerceIn(minScale, maxScale)

    /**
     * Clamps translation offset (relative to centered content) so zoomed content
     * never reveals empty gap beyond viewport edges.
     */
    fun clampTranslation(offset: Float, contentSize: Float, viewSize: Float): Float {
        if (contentSize <= viewSize) return 0f
        val maxOffset = (contentSize - viewSize) / 2f
        return offset.coerceIn(-maxOffset, maxOffset)
    }

    /**
     * Computes aspect-ratio-preserving base fitted (width, height) inside a container.
     * Falls back to 16:9 if video dimensions are not yet known.
     */
    fun computeFitDimensions(videoW: Int, videoH: Int, viewW: Int, viewH: Int): Pair<Float, Float> {
        if (viewW <= 0 || viewH <= 0) return 0f to 0f
        val vw = if (videoW > 0 && videoH > 0) videoW.toFloat() else 16f
        val vh = if (videoW > 0 && videoH > 0) videoH.toFloat() else 9f
        val videoAspect = vw / vh
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        return if (videoAspect > viewAspect) {
            viewW.toFloat() to (viewW.toFloat() / videoAspect)
        } else {
            (viewH.toFloat() * videoAspect) to viewH.toFloat()
        }
    }
}
