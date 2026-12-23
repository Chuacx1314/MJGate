package com.mjgate.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.data.AppPreferences
import com.mjgate.model.GateDeviceProfile
import com.mjgate.receiver.GateInternalTriggerReceiver
import com.mjgate.transport.GeoMath
import com.mjgate.transport.GeoZone
import com.mjgate.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Unified system-level floating gate ball & car-optimized proximity service.
 *
 * Modes (AppPreferences.floatingOverlayMode):
 * - OFF: stops service immediately.
 * - ALWAYS: permanently shows the draggable floating ball with zero BLE/Wi-Fi/GPS scans.
 * - PROXIMITY: hides completely outside range; continuously shows while in range (no cooldown);
 *   auto-hides after 2 consecutive out-of-range evaluations (debounce).
 *   Because this targets car head units, polling runs every 5s with active GPS updates (3s/10m).
 */
class ProximityService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val presenceTracker = ProximityPresenceTracker(hideAfterMisses = 2)

    private lateinit var app: MJGateApp
    private lateinit var overlay: FloatingGateOverlayController
    private var monitorJob: Job? = null
    private var wakeReceiverRegistered = false
    private var activeLocationListener: LocationListener? = null
    private var latestFix: Location? = null
    private var lastStartedMode: String = AppPreferences.OVERLAY_OFF

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    app.repo.getActiveDevice()?.let { app.router.invalidateProbes(it.id) }
                    if (app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_PROXIMITY) {
                        val src = app.prefs.floatingTriggerSource
                        if (src == AppPreferences.TRIGGER_ALL || src == AppPreferences.TRIGGER_BLE_WIFI) {
                            app.router.softAp.requestProximityScanIfDue(forceWakeBurst = true)
                        }
                        scope.launch { evaluateOnce() }
                    } else if (app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_ALWAYS) {
                        mainHandler.post { overlay.show(app.repo.getActiveDevice()) }
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app = application as MJGateApp
        overlay = FloatingGateOverlayController(
            context = this,
            prefs = app.prefs,
            onTriggerChannel = { ch -> triggerFromFloating(ch) }
        )
        ensureChannel()
        registerWakeReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true
        val mode = app.prefs.floatingOverlayMode
        if (mode == AppPreferences.OVERLAY_OFF) {
            startForegroundSafely(mode, fromBoot = true)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundSafely(mode, fromBoot)) {
            stopSelf()
            return START_NOT_STICKY
        }

        val dev = app.repo.getActiveDevice()
        if (intent?.action == ACTION_REFRESH || intent?.action == ACTION_PREVIEW_EXPAND) {
            val forcePreview = intent.action == ACTION_PREVIEW_EXPAND
            mainHandler.post {
                if (forcePreview && !overlay.isShowing()) {
                    overlay.show(dev)
                }
                if (overlay.isShowing()) {
                    overlay.updateProfile(dev)
                    overlay.applyExpandPreference(forcePreviewExpand = forcePreview)
                }
            }
        }

        if (mode != lastStartedMode || monitorJob?.isActive != true) {
            lastStartedMode = mode
            reconfigureMode(mode)
        } else if (mode == AppPreferences.OVERLAY_ALWAYS) {
            mainHandler.post { overlay.show(dev) }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post { overlay.onConfigurationChanged() }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        monitorJob = null
        stopActiveGpsUpdates()
        unregisterWakeReceiver()
        overlay.hide()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundSafely(mode: String, fromBoot: Boolean): Boolean {
        val notif = buildForegroundNotification(mode)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return try {
                startForeground(NOTIF_ID, notif)
                true
            } catch (_: Exception) {
                false
            }
        }

        val desiredType = computeApi34FgsType(mode, fromBoot)
        return try {
            startForeground(NOTIF_ID, notif, desiredType)
            true
        } catch (_: SecurityException) {
            try {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                true
            } catch (_: Exception) {
                false
            }
        } catch (_: IllegalStateException) {
            false
        }
    }

    private fun computeApi34FgsType(mode: String, fromBoot: Boolean): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0
        var mask = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        // On Android 15+, avoid requesting LOCATION/CONNECTED_DEVICE types from boot receivers or without runtime perms.
        if (!fromBoot && mode == AppPreferences.OVERLAY_PROXIMITY) {
            val source = app.prefs.floatingTriggerSource
            val wantsGps = source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_GPS
            val wantsBle = source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_BLE_WIFI
            if (wantsGps && hasLocationPermission()) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            if (wantsBle && hasBleScanPermission()) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
        }
        return mask
    }

    private fun reconfigureMode(mode: String) {
        monitorJob?.cancel()
        monitorJob = null
        stopActiveGpsUpdates()
        presenceTracker.reset()

        val dev = app.repo.getActiveDevice()
        when (mode) {
            AppPreferences.OVERLAY_ALWAYS -> {
                mainHandler.post { overlay.show(dev) }
            }
            AppPreferences.OVERLAY_PROXIMITY -> {
                mainHandler.post { overlay.hide() }
                val source = app.prefs.floatingTriggerSource
                if (source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_GPS) {
                    startActiveGpsUpdates()
                }
                monitorJob = scope.launch {
                    while (isActive) {
                        if (app.prefs.floatingOverlayMode != AppPreferences.OVERLAY_PROXIMITY) {
                            break
                        }
                        try {
                            evaluateOnce()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                        delay(POLL_INTERVAL_MS)
                    }
                }
            }
            else -> stopSelf()
        }
    }

    private suspend fun evaluateOnce() {
        val dev = app.repo.getActiveDevice() ?: run {
            applyPresence(false, null)
            return
        }
        val source = app.prefs.floatingTriggerSource
        var inRange = false

        // 1. GPS Geofence check (active fix + cached fix fallback)
        if (!inRange && (source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_GPS)) {
            inRange = checkGpsInRange(dev)
        }

        // 2. Home Wi-Fi / SoftAP check (connected SSID+BSSID + API-adaptive fresh nearby scan)
        if (!inRange && (source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_BLE_WIFI)) {
            val rules = dev.homeWifis
            val connected = app.router.softAp.currentWifiIdentity()
            if (connected != null && com.mjgate.transport.WifiProximityMatcher.matchesConnected(
                    rules = rules,
                    apSsid = dev.apSsid,
                    connectedSsid = connected.first,
                    connectedBssid = connected.second
                )
            ) {
                inRange = true
            } else {
                app.router.softAp.requestProximityScanIfDue(forceWakeBurst = false)
                if (app.router.softAp.hasFreshNearbyHomeWifi(rules, dev.apSsid)) {
                    inRange = true
                }
            }
        }

        // 3. BLE proximity scan (auto-skipped if car head unit has no BLE)
        if (!inRange && (source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_BLE_WIFI)) {
            if (app.router.ble.isHardwareSupported() &&
                app.router.ble.hasBlePermissions() &&
                app.router.ble.isAdapterEnabled()
            ) {
                val hit = app.router.ble.scanForDevice(dev.deviceId, 2000L)
                if (hit != null && hit.second >= app.prefs.proximityRssiThreshold) {
                    inRange = true
                }
            }
        }

        applyPresence(inRange, dev)
    }

    private fun checkGpsInRange(dev: GateDeviceProfile): Boolean {
        if (!dev.hasGateLocation() || !hasLocationPermission()) return false
        val fix = latestFix
        if (fix != null) {
            val age = GeoMath.normalizeFixAgeMs(System.currentTimeMillis(), fix.time)
            val acc = GeoMath.normalizeAccuracyM(fix.hasAccuracy(), fix.accuracy)
            val res = GeoMath.evaluateZone(
                phoneLat = fix.latitude,
                phoneLng = fix.longitude,
                accuracyM = acc,
                ageMs = age,
                gateLat = dev.gateLat,
                gateLng = dev.gateLng,
                radiusM = dev.geofenceRadiusM
            )
            if (res.zone == GeoZone.NEAR) return true
            if (res.zone == GeoZone.FAR) return false
        }
        return app.router.getLastGeoCheck(dev).zone == GeoZone.NEAR
    }

    private fun applyPresence(inRange: Boolean, dev: GateDeviceProfile?) {
        val shouldShow = presenceTracker.update(inRange)
        mainHandler.post {
            if (shouldShow) {
                if (overlay.canDrawOverlays()) {
                    overlay.show(dev)
                } else if (inRange && dev != null) {
                    showFallbackNotification(dev)
                }
            } else {
                overlay.hide()
                dismissFallbackNotification()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startActiveGpsUpdates() {
        if (!hasLocationPermission()) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        stopActiveGpsUpdates()

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                latestFix = location
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        activeLocationListener = listener

        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        for (p in providers) {
            try {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, GPS_MIN_TIME_MS, GPS_MIN_DISTANCE_M, listener, Looper.getMainLooper())
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun stopActiveGpsUpdates() {
        val listener = activeLocationListener ?: return
        activeLocationListener = null
        try {
            val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            lm?.removeUpdates(listener)
        } catch (_: Exception) {
        }
    }

    private fun triggerFromFloating(ch: Int) {
        val dev = app.repo.getActiveDevice() ?: run {
            mainHandler.post { overlay.showTriggerResult(false, "未绑定设备") }
            return
        }
        scope.launch {
            try {
                val res = app.router.executeCommand(
                    profile = dev,
                    cmd = "relay_trigger",
                    args = JSONObject().put("ch", ch),
                    allowSoftAp = true,
                    allowRemote = true
                )
                val label = if (ch == 1) dev.ch1Label else dev.ch2Label
                app.repo.setLastEventText("最近：悬浮球 · $label · ${res.link.shortCode} · ${res.latencyMs}ms")
                mainHandler.post {
                    overlay.showTriggerResult(true, "✓ $label · ${res.link.shortCode} ${res.latencyMs}ms")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mainHandler.post {
                    overlay.showTriggerResult(false, "失败：${e.message?.take(18) ?: "未连接"}")
                }
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_proximity),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_proximity_desc)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildForegroundNotification(mode: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = if (mode == AppPreferences.OVERLAY_ALWAYS) {
            "MJGate 悬浮按钮常驻中"
        } else {
            "MJGate 靠近自动浮现运行中"
        }
        val text = if (mode == AppPreferences.OVERLAY_ALWAYS) {
            "点按屏幕上悬浮球可快捷开关门"
        } else {
            "进入范围即自动浮现，离开后自动隐藏"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_gate_double)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .build()
    }

    private fun showFallbackNotification(dev: GateDeviceProfile) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val pi1 = PendingIntent.getBroadcast(
            this, 101,
            Intent(this, GateInternalTriggerReceiver::class.java).apply {
                action = GateInternalTriggerReceiver.ACTION_INTERNAL_TRIGGER
                putExtra(GateInternalTriggerReceiver.EXTRA_CHANNEL, 1)
                putExtra(GateInternalTriggerReceiver.EXTRA_SOURCE, "靠近通知")
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pi2 = PendingIntent.getBroadcast(
            this, 102,
            Intent(this, GateInternalTriggerReceiver::class.java).apply {
                action = GateInternalTriggerReceiver.ACTION_INTERNAL_TRIGGER
                putExtra(GateInternalTriggerReceiver.EXTRA_CHANNEL, 2)
                putExtra(GateInternalTriggerReceiver.EXTRA_SOURCE, "靠近通知")
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_gate_double)
            .setContentTitle("${dev.displayName}就在附近")
            .setContentText("未开悬浮窗权限，可点下方快捷触发")
            .setAutoCancel(true)
            .addAction(0, "开${dev.ch1Label}", pi1)
            .addAction(0, "开${dev.ch2Label}", pi2)
            .build()
        nm.notify(ALERT_NOTIF_ID, n)
    }

    private fun dismissFallbackNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(ALERT_NOTIF_ID)
        } catch (_: Exception) {
        }
    }

    private fun registerWakeReceiver() {
        if (wakeReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            ContextCompat.registerReceiver(this, wakeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            wakeReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterWakeReceiver() {
        if (!wakeReceiverRegistered) return
        wakeReceiverRegistered = false
        try {
            unregisterReceiver(wakeReceiver)
        } catch (_: Exception) {
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun hasBleScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            hasLocationPermission()
        }

    companion object {
        private const val CHANNEL_ID = "mjgate_proximity"
        private const val NOTIF_ID = 1001
        private const val ALERT_NOTIF_ID = 1002
        private const val POLL_INTERVAL_MS = 5000L
        private const val GPS_MIN_TIME_MS = 3000L
        private const val GPS_MIN_DISTANCE_M = 10f

        const val EXTRA_FROM_BOOT = "extra_from_boot"
        const val ACTION_REFRESH = "com.mjgate.service.ACTION_REFRESH_OVERLAY"
        const val ACTION_PREVIEW_EXPAND = "com.mjgate.service.ACTION_PREVIEW_EXPAND"

        fun start(context: Context, fromBoot: Boolean = false) {
            val intent = Intent(context, ProximityService::class.java).apply {
                putExtra(EXTRA_FROM_BOOT, fromBoot)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun previewExpandedIfActive(context: Context) {
            val prefs = AppPreferences.get(context)
            if (prefs.floatingOverlayMode == AppPreferences.OVERLAY_OFF) return
            val intent = Intent(context, ProximityService::class.java).apply {
                action = ACTION_PREVIEW_EXPAND
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
            }
        }

        fun refreshIfActive(context: Context) {
            val prefs = AppPreferences.get(context)
            if (prefs.floatingOverlayMode == AppPreferences.OVERLAY_OFF) return
            val intent = Intent(context, ProximityService::class.java).apply {
                action = ACTION_REFRESH
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ProximityService::class.java))
        }
    }
}
