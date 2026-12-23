package com.mjgate.service

/**
 * Pure-Kotlin presence debouncer for car-optimized proximity floating button (no cooldown):
 * - Immediately shows when in range (first match).
 * - Stays continuously visible while in range.
 * - Hides only after [hideAfterMisses] consecutive out-of-range evaluations to avoid flicker.
 */
class ProximityPresenceTracker(
    private val hideAfterMisses: Int = 2
) {
    private var visible: Boolean = false
    private var consecutiveMisses: Int = 0

    fun isVisible(): Boolean = visible

    /**
     * Returns updated visibility state after one proximity evaluation.
     */
    fun update(inRange: Boolean): Boolean {
        if (inRange) {
            consecutiveMisses = 0
            visible = true
        } else if (visible) {
            consecutiveMisses++
            if (consecutiveMisses >= hideAfterMisses.coerceAtLeast(1)) {
                visible = false
                consecutiveMisses = 0
            }
        }
        return visible
    }

    fun reset() {
        visible = false
        consecutiveMisses = 0
    }
}
