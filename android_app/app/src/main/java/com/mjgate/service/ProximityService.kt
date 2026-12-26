package com.mjgate.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mjgate.MJGateApp
import com.mjgate.R
import com.mjgate.data.AppPreferences
import com.mjgate.model.GateDeviceProfile
import com.mjgate.receiver.GateInternalTriggerReceiver
import com.mjgate.transport.GeoMath
import com.mjgate.transport.GeoZone
import com.mjgate.transport.WifiProximityMatcher
import com.mjgate.ui.DiagnosticsActivity
import com.mjgate.ui.MainActivity
import com.mjgate.util.AppEventLog
import com.mjgate.util.ErrorMessageFormatter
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
 * - OFF: stops service immediately and cancels watchdog/alarms.
 * - ALWAYS: permanently shows the floating ball/Dynamic Island with zero BLE/Wi-Fi/GPS scans.
 * - PROXIMITY: hides outside range, shows immediately in range, hides after 2 consecutive misses.
 *
 * Car-mode anti-kill & ACC power lifecycle (strictly gated on carModeEnabled == true):
 * - Persistent non-clearable silent notification with CH1/CH2 quick-trigger actions.
 * - onTaskRemoved() 2s AlarmManager restart + 15-min JobScheduler watchdog.
 * - FYT com.syu.ms AIDL (U_ACC_ON / U_ARM_SLEEP_WAKEUP) + sys.sleep + broadcasts:
 *   stops scans & closes warm BLE on ACC OFF / sleep; waits for Wi-Fi/BT/GPS readiness (+4s fallback) on wake.
 * - RF coexistence via RfScanCoordinator (staggers BLE vs Wi-Fi startScan() and pauses during command TX).
 */
class ProximityService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val presenceTracker = ProximityPresenceTracker(hideAfterMisses = 2)

    private lateinit var app: MJGateApp
    private lateinit var overlay: FloatingGateOverlayController
    private var powerState = CarPowerStateMachine(isFytMode = false)
    private var syuBridge: SyuCarPowerBridge? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val reverseEdgeTracker = ReverseStateEdgeTracker()
    private var expandedBeforeReverse: Boolean? = null
    private var prevGeoState: FunnelGeoState = FunnelGeoState.UNKNOWN
    @Volatile
    private var lastContinuousBleHitElapsedMs: Long = Long.MIN_VALUE / 4
    private var lastLegacyBleScanElapsedMs: Long = Long.MIN_VALUE / 4
    private var lastPresenceLogKey: String = ""

    private var monitorJob: Job? = null
    private var systemReceiverRegistered = false
    private var fytReceiverRegistered = false
    private var topwayReceiverRegistered = false
    private var activeLocationListener: LocationListener? = null
    private var latestFix: Location? = null
    private var lastStartedMode: String = AppPreferences.OVERLAY_OFF
    private var lastCarModeFlag: Boolean = false
    private var scanTickIndex: Int = 0
    private var explicitStopRequested = false
    private val floatingInFlightChannels = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<Int, Boolean>()
    )

    private val readinessFallbackRunnable = Runnable {
        if (powerState.onPeripheralReady()) {
            onResumedForScanning(wakeBurst = true)
        }
    }

    private val bleWakeRunnable = Runnable {
        if (!powerState.isSleeping) {
            handlePeripheralReady(forceBurst = false)
        }
    }

    private val topwayPowerRecheckRunnable = Runnable {
        if (powerState.isTopwayMode && powerState.isSleeping && powerState.screenOn) {
            AppEventLog.record("PWR", "亮屏休眠兜底复核 GET_POWER (${powerState.statusSummary()})")
            TopwayCarPowerHelper.requestPowerSync(this)
        }
    }

    private val reverseRepinRunnable = Runnable {
        if (app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_OFF ||
            !overlay.isShowing() ||
            powerState.isSleeping
        ) {
            return@Runnable
        }
        val shouldCollapse = app.prefs.floatingCollapseOnReverse
        if (shouldCollapse && expandedBeforeReverse == null) {
            expandedBeforeReverse = overlay.isExpanded()
        }
        overlay.repinToTop(collapseToBall = shouldCollapse)
    }

    private val reverseExitRunnable = Runnable {
        val shouldRestore = expandedBeforeReverse == true
        expandedBeforeReverse = null
        if (shouldRestore &&
            app.prefs.floatingOverlayMode != AppPreferences.OVERLAY_OFF &&
            overlay.isShowing() &&
            !powerState.isSleeping &&
            !overlay.isExpanded()
        ) {
            overlay.setExpandedFromExternal(true, animate = true)
        }
    }

    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> {
                    if (app.prefs.carModeEnabled) {
                        val changed = if (powerState.isCarHardwarePowerMode) {
                            powerState.onAccChanged(false, SystemClock.elapsedRealtime())
                        } else {
                            powerState.onScreenChanged(false, SystemClock.elapsedRealtime())
                        }
                        if (changed) applyPowerTransition(sleeping = true)
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    if (app.prefs.carModeEnabled) {
                        val changed = powerState.onScreenChanged(false, SystemClock.elapsedRealtime())
                        if (changed) applyPowerTransition(sleeping = true)
                    }
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    val changed = powerState.onScreenChanged(true, SystemClock.elapsedRealtime())
                    app.router.softAp.resetHomeWifiNudgeBackoff()
                    if (powerState.isTopwayMode) {
                        AppEventLog.record("PWR", "亮屏 ${intent.action} -> GET_POWER (${powerState.statusSummary()})")
                        TopwayCarPowerHelper.requestPowerSync(this@ProximityService)
                        mainHandler.removeCallbacks(topwayPowerRecheckRunnable)
                        if (powerState.isSleeping) {
                            mainHandler.postDelayed(topwayPowerRecheckRunnable, 1000L)
                        }
                    }
                    if (changed && !powerState.isSleeping) {
                        applyPowerTransition(sleeping = false)
                    } else if (!powerState.isSleeping) {
                        handlePeripheralReady(forceBurst = true)
                    }
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                        app.router.ble.stopContinuousPresenceListener("bt_off")
                    } else if (state == BluetoothAdapter.STATE_ON) {
                        com.mjgate.transport.BleScanFallbackPolicy.reset()
                        mainHandler.removeCallbacks(bleWakeRunnable)
                        if (powerState.isTopwayMode) {
                            // Topway v85 disables BT on sleep and does not re-enable it itself;
                            // wait briefly after STATE_ON so the BT stack stabilizes before scanning.
                            mainHandler.postDelayed(bleWakeRunnable, TopwayCarPowerHelper.BLE_STATE_ON_DELAY_MS)
                        } else {
                            handlePeripheralReady(forceBurst = false)
                        }
                    }
                }
                WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> {
                    // Zero-quota passive Wi-Fi scan result ingestion
                    if (app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_PROXIMITY &&
                        !powerState.isSleeping
                    ) {
                        val dev = app.repo.getActiveDevice()
                        if (dev != null && app.router.softAp.hasFreshNearbyHomeWifi(dev.homeWifis, dev.apSsid)) {
                            AppEventLog.record("WIFI", "零配额被动扫描命中家庭 Wi-Fi")
                        }
                        scope.launch { evaluateOnce() }
                    }
                }
                LocationManager.PROVIDERS_CHANGED_ACTION -> {
                    if (app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_PROXIMITY &&
                        !powerState.isSleeping
                    ) {
                        val src = app.prefs.floatingTriggerSource
                        if (src == AppPreferences.TRIGGER_ALL || src == AppPreferences.TRIGGER_GPS) {
                            startActiveGpsUpdates()
                        }
                        handlePeripheralReady(forceBurst = false)
                    }
                }
            }
        }
    }

    private val fytBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = SystemClock.elapsedRealtime()
            when (intent.action) {
                SyuCarPowerBridge.ACTION_FYT_ACCOFF,
                SyuCarPowerBridge.ACTION_GLSX_ACCOFF -> {
                    if (powerState.onAccChanged(false, now)) applyPowerTransition(sleeping = true)
                }
                SyuCarPowerBridge.ACTION_FYT_ACCON,
                SyuCarPowerBridge.ACTION_GLSX_ACCON -> {
                    if (powerState.onAccChanged(true, now)) applyPowerTransition(sleeping = false)
                }
                SyuCarPowerBridge.ACTION_SLEEP_IN -> {
                    if (powerState.onArmWakeChanged(false, now)) applyPowerTransition(sleeping = true)
                }
                SyuCarPowerBridge.ACTION_SLEEP_OUT -> {
                    if (powerState.onArmWakeChanged(true, now)) applyPowerTransition(sleeping = false)
                }
                SyuCarPowerBridge.ACTION_SYU_CMD -> {
                    val accVal = intent.extras?.getInt(SyuCarPowerBridge.EXTRA_CMD_ACC, -1)
                        ?: intent.getIntExtra(SyuCarPowerBridge.EXTRA_CMD_ACC, -1)
                    if (accVal == 0 || accVal == 1) {
                        if (powerState.onAccChanged(accVal == 1, now)) {
                            applyPowerTransition(sleeping = accVal == 0)
                        }
                    }
                }
            }
        }
    }

    private val topwayBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = SystemClock.elapsedRealtime()
            when (intent.action) {
                TopwayCarPowerHelper.ACTION_ACC_ON -> {
                    val changed = powerState.onAccChanged(true, now)
                    AppEventLog.record("PWR", "TW ACC_ON changed=$changed (${powerState.statusSummary()})")
                    if (changed) applyPowerTransition(sleeping = powerState.isSleeping)
                }
                TopwayCarPowerHelper.ACTION_ACC_OFF -> {
                    val changed = powerState.onAccChanged(false, now)
                    AppEventLog.record("PWR", "TW ACC_OFF changed=$changed (${powerState.statusSummary()})")
                    if (changed) applyPowerTransition(sleeping = true)
                }
                TopwayCarPowerHelper.ACTION_DO_WAKEUP -> {
                    val changed = powerState.onArmWakeChanged(true, now)
                    AppEventLog.record("PWR", "TW DO_WAKEUP changed=$changed (${powerState.statusSummary()})")
                    if (changed) applyPowerTransition(sleeping = powerState.isSleeping)
                }
                TopwayCarPowerHelper.ACTION_DO_SLEEP,
                TopwayCarPowerHelper.ACTION_DO_SHUTDOWN -> {
                    val changed = powerState.onArmWakeChanged(false, now)
                    AppEventLog.record("PWR", "TW ${intent.action?.substringAfterLast('.')} changed=$changed (${powerState.statusSummary()})")
                    if (changed) applyPowerTransition(sleeping = true)
                }
                TopwayCarPowerHelper.ACTION_ZLINK_POWER_OFF -> {
                    // Never let spurious ZLINK_POWER_OFF alone latch Topway armAwake=false / accOn=false
                    AppEventLog.record("PWR", "TW ZLINK_POWER_OFF (ignored as lock-in sleep, ${powerState.statusSummary()})")
                }
                TopwayCarPowerHelper.ACTION_DO_MUTE,
                TopwayCarPowerHelper.ACTION_DO_UNMUTE -> {
                    val hasExtra = intent.hasExtra(TopwayCarPowerHelper.EXTRA_REVERSE)
                    val rawVal = intent.getIntExtra(TopwayCarPowerHelper.EXTRA_REVERSE, 0)
                    val reverseActive = TopwayCarPowerHelper.parseReverseExtra(intent.action, hasExtra, rawVal)
                        ?: return
                    when (reverseEdgeTracker.transition(reverseActive)) {
                        ReverseEdge.ENTERED -> {
                            mainHandler.removeCallbacks(reverseExitRunnable)
                            mainHandler.removeCallbacks(reverseRepinRunnable)
                            mainHandler.postDelayed(reverseRepinRunnable, TopwayCarPowerHelper.REVERSE_REPIN_DELAY_MS)
                        }
                        ReverseEdge.EXITED -> {
                            mainHandler.removeCallbacks(reverseRepinRunnable)
                            mainHandler.removeCallbacks(reverseExitRunnable)
                            if (expandedBeforeReverse != null) {
                                mainHandler.postDelayed(
                                    reverseExitRunnable,
                                    TopwayCarPowerHelper.REVERSE_RESTORE_DELAY_MS
                                )
                            }
                        }
                        ReverseEdge.NONE -> Unit
                    }
                }
                TopwayCarPowerHelper.ACTION_NET_WK -> {
                    if (!powerState.isSleeping) {
                        handlePeripheralReady(forceBurst = false)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true
        app = application as MJGateApp
        overlay = FloatingGateOverlayController(
            context = this,
            prefs = app.prefs,
            onTriggerChannel = { ch -> triggerFromFloating(ch) },
            onStatusClick = {
                try {
                    startActivity(
                        Intent(this, DiagnosticsActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                    )
                } catch (_: Exception) {
                }
            }
        )
        ensureChannels()
        registerSystemReceiver()
        registerNetworkCallback()
        rebindPowerLifecycle(app.prefs.carModeEnabled)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true
        val mode = app.prefs.floatingOverlayMode
        if (mode == AppPreferences.OVERLAY_OFF) {
            explicitStopRequested = true
            cancelWatchdogAlarm(this)
            CarKeepAliveJobService.cancel(this)
            startForegroundSafely(mode, fromBoot = true)
            stopSelf()
            return START_NOT_STICKY
        }

        explicitStopRequested = false
        val carMode = app.prefs.carModeEnabled
        if (carMode != lastCarModeFlag) {
            rebindPowerLifecycle(carMode)
        }
        FytKeepAliveController.sync(this, app.prefs)
        if (carMode) {
            CarKeepAliveJobService.schedule(this)
        } else {
            cancelWatchdogAlarm(this)
            CarKeepAliveJobService.cancel(this)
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
            updateForegroundNotification(mode)
        }

        if (mode != lastStartedMode || monitorJob?.isActive != true) {
            lastStartedMode = mode
            reconfigureMode(mode)
        } else if (mode == AppPreferences.OVERLAY_ALWAYS) {
            mainHandler.post { overlay.show(dev) }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!explicitStopRequested &&
            app.prefs.carModeEnabled &&
            app.prefs.floatingOverlayMode != AppPreferences.OVERLAY_OFF
        ) {
            scheduleWatchdogAlarm(this, WATCHDOG_RESTART_DELAY_MS)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post { overlay.onConfigurationChanged() }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(readinessFallbackRunnable)
        mainHandler.removeCallbacks(bleWakeRunnable)
        mainHandler.removeCallbacks(topwayPowerRecheckRunnable)
        mainHandler.removeCallbacks(reverseRepinRunnable)
        mainHandler.removeCallbacks(reverseExitRunnable)
        expandedBeforeReverse = null
        monitorJob?.cancel()
        monitorJob = null
        stopActiveGpsUpdates()
        app.router.ble.stopContinuousPresenceListener("destroy")
        app.router.ble.closeWarmSession()
        unregisterNetworkCallback()
        unregisterSystemReceiver()
        unregisterFytReceiver()
        unregisterTopwayReceiver()
        syuBridge?.unbind()
        syuBridge = null
        overlay.hide(animated = false)
        scope.cancel()
        isRunning = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun rebindPowerLifecycle(carMode: Boolean) {
        lastCarModeFlag = carMode
        mainHandler.removeCallbacks(readinessFallbackRunnable)
        mainHandler.removeCallbacks(bleWakeRunnable)
        mainHandler.removeCallbacks(reverseRepinRunnable)
        mainHandler.removeCallbacks(reverseExitRunnable)
        expandedBeforeReverse = null
        reverseEdgeTracker.reset()
        unregisterFytReceiver()
        unregisterTopwayReceiver()
        syuBridge?.unbind()
        syuBridge = null

        val fytMode = carMode && FytKeepAliveController.isSyuMsInstalled(this)
        val topwayMode = carMode && !fytMode && TopwayCarPowerHelper.isTopwayServiceInstalled(this)
        powerState = CarPowerStateMachine(isFytMode = fytMode, isTopwayMode = topwayMode)
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val screenCurrentlyOn = try {
            pm?.isInteractive ?: true
        } catch (_: Exception) {
            true
        }
        powerState.onScreenChanged(screenCurrentlyOn, SystemClock.elapsedRealtime())
        if (fytMode) {
            powerState.initializeFromSysSleep(SyuCarPowerBridge.readSysSleep())
            registerFytReceiver()
            syuBridge = SyuCarPowerBridge(
                context = this,
                onAccChanged = { on ->
                    mainHandler.post {
                        if (powerState.onAccChanged(on, SystemClock.elapsedRealtime())) {
                            applyPowerTransition(sleeping = powerState.isSleeping)
                        }
                    }
                },
                onArmWakeChanged = { awake ->
                    mainHandler.post {
                        if (powerState.onArmWakeChanged(awake, SystemClock.elapsedRealtime())) {
                            applyPowerTransition(sleeping = powerState.isSleeping)
                        }
                    }
                }
            ).also { it.bind() }
        } else if (topwayMode) {
            registerTopwayReceiver()
            TopwayCarPowerHelper.requestInitialSync(this)
        }
    }

    private fun onExternalSleepSignal(action: String?) {
        if (!app.prefs.carModeEnabled) return
        val now = SystemClock.elapsedRealtime()
        val changed = when (action) {
            SyuCarPowerBridge.ACTION_FYT_ACCOFF,
            SyuCarPowerBridge.ACTION_GLSX_ACCOFF,
            TopwayCarPowerHelper.ACTION_ACC_OFF -> powerState.onAccChanged(false, now)

            TopwayCarPowerHelper.ACTION_ZLINK_POWER_OFF -> {
                if (powerState.isTopwayMode) {
                    AppEventLog.record("PWR", "外部 ZLINK_POWER_OFF (Topway 忽略防误锁死)")
                    false
                } else {
                    powerState.onArmWakeChanged(false, now)
                }
            }

            SyuCarPowerBridge.ACTION_SLEEP_IN,
            TopwayCarPowerHelper.ACTION_DO_SLEEP,
            TopwayCarPowerHelper.ACTION_DO_SHUTDOWN -> powerState.onArmWakeChanged(false, now)

            else -> if (powerState.isCarHardwarePowerMode) {
                powerState.onArmWakeChanged(false, now)
            } else {
                powerState.onScreenChanged(false, now)
            }
        }
        AppEventLog.record("PWR", "onExternalSleep action=${action?.substringAfterLast('.') ?: "null"} changed=$changed (${powerState.statusSummary()})")
        if (changed) applyPowerTransition(sleeping = powerState.isSleeping)
    }

    private fun applyPowerTransition(sleeping: Boolean) {
        val mode = app.prefs.floatingOverlayMode
        if (mode == AppPreferences.OVERLAY_OFF) return

        mainHandler.removeCallbacks(readinessFallbackRunnable)
        mainHandler.removeCallbacks(bleWakeRunnable)
        mainHandler.removeCallbacks(topwayPowerRecheckRunnable)
        mainHandler.removeCallbacks(reverseRepinRunnable)
        mainHandler.removeCallbacks(reverseExitRunnable)
        AppEventLog.record("PWR", "applyPowerTransition sleeping=$sleeping (${powerState.statusSummary()})")
        if (sleeping) {
            expandedBeforeReverse = null
            reverseEdgeTracker.reset()
            monitorJob?.cancel()
            monitorJob = null
            stopActiveGpsUpdates()
            app.router.ble.stopContinuousPresenceListener("sleep")
            app.router.ble.closeWarmSession()
            if (app.prefs.carModeEnabled) {
                // Release any bound SoftAP network before MCU cuts power on sleep timeout.
                app.router.softAp.disconnectActive()
            }
            if (mode == AppPreferences.OVERLAY_PROXIMITY) {
                // Persist "last parked at home" instead of wiping visibility so waking at home
                // keeps the Dynamic Island steady during Wi-Fi reconnection.
                app.prefs.lastProximityInRange = presenceTracker.isVisible()
            }
            updateForegroundNotification(mode)
            return
        }

        // Transitioned from sleep -> awake
        app.router.softAp.resetHomeWifiNudgeBackoff()
        app.repo.getActiveDevice()?.let { app.router.invalidateProbes(it.id) }
        val dev = app.repo.getActiveDevice()
        if (mode == AppPreferences.OVERLAY_ALWAYS) {
            mainHandler.post { overlay.show(dev, animated = true) }
            updateForegroundNotification(mode)
            return
        }

        if (mode == AppPreferences.OVERLAY_PROXIMITY) {
            val nowElapsed = SystemClock.elapsedRealtime()
            if (!presenceTracker.isVisible() && app.prefs.lastProximityInRange) {
                presenceTracker.initFromPersistedHome(true, nowElapsed, startGrace = true)
            } else {
                presenceTracker.beginWakeGrace(nowElapsed)
            }
            if (presenceTracker.isVisible()) {
                mainHandler.post { overlay.show(dev, animated = true) }
            }
        }

        val src = app.prefs.floatingTriggerSource
        if (src == AppPreferences.TRIGGER_ALL || src == AppPreferences.TRIGGER_GPS) {
            startActiveGpsUpdates()
        }
        if (powerState.waitingReadiness) {
            updateForegroundNotification(mode)
            mainHandler.postDelayed(readinessFallbackRunnable, CarPowerStateMachine.READINESS_FALLBACK_MS)
        } else {
            onResumedForScanning(wakeBurst = true)
        }
    }

    private fun handlePeripheralReady(forceBurst: Boolean) {
        val mode = app.prefs.floatingOverlayMode
        if (mode == AppPreferences.OVERLAY_OFF || powerState.isSleeping) return
        val clearedWait = powerState.onPeripheralReady()
        if (clearedWait) {
            mainHandler.removeCallbacks(readinessFallbackRunnable)
            onResumedForScanning(wakeBurst = true)
            return
        }
        if (mode == AppPreferences.OVERLAY_ALWAYS) {
            mainHandler.post { overlay.show(app.repo.getActiveDevice()) }
            return
        }
        app.repo.getActiveDevice()?.let { app.router.invalidateProbes(it.id) }
        if (forceBurst || clearedWait) {
            val src = app.prefs.floatingTriggerSource
            if ((src == AppPreferences.TRIGGER_ALL || src == AppPreferences.TRIGGER_BLE_WIFI) &&
                RfScanCoordinator.canStartWifiScan()
            ) {
                RfScanCoordinator.markWifiScanStarted()
                app.router.softAp.requestProximityScanIfDue(forceWakeBurst = true)
            }
        }
        scope.launch { evaluateOnce() }
    }

    private fun onResumedForScanning(wakeBurst: Boolean) {
        val mode = app.prefs.floatingOverlayMode
        if (mode != AppPreferences.OVERLAY_PROXIMITY || powerState.isSleeping) return
        updateForegroundNotification(mode)
        app.repo.getActiveDevice()?.let { app.router.invalidateProbes(it.id) }
        val src = app.prefs.floatingTriggerSource
        if (src == AppPreferences.TRIGGER_ALL || src == AppPreferences.TRIGGER_GPS) {
            startActiveGpsUpdates()
        }
        if (wakeBurst &&
            (src == AppPreferences.TRIGGER_ALL || src == AppPreferences.TRIGGER_BLE_WIFI) &&
            RfScanCoordinator.canStartWifiScan()
        ) {
            RfScanCoordinator.markWifiScanStarted()
            app.router.softAp.requestProximityScanIfDue(forceWakeBurst = true)
        }
        startMonitorLoop()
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
        mainHandler.removeCallbacks(readinessFallbackRunnable)
        monitorJob?.cancel()
        monitorJob = null
        stopActiveGpsUpdates()
        app.router.ble.stopContinuousPresenceListener("reconfigure")
        prevGeoState = FunnelGeoState.UNKNOWN
        lastContinuousBleHitElapsedMs = Long.MIN_VALUE / 4
        lastLegacyBleScanElapsedMs = Long.MIN_VALUE / 4
        presenceTracker.reset()
        updateForegroundNotification(mode)

        val dev = app.repo.getActiveDevice()
        when (mode) {
            AppPreferences.OVERLAY_ALWAYS -> {
                mainHandler.post { overlay.show(dev, animated = false) }
            }
            AppPreferences.OVERLAY_PROXIMITY -> {
                val nowElapsed = SystemClock.elapsedRealtime()
                presenceTracker.initFromPersistedHome(
                    wasAtHome = app.prefs.lastProximityInRange,
                    nowMs = nowElapsed,
                    startGrace = true
                )
                if (presenceTracker.isVisible()) {
                    mainHandler.post { overlay.show(dev, animated = true) }
                } else {
                    mainHandler.post { overlay.hide(animated = false) }
                }
                if (powerState.isSleeping) return
                val source = app.prefs.floatingTriggerSource
                if (source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_GPS) {
                    startActiveGpsUpdates()
                }
                startMonitorLoop()
            }
            else -> stopSelf()
        }
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive) {
                if (app.prefs.floatingOverlayMode != AppPreferences.OVERLAY_PROXIMITY) {
                    break
                }
                try {
                    if (powerState.shouldScanNow(SystemClock.elapsedRealtime())) {
                        evaluateOnce()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private suspend fun evaluateOnce() {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!powerState.shouldScanNow(nowElapsed)) return
        val dev = app.repo.getActiveDevice() ?: run {
            app.router.ble.stopContinuousPresenceListener("no_device")
            applyPresence(ProximitySample.OUT_OF_RANGE, gpsConfirmedFar = false, immediateFarHide = false, dev = null)
            return
        }
        val source = app.prefs.floatingTriggerSource
        val slot = RfScanCoordinator.pickSlot(scanTickIndex++)

        val geoZone = if (source == AppPreferences.TRIGGER_ALL || source == AppPreferences.TRIGGER_GPS) {
            checkGpsZone(dev)
        } else {
            GeoZone.UNKNOWN
        }
        val geoState = when (geoZone) {
            GeoZone.NEAR -> FunnelGeoState.NEAR
            GeoZone.FAR -> FunnelGeoState.FAR
            GeoZone.UNKNOWN -> FunnelGeoState.UNKNOWN
        }

        // Zero-radio connected Wi-Fi & zero-quota cached scan check (local physical hits beat GPS=FAR)
        val rules = dev.homeWifis
        val connected = if (source == AppPreferences.TRIGGER_GPS) null else app.router.softAp.currentWifiIdentity()
        val localWifiConnectedHit = connected != null && WifiProximityMatcher.matchesConnected(
            rules = rules,
            apSsid = dev.apSsid,
            connectedSsid = connected.first,
            connectedBssid = connected.second
        )
        val localWifiScanHit = if (source == AppPreferences.TRIGGER_GPS || localWifiConnectedHit) {
            false
        } else {
            app.router.softAp.hasFreshNearbyHomeWifi(rules, dev.apSsid)
        }
        val localBleHit = if (source == AppPreferences.TRIGGER_GPS) {
            false
        } else {
            (nowElapsed - lastContinuousBleHitElapsedMs) <= BLE_PRESENCE_HOLD_MS
        }

        val decision = ProximityFunnelPolicy.evaluate(
            triggerSource = source,
            geoState = geoState,
            prevGeoState = prevGeoState,
            localWifiConnectedHit = localWifiConnectedHit,
            localWifiScanHit = localWifiScanHit,
            localBleHit = localBleHit
        )
        prevGeoState = geoState

        if (localWifiConnectedHit) {
            app.router.softAp.resetHomeWifiNudgeBackoff()
        }
        if (decision.runLocalRadios) {
            if (app.router.ble.isHardwareSupported() &&
                app.router.ble.hasBlePermissions() &&
                app.router.ble.isAdapterEnabled() &&
                !RfScanCoordinator.isScanPaused()
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    // Android 8+ (incl. TS10S Android 12): single-session continuous LOW_POWER avoids 30s/5 throttle
                    app.router.ble.startContinuousPresenceListener(
                        targetDeviceId = dev.deviceId,
                        rssiThreshold = app.prefs.proximityRssiThreshold,
                        onHit = {
                            lastContinuousBleHitElapsedMs = SystemClock.elapsedRealtime()
                            scope.launch { evaluateOnce() }
                        }
                    )
                } else {
                    // Android 6.0.1 (single-chip 2.4GHz Wi-Fi/BT): gentle staggered short scan (2s / 15s)
                    if (!localWifiConnectedHit &&
                        slot == ScanSlot.BLE &&
                        (nowElapsed - lastLegacyBleScanElapsedMs) >= LEGACY_BLE_SCAN_INTERVAL_MS &&
                        RfScanCoordinator.canStartBleScan()
                    ) {
                        lastLegacyBleScanElapsedMs = nowElapsed
                        RfScanCoordinator.markBleScanStarted()
                        val probe = app.router.ble.probeDevice(dev.deviceId, LEGACY_BLE_SCAN_WINDOW_MS)
                        if (probe.found && (probe.rssi ?: -127) >= app.prefs.proximityRssiThreshold) {
                            lastContinuousBleHitElapsedMs = SystemClock.elapsedRealtime()
                            AppEventLog.record("BLE", "错峰短扫命中 rssi=${probe.rssi}dBm")
                        }
                    }
                }
            }
            if (decision.triggerEdgeWifiScan && RfScanCoordinator.canStartWifiScan()) {
                AppEventLog.record("PROX", "GPS 进入围栏边沿，触发 Wi-Fi 扫描与 BLE 确认")
                RfScanCoordinator.markWifiScanStarted()
                app.router.softAp.requestProximityScanIfDue(forceWakeBurst = true)
            } else if (!localWifiConnectedHit && !localWifiScanHit && slot == ScanSlot.WIFI && RfScanCoordinator.canStartWifiScan()) {
                RfScanCoordinator.markWifiScanStarted()
                app.router.softAp.requestProximityScanIfDue(forceWakeBurst = false)
            }
            if (decision.nudgeHomeWifi) {
                app.router.softAp.nudgeHomeWifiIfDisconnected(rules, dev.apSsid) { entry ->
                    app.prefs.getLocalHomeWifiPassword(entry)
                }
            }
        } else {
            // GPS=FAR (no local override) or pure GPS mode: stop continuous BLE listener
            app.router.ble.stopContinuousPresenceListener(
                if (source == AppPreferences.TRIGGER_GPS) "gps_only" else "gps_far"
            )
        }

        val logKey = "src=$source,gps=$geoState,wc=$localWifiConnectedHit,ws=$localWifiScanHit,ble=$localBleHit,out=${decision.sample}"
        if (logKey != lastPresenceLogKey) {
            lastPresenceLogKey = logKey
            AppEventLog.record("PROX", logKey)
        }
        applyPresence(decision.sample, decision.gpsConfirmedFar, decision.immediateFarHide, dev)
    }

    private fun checkGpsZone(dev: GateDeviceProfile): GeoZone {
        if (!dev.hasGateLocation() || !hasLocationPermission()) return GeoZone.UNKNOWN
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
            if (res.zone != GeoZone.UNKNOWN) return res.zone
        }
        return app.router.getLastGeoCheck(dev).zone
    }

    private fun applyPresence(
        sample: ProximitySample,
        gpsConfirmedFar: Boolean,
        immediateFarHide: Boolean,
        dev: GateDeviceProfile?
    ) {
        val wasVisible = presenceTracker.isVisible()
        val shouldShow = presenceTracker.update(
            sample = sample,
            nowMs = SystemClock.elapsedRealtime(),
            gpsConfirmedFar = gpsConfirmedFar,
            immediateFarHide = immediateFarHide
        )
        if (shouldShow != wasVisible) {
            app.prefs.lastProximityInRange = shouldShow
            AppEventLog.record("PROX", "浮窗状态切换 visible=$shouldShow (sample=$sample, immediateFar=$immediateFarHide)")
        }
        val inRange = (sample == ProximitySample.IN_RANGE)
        mainHandler.post {
            if (shouldShow) {
                if (overlay.canDrawOverlays()) {
                    overlay.show(dev, animated = true)
                } else if (inRange && dev != null) {
                    showFallbackNotification(dev)
                }
            } else {
                overlay.hide(animated = true)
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

            override fun onProviderEnabled(provider: String) {
                if (!powerState.isSleeping &&
                    app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_PROXIMITY
                ) {
                    handlePeripheralReady(forceBurst = false)
                }
            }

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
        if (!floatingInFlightChannels.add(ch)) return
        val dev = app.repo.getActiveDevice() ?: run {
            floatingInFlightChannels.remove(ch)
            mainHandler.post { overlay.showTriggerResult(ch, false, "未绑定设备") }
            return
        }
        scope.launch {
            try {
                val res = app.router.executeCommand(
                    profile = dev,
                    cmd = "relay_trigger",
                    args = JSONObject().put("ch", ch),
                    allowSoftAp = true,
                    allowRemote = true,
                    onProgress = { msg -> mainHandler.post { overlay.showProgressStatus(msg) } }
                )
                val label = if (ch == 1) dev.ch1Label else dev.ch2Label
                app.repo.setLastEventText("最近：悬浮球 · $label · ${res.link.shortCode} · ${res.latencyMs}ms")
                AppEventLog.record("CMD", "悬浮球 CH$ch 成功 link=${res.link.shortCode} rtt=${res.latencyMs}ms")
                mainHandler.post {
                    overlay.showTriggerResult(
                        ch = ch,
                        ok = true,
                        msg = "✓ $label · ${res.link.shortCode} ${res.latencyMs}ms",
                        link = res.link
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val fe = ErrorMessageFormatter.format(e)
                val isCooldown = fe.code == "ERR_COOLDOWN"
                AppEventLog.record("CMD", "悬浮球 CH$ch 失败 code=${fe.code} raw=${e.message.orEmpty()}")
                mainHandler.post {
                    overlay.showTriggerResult(ch, false, fe.shortLine, link = null, isCooldown = isCooldown)
                }
            } finally {
                floatingInFlightChannels.remove(ch)
            }
        }
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val proxCh = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_proximity),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_proximity_desc)
            }
            val carCh = NotificationChannel(
                CAR_CHANNEL_ID,
                getString(R.string.notif_channel_car_keepalive),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_car_keepalive_desc)
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(proxCh)
            nm.createNotificationChannel(carCh)
        }
    }

    private fun updateForegroundNotification(mode: String) {
        if (mode == AppPreferences.OVERLAY_OFF) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildForegroundNotification(mode))
        } catch (_: Exception) {
        }
    }

    private fun buildForegroundNotification(mode: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val carMode = app.prefs.carModeEnabled
        val dev = app.repo.getActiveDevice()

        val channelId = if (carMode) CAR_CHANNEL_ID else CHANNEL_ID
        val title = when {
            carMode && powerState.isSleeping -> "MJGate 车机守卫 · 休眠暂停中"
            carMode && powerState.waitingReadiness -> "MJGate 车机守卫 · 等待外设就绪"
            carMode && mode == AppPreferences.OVERLAY_ALWAYS -> "MJGate 车机守卫 · 悬浮常驻"
            carMode -> "MJGate 车机守卫 · 靠近自动浮现"
            mode == AppPreferences.OVERLAY_ALWAYS -> "MJGate 悬浮按钮常驻中"
            else -> "MJGate 靠近自动浮现运行中"
        }
        val text = when {
            carMode && powerState.isSleeping -> if (powerState.isCarHardwarePowerMode) {
                "ACC 熄火 / 休眠期间已停止扫描与连接"
            } else {
                "息屏休眠期间已暂停扫描"
            }
            carMode && powerState.waitingReadiness -> "等待 Wi-Fi / 蓝牙 / GPS 初始化完成..."
            mode == AppPreferences.OVERLAY_ALWAYS -> "点按屏幕上悬浮按钮可快捷开关门"
            else -> "进入范围即自动浮现，离开后自动隐藏"
        }

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_gate_double)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        if (carMode && dev != null) {
            val pi1 = PendingIntent.getBroadcast(
                this, 201,
                Intent(this, GateInternalTriggerReceiver::class.java).apply {
                    action = GateInternalTriggerReceiver.ACTION_INTERNAL_TRIGGER
                    putExtra(GateInternalTriggerReceiver.EXTRA_CHANNEL, 1)
                    putExtra(GateInternalTriggerReceiver.EXTRA_SOURCE, "车机常驻栏")
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val pi2 = PendingIntent.getBroadcast(
                this, 202,
                Intent(this, GateInternalTriggerReceiver::class.java).apply {
                    action = GateInternalTriggerReceiver.ACTION_INTERNAL_TRIGGER
                    putExtra(GateInternalTriggerReceiver.EXTRA_CHANNEL, 2)
                    putExtra(GateInternalTriggerReceiver.EXTRA_SOURCE, "车机常驻栏")
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, dev.ch1Label, pi1)
            builder.addAction(0, dev.ch2Label, pi2)
        }

        return builder.build().apply {
            if (carMode) {
                flags = flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
            }
        }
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

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                AppEventLog.record("WIFI", "网络已连接，触发就绪检查")
                mainHandler.post { handlePeripheralReady(forceBurst = false) }
            }

            override fun onLost(network: Network) {
                AppEventLog.record("WIFI", "网络已断开，刷新探测与靠近判定")
                mainHandler.post {
                    app.repo.getActiveDevice()?.let { app.router.invalidateProbes(it.id) }
                    if (app.prefs.floatingOverlayMode == AppPreferences.OVERLAY_PROXIMITY &&
                        !powerState.isSleeping
                    ) {
                        scope.launch { evaluateOnce() }
                    }
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                cm.registerDefaultNetworkCallback(cb)
            } else {
                cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
            }
            networkCallback = cb
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun registerSystemReceiver() {
        if (systemReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(LocationManager.PROVIDERS_CHANGED_ACTION)
        }
        try {
            ContextCompat.registerReceiver(this, systemReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            systemReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterSystemReceiver() {
        if (!systemReceiverRegistered) return
        systemReceiverRegistered = false
        try {
            unregisterReceiver(systemReceiver)
        } catch (_: Exception) {
        }
    }

    private fun registerFytReceiver() {
        if (fytReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(SyuCarPowerBridge.ACTION_FYT_ACCON)
            addAction(SyuCarPowerBridge.ACTION_FYT_ACCOFF)
            addAction(SyuCarPowerBridge.ACTION_GLSX_ACCON)
            addAction(SyuCarPowerBridge.ACTION_GLSX_ACCOFF)
            addAction(SyuCarPowerBridge.ACTION_SLEEP_IN)
            addAction(SyuCarPowerBridge.ACTION_SLEEP_OUT)
            addAction(SyuCarPowerBridge.ACTION_SYU_CMD)
        }
        try {
            ContextCompat.registerReceiver(this, fytBroadcastReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            fytReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterFytReceiver() {
        if (!fytReceiverRegistered) return
        fytReceiverRegistered = false
        try {
            unregisterReceiver(fytBroadcastReceiver)
        } catch (_: Exception) {
        }
    }

    private fun registerTopwayReceiver() {
        if (topwayReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(TopwayCarPowerHelper.ACTION_ACC_ON)
            addAction(TopwayCarPowerHelper.ACTION_ACC_OFF)
            addAction(TopwayCarPowerHelper.ACTION_DO_WAKEUP)
            addAction(TopwayCarPowerHelper.ACTION_DO_SLEEP)
            addAction(TopwayCarPowerHelper.ACTION_DO_SHUTDOWN)
            addAction(TopwayCarPowerHelper.ACTION_ZLINK_POWER_OFF)
            addAction(TopwayCarPowerHelper.ACTION_DO_MUTE)
            addAction(TopwayCarPowerHelper.ACTION_DO_UNMUTE)
            addAction(TopwayCarPowerHelper.ACTION_NET_WK)
        }
        try {
            ContextCompat.registerReceiver(this, topwayBroadcastReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            topwayReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun unregisterTopwayReceiver() {
        if (!topwayReceiverRegistered) return
        topwayReceiverRegistered = false
        try {
            unregisterReceiver(topwayBroadcastReceiver)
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
        private const val CAR_CHANNEL_ID = "mjgate_car_keepalive"
        private const val NOTIF_ID = 1001
        private const val ALERT_NOTIF_ID = 1002
        private const val WATCHDOG_ALARM_REQ_CODE = 7101
        private const val WATCHDOG_RESTART_DELAY_MS = 2_000L
        private const val POLL_INTERVAL_MS = 5000L
        private const val BLE_PRESENCE_HOLD_MS = 15_000L
        private const val LEGACY_BLE_SCAN_INTERVAL_MS = 15_000L
        private const val LEGACY_BLE_SCAN_WINDOW_MS = 2_000L
        private const val GPS_MIN_TIME_MS = 3000L
        private const val GPS_MIN_DISTANCE_M = 10f

        const val EXTRA_FROM_BOOT = "extra_from_boot"
        const val ACTION_REFRESH = "com.mjgate.service.ACTION_REFRESH_OVERLAY"
        const val ACTION_PREVIEW_EXPAND = "com.mjgate.service.ACTION_PREVIEW_EXPAND"
        private const val ACTION_WATCHDOG_RESTART = "com.mjgate.service.ACTION_WATCHDOG_RESTART"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var instance: ProximityService? = null

        fun notifyExternalSleep(action: String? = null) {
            val svc = instance ?: return
            svc.mainHandler.post { svc.onExternalSleepSignal(action) }
        }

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
            cancelWatchdogAlarm(context)
            CarKeepAliveJobService.cancel(context)
            instance?.explicitStopRequested = true
            context.stopService(Intent(context, ProximityService::class.java))
        }

        fun scheduleWatchdogAlarm(context: Context, delayMs: Long = WATCHDOG_RESTART_DELAY_MS) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildWatchdogPendingIntent(context) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {
            }
        }

        fun cancelWatchdogAlarm(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = buildWatchdogPendingIntent(context) ?: return
            try {
                am.cancel(pi)
            } catch (_: Exception) {
            }
        }

        private fun buildWatchdogPendingIntent(context: Context): PendingIntent? {
            val intent = Intent(context, ProximityService::class.java).apply {
                action = ACTION_WATCHDOG_RESTART
                putExtra(EXTRA_FROM_BOOT, true)
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    PendingIntent.getForegroundService(
                        context,
                        WATCHDOG_ALARM_REQ_CODE,
                        intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                } else {
                    PendingIntent.getService(
                        context,
                        WATCHDOG_ALARM_REQ_CODE,
                        intent,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                }
            } catch (_: Exception) {
                null
            }
        }
    }
}
