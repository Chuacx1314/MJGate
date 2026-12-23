package com.mjgate.model

object GeofenceUiMath {
    const val SLIDER_MAX = 34

    /**
     * Piecewise slider mapping:
     * - progress 0..18  -> 100..1000m (step 50m)
     * - progress 19..34 -> 1250..5000m (step 250m)
     */
    fun progressToMeters(progress: Int): Int {
        val p = progress.coerceIn(0, SLIDER_MAX)
        return if (p <= 18) 100 + p * 50 else 1000 + (p - 18) * 250
    }

    fun metersToProgress(meters: Int): Int {
        val m = GateDeviceProfile.clampGeofenceRadius(meters)
        return if (m <= 1000) {
            ((m - 100 + 25) / 50).coerceIn(0, 18)
        } else {
            (18 + (m - 1000 + 125) / 250).coerceIn(18, SLIDER_MAX)
        }
    }

    fun recommendedZoomForRadius(radiusM: Int): Double {
        val r = GateDeviceProfile.clampGeofenceRadius(radiusM)
        return when {
            r <= 150 -> 17.0
            r <= 300 -> 16.0
            r <= 600 -> 15.2
            r <= 1200 -> 14.3
            r <= 2500 -> 13.2
            else -> 12.3
        }
    }
}
