package com.mjgate

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import com.mjgate.crypto.GateCrypto
import com.mjgate.data.AppPreferences
import com.mjgate.data.DeviceRepository
import com.mjgate.service.CarKeepAliveJobService
import com.mjgate.service.FytKeepAliveController
import com.mjgate.service.TopwayCarPowerHelper
import com.mjgate.transport.TransportRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/**
 * Dual-layer snapshot cache (in-memory + private internal cacheDir).
 * - Never writes to external storage / gallery and never logs raw device/stream identifiers.
 * - Bounds decoded/encoded bitmaps to <= 1280px so older x86 Android 6.0.1 head units stay safe from OOM.
 */
data class CachedSnapshot(
    val bitmap: Bitmap,
    val isRemote: Boolean,
    val fetchedAtMs: Long,
    val fromDisk: Boolean = false
)

class CameraSnapshotCache(context: Context) {
    private val appContext = context.applicationContext
    private val metaPrefs = appContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)
    private val snapDir = File(appContext.cacheDir, SNAP_DIR_NAME)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memory = ConcurrentHashMap<String, CachedSnapshot>()
    private val deviceKeys = ConcurrentHashMap<String, MutableSet<String>>()

    private fun rawKey(deviceId: String, streamName: String): String = "$deviceId|$streamName"

    private fun hashedFileName(deviceId: String, streamName: String): String =
        cacheKeyHash(deviceId, streamName) + ".jpg"

    private fun trackKey(deviceId: String, hash: String) {
        val set = deviceKeys.getOrPut(deviceId) {
            Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        }
        set.add(hash)
        val stored = metaPrefs.getStringSet(KEY_DEV_INDEX_PREFIX + deviceId, emptySet()) ?: emptySet()
        if (hash !in stored) {
            val copy = HashSet<String>(stored).apply { add(hash) }
            metaPrefs.edit().putStringSet(KEY_DEV_INDEX_PREFIX + deviceId, copy).apply()
        }
    }

    fun getMemory(deviceId: String, streamName: String): CachedSnapshot? {
        val k = rawKey(deviceId, streamName)
        val snap = memory[k] ?: return null
        return if (snap.bitmap.isRecycled) {
            memory.remove(k)
            null
        } else {
            snap
        }
    }

    fun loadDisk(deviceId: String, streamName: String): CachedSnapshot? {
        val hash = cacheKeyHash(deviceId, streamName)
        val file = File(snapDir, "$hash.jpg")
        if (!file.exists() || file.length() <= 0L) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_EDGE_PX)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val isRemote = metaPrefs.getBoolean(KEY_META_REMOTE + hash, false)
            val fetchedAt = metaPrefs.getLong(KEY_META_TS + hash, file.lastModified())
            CachedSnapshot(bmp, isRemote, fetchedAt, fromDisk = true)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    fun put(deviceId: String, streamName: String, bitmap: Bitmap, isRemote: Boolean) {
        val now = System.currentTimeMillis()
        val k = rawKey(deviceId, streamName)
        memory[k] = CachedSnapshot(bitmap, isRemote, now, fromDisk = false)
        val hash = cacheKeyHash(deviceId, streamName)
        trackKey(deviceId, hash)
        metaPrefs.edit()
            .putBoolean(KEY_META_REMOTE + hash, isRemote)
            .putLong(KEY_META_TS + hash, now)
            .apply()

        ioScope.launch {
            try {
                if (!snapDir.exists()) snapDir.mkdirs()
                val scaled = scaleDownIfNeeded(bitmap, MAX_EDGE_PX)
                val target = File(snapDir, "$hash.jpg")
                val tmp = File(snapDir, "$hash.tmp")
                FileOutputStream(tmp).use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    out.flush()
                }
                if (tmp.exists() && tmp.length() > 0L) {
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)
                }
                if (scaled !== bitmap && !scaled.isRecycled) {
                    scaled.recycle()
                }
            } catch (_: Exception) {
            }
        }
    }

    fun clearMemory() {
        memory.clear()
    }

    fun clearDevice(deviceId: String) {
        val prefix = "$deviceId|"
        val it = memory.entries.iterator()
        while (it.hasNext()) {
            if (it.next().key.startsWith(prefix)) it.remove()
        }
        val hashes = HashSet<String>()
        deviceKeys.remove(deviceId)?.let { hashes.addAll(it) }
        metaPrefs.getStringSet(KEY_DEV_INDEX_PREFIX + deviceId, emptySet())?.let { hashes.addAll(it) }
        val editor = metaPrefs.edit()
        editor.remove(KEY_DEV_INDEX_PREFIX + deviceId)
        for (hash in hashes) {
            editor.remove(KEY_META_REMOTE + hash)
            editor.remove(KEY_META_TS + hash)
            try {
                File(snapDir, "$hash.jpg").delete()
                File(snapDir, "$hash.tmp").delete()
            } catch (_: Exception) {
            }
        }
        editor.apply()
    }

    private fun scaleDownIfNeeded(src: Bitmap, maxEdge: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = max(w, h)
        if (longest <= maxEdge || w <= 0 || h <= 0) return src
        val ratio = maxEdge.toFloat() / longest.toFloat()
        val dstW = (w * ratio).toInt().coerceAtLeast(1)
        val dstH = (h * ratio).toInt().coerceAtLeast(1)
        return try {
            Bitmap.createScaledBitmap(src, dstW, dstH, true)
        } catch (_: Exception) {
            src
        }
    }

    companion object {
        private const val META_PREFS = "mjgate_snap_meta"
        private const val SNAP_DIR_NAME = "cam_snaps"
        private const val KEY_META_REMOTE = "r_"
        private const val KEY_META_TS = "t_"
        private const val KEY_DEV_INDEX_PREFIX = "idx_"
        const val MAX_EDGE_PX = 1280
        private const val JPEG_QUALITY = 82

        fun cacheKeyHash(deviceId: String, streamName: String): String {
            val raw = "${deviceId.trim()}|${streamName.trim()}".toByteArray(Charsets.UTF_8)
            return GateCrypto.sha256Hex(raw).take(24)
        }

        fun computeSampleSize(width: Int, height: Int, maxEdge: Int = MAX_EDGE_PX): Int {
            val longest = max(width, height)
            if (longest <= maxEdge || maxEdge <= 0) return 1
            var sample = 1
            while ((longest / sample) > maxEdge) {
                sample *= 2
            }
            return sample
        }
    }
}

class MJGateApp : Application() {
    lateinit var repo: DeviceRepository
        private set
    lateinit var prefs: AppPreferences
        private set
    lateinit var router: TransportRouter
        private set
    lateinit var snapshotCache: CameraSnapshotCache
        private set
    lateinit var cameraSession: com.mjgate.ui.SharedCameraSession
        private set
    val authPolicy = com.mjgate.util.SensitiveAuthGatePolicy()

    private var aliveActivities = 0
    private var startedActivities = 0
    private var suppressBgLockCount = 0

    fun suppressNextBackgroundLock() {
        suppressBgLockCount++
    }

    override fun onCreate() {
        super.onCreate()
        com.mjgate.util.AppEventLog.init(this)
        repo = DeviceRepository.get(this)
        prefs = AppPreferences.get(this)
        router = TransportRouter(this)
        snapshotCache = CameraSnapshotCache(this)
        cameraSession = com.mjgate.ui.SharedCameraSession()

        FytKeepAliveController.sync(this, prefs)
        authPolicy.initForAppLock(prefs.appLockEnabled)
        router.ble.setWarmReuseEnabled(prefs.carModeEnabled && prefs.carBleWarmReuse)
        router.ble.setTopwayQuirkEnabled(TopwayCarPowerHelper.isTopwayServiceInstalled(this))
        if (prefs.carModeEnabled && prefs.floatingOverlayMode != AppPreferences.OVERLAY_OFF) {
            CarKeepAliveJobService.schedule(this)
        } else {
            CarKeepAliveJobService.cancel(this)
        }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                aliveActivities++
            }

            override fun onActivityStarted(activity: Activity) {
                startedActivities++
                val isAuthScreen = activity is com.mjgate.ui.AppLockActivity ||
                    activity is com.mjgate.ui.DeviceCredentialConfirmActivity
                if (!isAuthScreen && authPolicy.shouldRequireAppLock(prefs.appLockEnabled)) {
                    val lockIntent = android.content.Intent(activity, com.mjgate.ui.AppLockActivity::class.java).apply {
                        addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    activity.startActivity(lockIntent)
                }
            }

            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0 && !activity.isChangingConfigurations) {
                    if (suppressBgLockCount > 0) {
                        suppressBgLockCount--
                    } else {
                        authPolicy.invalidateOnBackground(prefs.appLockEnabled)
                    }
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}

            override fun onActivityDestroyed(activity: Activity) {
                aliveActivities = (aliveActivities - 1).coerceAtLeast(0)
                if (aliveActivities == 0 && activity.isFinishing) {
                    val keepSoftApForCarOverlay = prefs.carModeEnabled &&
                        prefs.floatingOverlayMode != AppPreferences.OVERLAY_OFF
                    if (!keepSoftApForCarOverlay) {
                        router.softAp.disconnectActive()
                    }
                }
            }
        })
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            if (::snapshotCache.isInitialized) {
                snapshotCache.clearMemory()
            }
            if (::cameraSession.isInitialized) {
                cameraSession.clearTransitionFrame()
            }
        }
    }
}
