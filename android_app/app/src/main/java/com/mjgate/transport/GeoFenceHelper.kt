package com.mjgate.transport

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import com.mjgate.model.GateDeviceProfile
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

enum class GeoZone {
    NEAR,
    FAR,
    UNKNOWN
}

data class GeoCheckResult(
    val zone: GeoZone,
    val distanceMeters: Double? = null,
    val accuracyMeters: Float? = null,
    val radiusMeters: Int = GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M,
    val note: String = ""
)

object GeoMath {
    private const val EARTH_RADIUS_M = 6_371_000.0
    const val MAX_FIX_AGE_MS = 5 * 60 * 1000L
    const val MAX_FIX_ACCURACY_M = 1000f
    const val MAX_CLOCK_SKEW_MS = 60_000L
    const val DEFAULT_UNKNOWN_ACCURACY_M = 50f

    /**
     * Some Android 6.0.1 car head unit GPS HALs return accuracy=0 when hasAccuracy() is false,
     * or have slight clock skew versus GPS time. Normalize safely without dropping valid fixes.
     */
    fun normalizeFixAgeMs(nowMs: Long, fixTimeMs: Long): Long? {
        if (fixTimeMs <= 0L) return null
        val raw = nowMs - fixTimeMs
        return when {
            raw in -MAX_CLOCK_SKEW_MS..0L -> 0L
            raw > 0L -> raw
            else -> null
        }
    }

    fun normalizeAccuracyM(hasAccuracy: Boolean, rawAccuracy: Float): Float {
        return if (!hasAccuracy || rawAccuracy.isNaN() || rawAccuracy <= 0f) DEFAULT_UNKNOWN_ACCURACY_M else rawAccuracy
    }

    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2.0).pow(2) +
            cos(rLat1) * cos(rLat2) * sin(dLng / 2.0).pow(2)
        return 2.0 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    fun roundCoord5(value: Double): Double = round(value * 100_000.0) / 100_000.0

    fun formatDistance(meters: Double): String = if (meters >= 1000.0) {
        String.format("%.1fkm", meters / 1000.0)
    } else {
        "${meters.toInt()}m"
    }

    fun evaluateZone(
        phoneLat: Double?,
        phoneLng: Double?,
        accuracyM: Float?,
        ageMs: Long?,
        gateLat: Double?,
        gateLng: Double?,
        radiusM: Int
    ): GeoCheckResult {
        val clampedRadius = GateDeviceProfile.clampGeofenceRadius(radiusM)
        if (gateLat == null || gateLng == null || gateLat !in -90.0..90.0 || gateLng !in -180.0..180.0) {
            return GeoCheckResult(GeoZone.UNKNOWN, radiusMeters = clampedRadius, note = "未设置门控位置")
        }
        if (phoneLat == null || phoneLng == null || phoneLat !in -90.0..90.0 || phoneLng !in -180.0..180.0) {
            return GeoCheckResult(GeoZone.UNKNOWN, radiusMeters = clampedRadius, note = "暂无缓存定位")
        }
        if (ageMs == null || ageMs < 0L || ageMs > MAX_FIX_AGE_MS) {
            return GeoCheckResult(GeoZone.UNKNOWN, radiusMeters = clampedRadius, note = "定位缓存已过期")
        }
        if (accuracyM == null || accuracyM <= 0f || accuracyM > MAX_FIX_ACCURACY_M) {
            return GeoCheckResult(GeoZone.UNKNOWN, accuracyMeters = accuracyM, radiusMeters = clampedRadius, note = "定位精度不足")
        }
        val dist = haversineMeters(phoneLat, phoneLng, gateLat, gateLng)
        val effectiveDist = max(0.0, dist - accuracyM.toDouble())
        return if (effectiveDist > clampedRadius.toDouble()) {
            GeoCheckResult(
                zone = GeoZone.FAR,
                distanceMeters = dist,
                accuracyMeters = accuracyM,
                radiusMeters = clampedRadius,
                note = "距约 ${formatDistance(dist)}（已短路本地）"
            )
        } else {
            GeoCheckResult(
                zone = GeoZone.NEAR,
                distanceMeters = dist,
                accuracyMeters = accuracyM,
                radiusMeters = clampedRadius,
                note = "距约 ${formatDistance(dist)}"
            )
        }
    }
}

/**
 * Zero Google Play Services native LocationManager helper:
 * - Routing evaluation strictly reads cached last-known fixes (<5ms, non-blocking).
 * - Admin capture performs a single fresh fix with timeout fallback.
 */
class GateLocationHelper(context: Context) {
    private val appContext = context.applicationContext
    private val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    @SuppressLint("MissingPermission")
    private fun getFreshestLastKnown(maxAgeMs: Long): Location? {
        if (!hasLocationPermission()) return null
        val manager = lm ?: return null
        val now = System.currentTimeMillis()
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        var best: Location? = null
        for (provider in providers) {
            val loc = try {
                if (manager.isProviderEnabled(provider) || provider == LocationManager.PASSIVE_PROVIDER) {
                    manager.getLastKnownLocation(provider)
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            } ?: continue
            val age = GeoMath.normalizeFixAgeMs(now, loc.time) ?: continue
            if (age > maxAgeMs) continue
            val acc = GeoMath.normalizeAccuracyM(loc.hasAccuracy(), loc.accuracy)
            if (acc > GeoMath.MAX_FIX_ACCURACY_M) continue
            if (best == null || loc.time > best.time) {
                best = loc
            } else if (loc.time == best.time) {
                val bestAcc = GeoMath.normalizeAccuracyM(best.hasAccuracy(), best.accuracy)
                if (acc < bestAcc) best = loc
            }
        }
        return best
    }

    fun getProviderSummary(): String {
        val manager = lm ?: return "无定位服务"
        val gps = isProviderOn(manager, LocationManager.GPS_PROVIDER)
        val net = isProviderOn(manager, LocationManager.NETWORK_PROVIDER)
        val parts = ArrayList<String>(2)
        if (gps) parts.add("GPS开")
        if (net) parts.add("网络定位开")
        return if (parts.isEmpty()) "系统定位开关未开" else parts.joinToString("/")
    }

    fun hasAnyProviderEnabled(): Boolean {
        val manager = lm ?: return false
        return isProviderOn(manager, LocationManager.GPS_PROVIDER) ||
            isProviderOn(manager, LocationManager.NETWORK_PROVIDER) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isProviderOn(manager, LocationManager.FUSED_PROVIDER))
    }

    fun getCachedLatLng(maxAgeMs: Long = 30 * 60 * 1000L): Pair<Double, Double>? {
        val fix = getFreshestLastKnown(maxAgeMs) ?: return null
        return GeoMath.roundCoord5(fix.latitude) to GeoMath.roundCoord5(fix.longitude)
    }

    fun evaluateCurrentZone(profile: GateDeviceProfile): GeoCheckResult {
        val radius = GateDeviceProfile.clampGeofenceRadius(profile.geofenceRadiusM)
        if (!profile.hasGateLocation()) {
            return GeoCheckResult(GeoZone.UNKNOWN, radiusMeters = radius, note = "未设置")
        }
        if (!hasLocationPermission()) {
            return GeoCheckResult(GeoZone.UNKNOWN, radiusMeters = radius, note = "未授予定位权限")
        }
        val fix = getFreshestLastKnown(GeoMath.MAX_FIX_AGE_MS)
            ?: return GeoCheckResult(GeoZone.UNKNOWN, radiusMeters = radius, note = "暂无近期定位")
        val age = GeoMath.normalizeFixAgeMs(System.currentTimeMillis(), fix.time) ?: 0L
        val acc = GeoMath.normalizeAccuracyM(fix.hasAccuracy(), fix.accuracy)
        return GeoMath.evaluateZone(
            phoneLat = fix.latitude,
            phoneLng = fix.longitude,
            accuracyM = acc,
            ageMs = age,
            gateLat = profile.gateLat,
            gateLng = profile.gateLng,
            radiusM = radius
        )
    }

    /**
     * Captures a single location fix (lat, lng, accuracyMeters) for saving gate coordinates.
     */
    @SuppressLint("MissingPermission")
    suspend fun captureGateLocation(timeoutMs: Long = 8000L): Triple<Double, Double, Int>? {
        if (!hasLocationPermission()) return null
        val manager = lm ?: return null
        val hasFine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && isProviderOn(manager, LocationManager.FUSED_PROVIDER)) {
                add(LocationManager.FUSED_PROVIDER)
            }
            if (hasFine && isProviderOn(manager, LocationManager.GPS_PROVIDER)) {
                add(LocationManager.GPS_PROVIDER)
            }
            if (isProviderOn(manager, LocationManager.NETWORK_PROVIDER)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
        }

        val live = if (providers.isNotEmpty()) {
            withTimeoutOrNull(timeoutMs) {
                requestFirstFixFromProviders(manager, providers)
            }
        } else {
            null
        }

        val resolved = live ?: getFreshestLastKnown(10 * 60 * 1000L) ?: return null
        val resolvedAcc = GeoMath.normalizeAccuracyM(resolved.hasAccuracy(), resolved.accuracy)
        return Triple(
            GeoMath.roundCoord5(resolved.latitude),
            GeoMath.roundCoord5(resolved.longitude),
            resolvedAcc.toInt().coerceAtLeast(1)
        )
    }

    private fun isProviderOn(manager: LocationManager, provider: String): Boolean = try {
        manager.isProviderEnabled(provider)
    } catch (_: Exception) {
        false
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFirstFixFromProviders(
        manager: LocationManager,
        providers: List<String>
    ): Location? = suspendCancellableCoroutine { cont ->
        val done = AtomicBoolean(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val signals = ArrayList<CancellationSignal>(providers.size)
            val exec = Executors.newSingleThreadExecutor()
            val pending = java.util.concurrent.atomic.AtomicInteger(providers.size)
            cont.invokeOnCancellation {
                signals.forEach { try { it.cancel() } catch (_: Exception) {} }
                exec.shutdown()
            }
            for (provider in providers) {
                val sig = CancellationSignal()
                signals.add(sig)
                try {
                    manager.getCurrentLocation(provider, sig, exec) { loc ->
                        if (loc != null && done.compareAndSet(false, true)) {
                            signals.forEach { if (it !== sig) try { it.cancel() } catch (_: Exception) {} }
                            exec.shutdown()
                            if (cont.isActive) cont.resume(loc)
                        } else if (pending.decrementAndGet() == 0 && done.compareAndSet(false, true)) {
                            exec.shutdown()
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                } catch (_: Exception) {
                    if (pending.decrementAndGet() == 0 && done.compareAndSet(false, true)) {
                        exec.shutdown()
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        } else {
            val listeners = ArrayList<LocationListener>(providers.size)
            var started = 0
            fun cleanup() {
                for (l in listeners) {
                    try { manager.removeUpdates(l) } catch (_: Exception) {}
                }
            }
            cont.invokeOnCancellation { cleanup() }
            for (provider in providers) {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (done.compareAndSet(false, true)) {
                            cleanup()
                            if (cont.isActive) cont.resume(location)
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                listeners.add(listener)
                try {
                    @Suppress("DEPRECATION")
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    started++
                } catch (_: Exception) {
                }
            }
            if (started == 0 && done.compareAndSet(false, true) && cont.isActive) {
                cont.resume(null)
            }
        }
    }
}
