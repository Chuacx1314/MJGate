package com.mjgate.model

data class DockSafeInsets(
    val leading: Float = 0f,
    val trailing: Float = 0f,
    val top: Float = 0f,
    val bottom: Float = 0f
)

data class DockPlacement(
    val isExpanded: Boolean = true,
    val dockedRight: Boolean = true,
    val isSnappedToEdge: Boolean = true,
    val xFraction: Float = 1f,
    val yFraction: Float = 0.56f
) {
    fun normalized(): DockPlacement = copy(
        xFraction = xFraction.coerceIn(0f, 1f),
        yFraction = yFraction.coerceIn(0f, 1f)
    )
}

data class DockBounds(
    val minX: Float,
    val maxX: Float,
    val minY: Float,
    val maxY: Float
)

/**
 * Pure-Kotlin geometry engine for the in-app fullscreen camera floating gate dock (1:1 aligned with iOS v1.2.0).
 * All input/output dimensions share the same unit (dp or px).
 */
object FloatingDockMath {
    const val EXPANDED_WIDTH_DP = 64f
    const val EXPANDED_HEIGHT_DP = 176f
    const val TAB_WIDTH_DP = 28f
    const val TAB_HEIGHT_DP = 56f
    const val DEFAULT_EDGE_MARGIN_DP = 10f
    const val DEFAULT_MAGNETIC_THRESHOLD_DP = 44f
    const val DEFAULT_TOP_CLEARANCE_DP = 60f
    const val DEFAULT_BOTTOM_CLEARANCE_DP = 68f

    fun nearestEdgeIsRight(centerX: Float, canvasWidth: Float): Boolean =
        centerX >= (canvasWidth / 2f)

    fun expandedBounds(
        itemWidth: Float = EXPANDED_WIDTH_DP,
        itemHeight: Float = EXPANDED_HEIGHT_DP,
        canvasWidth: Float,
        canvasHeight: Float,
        safeInsets: DockSafeInsets,
        edgeMargin: Float = DEFAULT_EDGE_MARGIN_DP,
        topClearance: Float = DEFAULT_TOP_CLEARANCE_DP,
        bottomClearance: Float = DEFAULT_BOTTOM_CLEARANCE_DP
    ): DockBounds {
        val halfW = itemWidth / 2f
        val halfH = itemHeight / 2f
        val rawMinX = safeInsets.leading + edgeMargin + halfW
        val rawMaxX = canvasWidth - safeInsets.trailing - edgeMargin - halfW
        val minX = minOf(rawMinX, canvasWidth / 2f)
        val maxX = maxOf(rawMaxX, minX)

        val rawMinY = safeInsets.top + topClearance + halfH
        val rawMaxY = canvasHeight - safeInsets.bottom - bottomClearance - halfH
        val minY = minOf(rawMinY, canvasHeight / 2f)
        val maxY = maxOf(rawMaxY, minY)
        return DockBounds(minX, maxX, minY, maxY)
    }

    fun clampCenter(
        x: Float,
        y: Float,
        itemWidth: Float,
        itemHeight: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        safeInsets: DockSafeInsets,
        edgeMargin: Float = DEFAULT_EDGE_MARGIN_DP,
        topClearance: Float = DEFAULT_TOP_CLEARANCE_DP,
        bottomClearance: Float = DEFAULT_BOTTOM_CLEARANCE_DP
    ): Pair<Float, Float> {
        val b = expandedBounds(
            itemWidth, itemHeight, canvasWidth, canvasHeight,
            safeInsets, edgeMargin, topClearance, bottomClearance
        )
        return x.coerceIn(b.minX, b.maxX) to y.coerceIn(b.minY, b.maxY)
    }

    fun expandedCenter(
        placement: DockPlacement,
        itemWidth: Float = EXPANDED_WIDTH_DP,
        itemHeight: Float = EXPANDED_HEIGHT_DP,
        canvasWidth: Float,
        canvasHeight: Float,
        safeInsets: DockSafeInsets,
        edgeMargin: Float = DEFAULT_EDGE_MARGIN_DP,
        topClearance: Float = DEFAULT_TOP_CLEARANCE_DP,
        bottomClearance: Float = DEFAULT_BOTTOM_CLEARANCE_DP
    ): Pair<Float, Float> {
        val b = expandedBounds(
            itemWidth, itemHeight, canvasWidth, canvasHeight,
            safeInsets, edgeMargin, topClearance, bottomClearance
        )
        val x = if (placement.isSnappedToEdge) {
            if (placement.dockedRight) b.maxX else b.minX
        } else {
            b.minX + placement.xFraction.coerceIn(0f, 1f) * (b.maxX - b.minX)
        }
        val y = b.minY + placement.yFraction.coerceIn(0f, 1f) * (b.maxY - b.minY)
        return x to y
    }

    fun collapsedTabCenter(
        dockedRight: Boolean,
        yFraction: Float,
        tabWidth: Float = TAB_WIDTH_DP,
        tabHeight: Float = TAB_HEIGHT_DP,
        canvasWidth: Float,
        canvasHeight: Float,
        safeInsets: DockSafeInsets,
        topClearance: Float = DEFAULT_TOP_CLEARANCE_DP,
        bottomClearance: Float = DEFAULT_BOTTOM_CLEARANCE_DP
    ): Pair<Float, Float> {
        val b = expandedBounds(
            tabWidth, tabHeight, canvasWidth, canvasHeight,
            safeInsets, edgeMargin = 0f, topClearance, bottomClearance
        )
        val x = if (dockedRight) {
            canvasWidth - safeInsets.trailing - tabWidth / 2f
        } else {
            safeInsets.leading + tabWidth / 2f
        }
        val y = b.minY + yFraction.coerceIn(0f, 1f) * (b.maxY - b.minY)
        return x to y
    }

    fun resolveDropPlacement(
        isExpanded: Boolean,
        predictedX: Float,
        finalY: Float,
        itemWidth: Float = EXPANDED_WIDTH_DP,
        itemHeight: Float = EXPANDED_HEIGHT_DP,
        canvasWidth: Float,
        canvasHeight: Float,
        safeInsets: DockSafeInsets,
        edgeMargin: Float = DEFAULT_EDGE_MARGIN_DP,
        magneticThreshold: Float = DEFAULT_MAGNETIC_THRESHOLD_DP,
        topClearance: Float = DEFAULT_TOP_CLEARANCE_DP,
        bottomClearance: Float = DEFAULT_BOTTOM_CLEARANCE_DP
    ): DockPlacement {
        val b = expandedBounds(
            itemWidth, itemHeight, canvasWidth, canvasHeight,
            safeInsets,
            edgeMargin = if (isExpanded) edgeMargin else 0f,
            topClearance, bottomClearance
        )
        val clampedX = predictedX.coerceIn(b.minX, b.maxX)
        val clampedY = finalY.coerceIn(b.minY, b.maxY)
        val yFrac = if (b.maxY > b.minY) (clampedY - b.minY) / (b.maxY - b.minY) else 0.5f
        val nearestRight = nearestEdgeIsRight(clampedX, canvasWidth)

        if (!isExpanded) {
            return DockPlacement(
                isExpanded = false,
                dockedRight = nearestRight,
                isSnappedToEdge = true,
                xFraction = if (nearestRight) 1f else 0f,
                yFraction = yFrac
            )
        }

        val distLeft = clampedX - b.minX
        val distRight = b.maxX - clampedX
        if (distLeft <= magneticThreshold && distLeft <= distRight) {
            return DockPlacement(true, dockedRight = false, isSnappedToEdge = true, xFraction = 0f, yFraction = yFrac)
        }
        if (distRight <= magneticThreshold) {
            return DockPlacement(true, dockedRight = true, isSnappedToEdge = true, xFraction = 1f, yFraction = yFrac)
        }
        val xFrac = if (b.maxX > b.minX) (clampedX - b.minX) / (b.maxX - b.minX) else if (nearestRight) 1f else 0f
        return DockPlacement(true, dockedRight = nearestRight, isSnappedToEdge = false, xFraction = xFrac, yFraction = yFrac)
    }
}
