package com.mjgate.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.mjgate.crypto.BleChunker
import com.mjgate.crypto.GateCrypto
import com.mjgate.model.BleAdParser
import com.mjgate.model.GateApiException
import com.mjgate.service.RfScanCoordinator
import com.mjgate.util.AppEventLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class BleTimingProfile(
    val skipMtuNegotiation: Boolean,
    val postScanDelayMs: Long,
    val scanTimeoutMs: Long,
    val connectTimeoutMs: Long,
    val postConnectDelayMs: Long,
    val discoverTimeoutMs: Long,
    val postRefreshDelayMs: Long,
    val mtuTimeoutMs: Long,
    val postMtuTimeoutDelayMs: Long,
    val cccdTimeoutMs: Long,
    val readInfoTimeoutMs: Long,
    val writeAckTimeoutMs: Long,
    val responseTimeoutMs: Long,
    val interOpGapMs: Long
) {
    companion object {
        /**
         * Android 6.0.1–7.1 (API < 26) Bluedroid stack frequently stalls when requestMtu(247)
         * times out or connectGatt starts 0ms after stopLeScan().
         * Topway TS10S (Android 12 + marlin3_lite) also benefits from a 450ms post-connect
         * stabilization delay before discoverServices(), while regular phones stay on 0ms.
         */
        fun forSdk(sdkInt: Int, isTopwayHeadUnit: Boolean = false): BleTimingProfile =
            if (sdkInt < Build.VERSION_CODES.O) {
                BleTimingProfile(
                    skipMtuNegotiation = true,
                    postScanDelayMs = 180L,
                    scanTimeoutMs = 3500L,
                    connectTimeoutMs = 5500L,
                    postConnectDelayMs = 450L,
                    discoverTimeoutMs = 5500L,
                    postRefreshDelayMs = 500L,
                    mtuTimeoutMs = 0L,
                    postMtuTimeoutDelayMs = 0L,
                    cccdTimeoutMs = 2500L,
                    readInfoTimeoutMs = 3500L,
                    writeAckTimeoutMs = 2500L,
                    responseTimeoutMs = 7000L,
                    interOpGapMs = 260L
                )
            } else {
                BleTimingProfile(
                    skipMtuNegotiation = false,
                    postScanDelayMs = 0L,
                    scanTimeoutMs = 3000L,
                    connectTimeoutMs = 3500L,
                    postConnectDelayMs = if (isTopwayHeadUnit) 450L else 0L,
                    discoverTimeoutMs = 4500L,
                    postRefreshDelayMs = 500L,
                    mtuTimeoutMs = 800L,
                    postMtuTimeoutDelayMs = 120L,
                    cccdTimeoutMs = 1500L,
                    readInfoTimeoutMs = 2200L,
                    writeAckTimeoutMs = 1800L,
                    responseTimeoutMs = 5500L,
                    interOpGapMs = 120L
                )
            }

        fun formatScanError(errorCode: Int): String = when (errorCode) {
            1 -> "BLE 扫描已在运行 (code=1)"
            2 -> "BLE 扫描注册失败 (code=2)"
            3 -> "BLE 扫描内部错误 (code=3)"
            4 -> "当前设备不支持该 BLE 扫描参数 (code=4)"
            5 -> "BLE 扫描硬件资源不足 (code=5)"
            6 -> "30 秒内扫描过于频繁被系统限流 (code=6)，请稍候重试"
            else -> "BLE 扫描失败 (code=$errorCode)"
        }
    }
}

data class BleDiagnosis(
    val hardwareSupported: Boolean,
    val adapterEnabled: Boolean,
    val permissionsGranted: Boolean,
    val lastMtu: Int,
    val lastRssi: Int?,
    val lastStatusFlags: Int?,
    val note: String,
    val hasBleFeatureFlag: Boolean = true,
    val hasLeScanner: Boolean = true,
    val bondedCount: Int = 0,
    val controllerCaps: String? = null
)

data class BleProbeResult(
    val found: Boolean,
    val deviceName: String?,
    val rssi: Int?,
    val statusFlags: Int?,
    val scanMs: Long,
    val detail: String
)

data class BleExchangeResult(
    val responseBytes: ByteArray,
    val rssi: Int?,
    val mtu: Int,
    val statusFlags: Int,
    val totalMs: Long
)

data class BlePingResult(
    val ok: Boolean,
    val rssi: Int?,
    val mtu: Int,
    val statusFlags: Int?,
    val uptimeS: Long?,
    val totalMs: Long,
    val stage: String,
    val error: String? = null
)

/**
 * NimBLE GATT client strictly aligned with docs/APP_PROTOCOL_SPEC.md:
 * - Service UUID: 7b9a0001-4d4a-4741-9445-503247415445
 * - INFO_CHALLENGE (Read, 20B): [0] ver, [1] status_flags, [2..7] MAC, [8..19] 12B nonce
 * - CMD_TX (Write / WriteNoResp): 3-byte chunked encrypted frame
 * - CMD_RX (Notify): CCCD subscribed BEFORE CMD_TX write
 */
class BleGattTransport(private val context: Context) {
    private val appContext = context.applicationContext
    private val opMutex = Mutex()
    private val warmLock = Any()
    private val warmScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var warmSession: WarmGattSession? = null
    private var warmIdleJob: Job? = null
    @Volatile
    private var warmReuseEnabled: Boolean = false
    @Volatile
    private var topwayQuirkEnabled: Boolean = false
    private val cachedDevices = ConcurrentHashMap<String, Pair<BluetoothDevice, Long>>()
    private val lastBroadcastSeenMs = ConcurrentHashMap<String, Long>()
    private val mtuCache = ConcurrentHashMap<String, Pair<Int, Long>>()

    @Volatile
    private var lastGattCloseAtMs: Long = 0L

    private val contLock = Any()
    private var contScanCallback: ScanCallback? = null
    @Suppress("DEPRECATION")
    private var contLegacyCallback: BluetoothAdapter.LeScanCallback? = null
    private var contTargetMac: String? = null
    private var contRssiThreshold: Int = -95
    private var contOnHit: ((Int) -> Unit)? = null
    private var contBackoffUntilMs: Long = 0L
    private var contLastStartMs: Long = 0L
    private var contLastHitLogMs: Long = 0L

    @Volatile
    var lastMtu: Int = 23
        private set

    @Volatile
    var lastRssi: Int? = null
        private set

    @Volatile
    var lastStatusFlags: Int? = null
        private set

    fun setWarmReuseEnabled(enabled: Boolean) {
        warmReuseEnabled = enabled
        if (!enabled) {
            closeWarmSession()
        }
    }

    fun setTopwayQuirkEnabled(enabled: Boolean) {
        topwayQuirkEnabled = enabled
    }

    fun isContinuousPresenceListenerActive(): Boolean = synchronized(contLock) {
        contScanCallback != null || contLegacyCallback != null
    }

    /**
     * Single-session continuous low-duty BLE listener (SCAN_MODE_LOW_POWER) for car proximity.
     * Avoids periodic start/stop scanning so Android 12 never hits the 5 scans / 30s throttle,
     * while refreshing cachedDevices/lastBroadcastSeenMs so interactive gate open skips scanning.
     */
    @SuppressLint("MissingPermission")
    fun startContinuousPresenceListener(
        targetDeviceId: String?,
        rssiThreshold: Int,
        onHit: (rssi: Int) -> Unit,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        if (!isHardwareSupported() || !hasBlePermissions() || !isAdapterEnabled()) return false
        val targetClean = normalizeMac(targetDeviceId).ifBlank { null }
        val now = System.currentTimeMillis()
        synchronized(contLock) {
            contRssiThreshold = rssiThreshold
            contOnHit = onHit
            if ((contScanCallback != null || contLegacyCallback != null) && contTargetMac == targetClean) {
                return true
            }
            if (now < contBackoffUntilMs) return false
            if (contLastStartMs > 0L && (now - contLastStartMs) < MIN_CONT_RESTART_GAP_MS) return false
        }
        stopContinuousPresenceListener("restart")

        val adapter = getAdapter() ?: return false
        val scanner = try { adapter.bluetoothLeScanner } catch (_: Exception) { null }
        if (scanner != null) {
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val dev = result.device ?: return
                    val devAddr = try { normalizeMac(dev.address) } catch (_: Exception) { "" }
                    val record = result.scanRecord
                    val rawAd = BleAdParser.parse(record?.bytes)
                    val mfrData = record?.getManufacturerSpecificData(0xFFFF)
                    val mfrMac = if (mfrData != null && mfrData.size >= 6) {
                        GateCrypto.bytesToHex(mfrData.copyOfRange(0, 6)).uppercase()
                    } else {
                        rawAd.mfrMacHex
                    }
                    val hasSvcUuid = (record?.serviceUuids?.any { it.uuid == SVC_UUID } == true) ||
                        rawAd.serviceUuids128.contains(SVC_UUID)
                    val curTarget = synchronized(contLock) { contTargetMac }
                    val matches = if (curTarget == null) {
                        hasSvcUuid
                    } else {
                        (mfrMac == curTarget) || (devAddr == curTarget) || (hasSvcUuid && mfrMac == null)
                    }
                    if (!matches) return
                    val flags = extractStatusFlagsFromScanRecord(result) ?: rawAd.statusFlags
                    lastRssi = result.rssi
                    if (flags != null) lastStatusFlags = flags
                    cacheDevice(curTarget, mfrMac, dev)
                    val threshold = synchronized(contLock) { contRssiThreshold }
                    if (result.rssi >= threshold) {
                        val hitCb = synchronized(contLock) {
                            val t = System.currentTimeMillis()
                            if (t - contLastHitLogMs > 15_000L) {
                                contLastHitLogMs = t
                                AppEventLog.record("BLE", "常驻命中 rssi=${result.rssi}dBm")
                            }
                            contOnHit
                        }
                        hitCb?.invoke(result.rssi)
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    val msg = formatScanError(errorCode)
                    AppEventLog.record("BLE", "常驻监听失败: $msg")
                    synchronized(contLock) {
                        contScanCallback = null
                        contBackoffUntilMs = System.currentTimeMillis() + if (errorCode == 6) 30_000L else 10_000L
                    }
                    onError?.invoke(msg)
                }
            }
            return try {
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .build()
                RfScanCoordinator.recordBleScanStarted()
                scanner.startScan(null, settings, cb)
                synchronized(contLock) {
                    contScanCallback = cb
                    contTargetMac = targetClean
                    contLastStartMs = System.currentTimeMillis()
                }
                AppEventLog.record("BLE", "启动常驻低占空比监听 (LOW_POWER)")
                true
            } catch (e: Exception) {
                AppEventLog.record("BLE", "常驻 startScan 异常，回退 legacy: ${e.message}")
                startLegacyContinuousListener(adapter, targetClean, rssiThreshold, onHit)
            }
        }
        return startLegacyContinuousListener(adapter, targetClean, rssiThreshold, onHit)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun startLegacyContinuousListener(
        adapter: BluetoothAdapter,
        targetClean: String?,
        rssiThreshold: Int,
        onHit: (rssi: Int) -> Unit
    ): Boolean {
        val leCb = BluetoothAdapter.LeScanCallback { dev, rssi, scanRecord ->
            if (dev == null) return@LeScanCallback
            val devAddr = try { normalizeMac(dev.address) } catch (_: Exception) { "" }
            val ad = BleAdParser.parse(scanRecord)
            val mfrMac = ad.mfrMacHex
            val hasSvcUuid = ad.serviceUuids128.contains(SVC_UUID)
            val curTarget = synchronized(contLock) { contTargetMac }
            val matches = if (curTarget == null) {
                hasSvcUuid
            } else {
                (mfrMac == curTarget) || (devAddr == curTarget) || (hasSvcUuid && mfrMac == null)
            }
            if (!matches) return@LeScanCallback
            lastRssi = rssi
            if (ad.statusFlags != null) lastStatusFlags = ad.statusFlags
            cacheDevice(curTarget, mfrMac, dev)
            val threshold = synchronized(contLock) { contRssiThreshold }
            if (rssi >= threshold) {
                val cb = synchronized(contLock) { contOnHit }
                cb?.invoke(rssi)
            }
        }
        return try {
            RfScanCoordinator.recordBleScanStarted()
            val ok = adapter.startLeScan(leCb)
            if (ok) {
                synchronized(contLock) {
                    contLegacyCallback = leCb
                    contTargetMac = targetClean
                    contLastStartMs = System.currentTimeMillis()
                    contRssiThreshold = rssiThreshold
                    contOnHit = onHit
                }
                AppEventLog.record("BLE", "启动常驻 legacy 监听")
            }
            ok
        } catch (e: Exception) {
            AppEventLog.record("BLE", "legacy 常驻监听失败: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopContinuousPresenceListener(reason: String = "manual") {
        val modern: ScanCallback?
        val legacy: BluetoothAdapter.LeScanCallback?
        synchronized(contLock) {
            modern = contScanCallback
            legacy = contLegacyCallback
            contScanCallback = null
            contLegacyCallback = null
            contTargetMac = null
        }
        if (modern == null && legacy == null) return
        val adapter = getAdapter()
        if (modern != null) {
            try {
                adapter?.bluetoothLeScanner?.stopScan(modern)
            } catch (_: Exception) {
            }
        }
        if (legacy != null) {
            try {
                @Suppress("DEPRECATION")
                adapter?.stopLeScan(legacy)
            } catch (_: Exception) {
            }
        }
        AppEventLog.record("BLE", "停止常驻监听 (reason=$reason)")
    }

    fun closeWarmSession() {
        val old = synchronized(warmLock) {
            warmIdleJob?.cancel()
            warmIdleJob = null
            val prev = warmSession
            warmSession = null
            prev
        }
        if (old != null) {
            disposeGattSession(old)
        }
    }

    private fun scheduleWarmIdleClose(target: WarmGattSession) {
        synchronized(warmLock) {
            warmIdleJob?.cancel()
            warmIdleJob = warmScope.launch {
                delay(WARM_REUSE_TTL_MS)
                val shouldClose = synchronized(warmLock) {
                    if (warmSession === target) {
                        warmSession = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldClose) {
                    disposeGattSession(target)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun disposeGattSession(session: WarmGattSession) {
        session.alive = false
        try {
            session.gatt.disconnect()
        } catch (_: Exception) {
        }
        try {
            session.gatt.close()
        } catch (_: Exception) {
        }
        lastGattCloseAtMs = System.currentTimeMillis()
    }

    private fun getAdapter(): BluetoothAdapter? {
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter ?: try {
            @Suppress("DEPRECATION")
            BluetoothAdapter.getDefaultAdapter()
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Checks actual BluetoothAdapter availability rather than hard-blocking on
     * PackageManager.FEATURE_BLUETOOTH_LE, which many x86 Android 6.0.1 car head unit ROMs
     * omit from system XML even when Bluetooth hardware is present.
     */
    fun isHardwareSupported(): Boolean = getAdapter() != null

    fun hasBleFeatureFlag(): Boolean =
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    fun isAdapterEnabled(): Boolean {
        val ad = getAdapter() ?: return false
        return try {
            ad.isEnabled
        } catch (_: SecurityException) {
            false
        }
    }

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun diagnose(): BleDiagnosis {
        val ad = getAdapter()
        val hasFlag = hasBleFeatureFlag()
        val hw = ad != null
        val perm = hasBlePermissions()
        val enabled = isAdapterEnabled()
        val hasScanner = try {
            if (enabled) ad?.bluetoothLeScanner != null else false
        } catch (_: Exception) {
            false
        }
        val bonded = try {
            if (hw) ad?.bondedDevices?.size ?: 0 else 0
        } catch (_: Exception) {
            0
        }
        val caps = if (hw && enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val p2m = if (ad.isLe2MPhySupported) "2M" else "no2M"
                val coded = if (ad.isLeCodedPhySupported) "Coded" else "noCoded"
                val ext = if (ad.isLeExtendedAdvertisingSupported) "Ext" else "noExt"
                val maxLen = ad.leMaximumAdvertisingDataLength
                "$p2m/$coded/$ext/max${maxLen}B"
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        val note = when {
            !hw -> "无蓝牙适配器"
            !perm -> "缺少蓝牙扫描/连接权限"
            !enabled -> "蓝牙未开启"
            !hasFlag && hasScanner -> "缺 XML 标记但 LE 扫描器可用"
            !hasScanner -> "仅经典蓝牙 / LE 扫描器为空（已配对 $bonded 台，可传钥匙）"
            else -> "BLE 可用（支持 MTU=23 自动分包）"
        }
        return BleDiagnosis(hw, enabled, perm, lastMtu, lastRssi, lastStatusFlags, note, hasFlag, hasScanner, bonded, caps)
    }

    private fun normalizeMac(id: String?): String =
        id?.replace(":", "")?.trim()?.uppercase().orEmpty()

    private fun getCachedDevice(targetDeviceId: String?): BluetoothDevice? {
        val key = normalizeMac(targetDeviceId)
        if (key.isEmpty()) return null
        val entry = cachedDevices[key] ?: return null
        return if (System.currentTimeMillis() - entry.second <= CACHE_TTL_MS) {
            entry.first
        } else {
            cachedDevices.remove(key)
            null
        }
    }

    fun hasFreshBroadcast(targetDeviceId: String?, maxAgeMs: Long = FRESH_BROADCAST_TTL_MS): Boolean {
        val key = normalizeMac(targetDeviceId)
        if (key.isEmpty()) return false
        val seen = lastBroadcastSeenMs[key] ?: return false
        return (System.currentTimeMillis() - seen) <= maxAgeMs
    }

    private fun recordBroadcastSeen(targetDeviceId: String?, mfrMac: String?) {
        val now = System.currentTimeMillis()
        if (!mfrMac.isNullOrBlank()) {
            lastBroadcastSeenMs[normalizeMac(mfrMac)] = now
        }
        val key = normalizeMac(targetDeviceId)
        if (key.isNotEmpty()) {
            lastBroadcastSeenMs[key] = now
        }
    }

    private fun cacheDevice(targetDeviceId: String?, mfrMac: String?, device: BluetoothDevice) {
        val now = System.currentTimeMillis()
        if (!mfrMac.isNullOrBlank()) {
            val clean = normalizeMac(mfrMac)
            cachedDevices[clean] = device to now
            lastBroadcastSeenMs[clean] = now
        }
        val key = normalizeMac(targetDeviceId)
        if (key.isNotEmpty()) {
            cachedDevices[key] = device to now
            lastBroadcastSeenMs[key] = now
        }
    }

    private fun extractStatusFlagsFromScanRecord(result: ScanResult): Int? {
        val svcData = result.scanRecord?.getServiceData(SVC_DATA_PARCEL_UUID) ?: return null
        return if (svcData.size >= 2) (svcData[1].toInt() and 0xFF) else null
    }

    private data class ScanOutcome(
        val hit: Triple<BluetoothDevice, Int, Int?>?,
        val seenAdvPackets: Int,
        val seenOtherMjGate: Int,
        val scanErrorCode: Int?,
        val startFailed: Boolean = false
    )

    @SuppressLint("MissingPermission")
    suspend fun probeDevice(targetDeviceId: String?, timeoutMs: Long = 2600L): BleProbeResult {
        if (!isHardwareSupported()) {
            return BleProbeResult(false, null, null, null, 0L, "无 BLE 硬件")
        }
        if (!hasBlePermissions()) {
            return BleProbeResult(false, null, null, null, 0L, "缺少蓝牙权限")
        }
        if (!isAdapterEnabled()) {
            return BleProbeResult(false, null, null, null, 0L, "蓝牙未开启")
        }
        val t0 = System.currentTimeMillis()
        val outcome = scanForDeviceInternal(targetDeviceId, timeoutMs)
        val elapsed = System.currentTimeMillis() - t0
        val hit = outcome.hit
        return if (hit != null) {
            val (dev, rssi, flags) = hit
            val advName = try { dev.name } catch (_: Exception) { null }
            val flagDesc = flags?.let { formatFlagsShort(it) }.orEmpty()
            BleProbeResult(
                found = true,
                deviceName = advName,
                rssi = rssi,
                statusFlags = flags,
                scanMs = elapsed,
                detail = listOfNotNull("${rssi} dBm", flagDesc.ifBlank { null }).joinToString(" · ")
            )
        } else {
            val detail = when {
                outcome.scanErrorCode != null -> formatScanError(outcome.scanErrorCode)
                outcome.seenAdvPackets == 0 -> "未收到任何广播（${elapsed}ms · 核对蓝牙/定位/占用）"
                outcome.seenOtherMjGate > 0 -> "扫到其他门控（${outcome.seenOtherMjGate} 包 · 目标不匹配）"
                else -> "未扫到目标门控（${elapsed}ms · 收到 ${outcome.seenAdvPackets} 包）"
            }
            BleProbeResult(false, null, null, null, elapsed, detail)
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun scanForDevice(targetDeviceId: String?, timeoutMs: Long = 3000L): Pair<BluetoothDevice, Int>? {
        val hit = scanForDeviceInternal(targetDeviceId, timeoutMs).hit ?: return null
        return hit.first to hit.second
    }

    @SuppressLint("MissingPermission")
    private suspend fun scanForDeviceInternal(
        targetDeviceId: String?,
        timeoutMs: Long
    ): ScanOutcome {
        if (!isHardwareSupported() || !hasBlePermissions() || !isAdapterEnabled()) {
            return ScanOutcome(null, 0, 0, null)
        }
        val adapter = getAdapter() ?: return ScanOutcome(null, 0, 0, null)
        val scanner = try { adapter.bluetoothLeScanner } catch (_: Exception) { null }
        if (scanner == null) {
            return legacyStartLeScanForDevice(adapter, targetDeviceId, timeoutMs)
        }
        if (BleScanFallbackPolicy.shouldPreferLegacyForSdk(Build.VERSION.SDK_INT)) {
            val legacy = legacyStartLeScanForDevice(adapter, targetDeviceId, timeoutMs)
            if (!legacy.startFailed) return legacy
            // Bidirectional fallback: if sticky legacy startLeScan returned false, reset cooldown & retry modern scanner
            BleScanFallbackPolicy.recordLegacyStartFailed()
            AppEventLog.record("BLE", "legacy startLeScan 失败，自动反试新版 BluetoothLeScanner")
            return modernScanForDevice(adapter, scanner, targetDeviceId, timeoutMs, allowLegacyFallback = false)
        }
        return modernScanForDevice(adapter, scanner, targetDeviceId, timeoutMs, allowLegacyFallback = true)
    }

    @SuppressLint("MissingPermission")
    private suspend fun modernScanForDevice(
        adapter: BluetoothAdapter,
        scanner: android.bluetooth.le.BluetoothLeScanner,
        targetDeviceId: String?,
        timeoutMs: Long,
        allowLegacyFallback: Boolean
    ): ScanOutcome {
        val targetMacClean = normalizeMac(targetDeviceId).ifBlank { null }

        val seenAdv = AtomicInteger(0)
        val seenOther = AtomicInteger(0)
        val scanErr = AtomicInteger(0)
        val found = CompletableDeferred<Triple<BluetoothDevice, Int, Int?>?>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (found.isCompleted) return
                seenAdv.incrementAndGet()
                val dev = result.device ?: return
                val devAddr = try {
                    normalizeMac(dev.address)
                } catch (_: Exception) {
                    ""
                }
                val record = result.scanRecord
                val rawAd = BleAdParser.parse(record?.bytes)
                val mfrData = record?.getManufacturerSpecificData(0xFFFF)
                val mfrMac = if (mfrData != null && mfrData.size >= 6) {
                    GateCrypto.bytesToHex(mfrData.copyOfRange(0, 6)).uppercase()
                } else {
                    rawAd.mfrMacHex
                }
                val hasSvcUuid = (record?.serviceUuids?.any { it.uuid == SVC_UUID } == true) ||
                    rawAd.serviceUuids128.contains(SVC_UUID)

                // Match strictly by 128-bit Service UUID + Manufacturer Data (0xFFFF + 6B MAC)
                // per APP_PROTOCOL_SPEC v1.0.4 §6.3 (never hardcode "MJGate-" name prefix).
                val matches = if (targetMacClean == null) {
                    hasSvcUuid
                } else {
                    (mfrMac == targetMacClean) ||
                        (devAddr == targetMacClean) ||
                        (hasSvcUuid && mfrMac == null)
                }

                if (matches) {
                    val flags = extractStatusFlagsFromScanRecord(result) ?: rawAd.statusFlags
                    lastRssi = result.rssi
                    if (flags != null) lastStatusFlags = flags
                    cacheDevice(targetMacClean, mfrMac, dev)
                    found.complete(Triple(dev, result.rssi, flags))
                } else if (hasSvcUuid) {
                    seenOther.incrementAndGet()
                }
            }

            override fun onScanFailed(errorCode: Int) {
                scanErr.set(errorCode)
                if (!found.isCompleted) found.complete(null)
            }
        }

        val hit = try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            RfScanCoordinator.recordBleScanStarted()
            scanner.startScan(null, settings, cb)
            withTimeoutOrNull(timeoutMs) { found.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            try { scanner.stopScan(cb) } catch (_: Exception) {}
            return if (allowLegacyFallback) legacyStartLeScanForDevice(adapter, targetDeviceId, timeoutMs)
            else ScanOutcome(null, 0, 0, null, startFailed = true)
        } finally {
            if (scanErr.get() == 0) {
                try {
                    scanner.stopScan(cb)
                } catch (_: Exception) {
                }
            }
        }
        val errCode = scanErr.get().takeIf { it != 0 }
        if (allowLegacyFallback && errCode != null && BleScanFallbackPolicy.shouldFallbackToLegacy(errCode)) {
            BleScanFallbackPolicy.recordLegacyFallback(errCode)
            AppEventLog.record("BLE", "新版扫描失败 (code=$errCode)，60s 内自动回退 legacy startLeScan")
            val legacy = legacyStartLeScanForDevice(adapter, targetDeviceId, timeoutMs)
            if (legacy.startFailed) BleScanFallbackPolicy.recordLegacyStartFailed()
            return legacy
        }
        if (allowLegacyFallback && errCode == null && hit == null && seenAdv.get() == 0) {
            BleScanFallbackPolicy.recordSilentEmptyFallback()
            AppEventLog.record("BLE", "新版扫描 0 包，自动回退 legacy startLeScan")
            val legacy = legacyStartLeScanForDevice(adapter, targetDeviceId, timeoutMs)
            if (legacy.startFailed) BleScanFallbackPolicy.recordLegacyStartFailed()
            return legacy
        }
        return ScanOutcome(hit, seenAdv.get(), seenOther.get(), errCode)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun legacyStartLeScanForDevice(
        adapter: BluetoothAdapter,
        targetDeviceId: String?,
        timeoutMs: Long
    ): ScanOutcome {
        val targetMacClean = normalizeMac(targetDeviceId).ifBlank { null }
        val seenAdv = AtomicInteger(0)
        val seenOther = AtomicInteger(0)
        val found = CompletableDeferred<Triple<BluetoothDevice, Int, Int?>?>()
        val leCb = BluetoothAdapter.LeScanCallback { dev, rssi, scanRecord ->
            if (found.isCompleted || dev == null) return@LeScanCallback
            seenAdv.incrementAndGet()
            val devAddr = try { normalizeMac(dev.address) } catch (_: Exception) { "" }
            val ad = BleAdParser.parse(scanRecord)
            val mfrMac = ad.mfrMacHex
            val hasSvcUuid = ad.serviceUuids128.contains(SVC_UUID)
            val matches = if (targetMacClean == null) {
                hasSvcUuid
            } else {
                (mfrMac == targetMacClean) ||
                    (devAddr == targetMacClean) ||
                    (hasSvcUuid && mfrMac == null)
            }
            if (matches) {
                lastRssi = rssi
                if (ad.statusFlags != null) lastStatusFlags = ad.statusFlags
                cacheDevice(targetMacClean, mfrMac, dev)
                found.complete(Triple(dev, rssi, ad.statusFlags))
            } else if (hasSvcUuid) {
                seenOther.incrementAndGet()
            }
        }
        val hit = try {
            RfScanCoordinator.recordBleScanStarted()
            if (!adapter.startLeScan(leCb)) {
                AppEventLog.record("BLE", "legacy startLeScan returned false")
                return ScanOutcome(null, 0, 0, null, startFailed = true)
            }
            withTimeoutOrNull(timeoutMs) { found.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            try { adapter.stopLeScan(leCb) } catch (_: Exception) {}
        }
        return ScanOutcome(hit, seenAdv.get(), seenOther.get(), null)
    }

    /**
     * Performs a complete challenge -> encrypted TX -> notify RX transaction over BLE GATT.
     */
    suspend fun exchangeEncrypted(
        targetDeviceId: String?,
        frameBuilder: (nonce: ByteArray) -> ByteArray
    ): Pair<ByteArray, Int?> {
        val detailed = exchangeEncryptedDetailed(targetDeviceId, frameBuilder = frameBuilder)
        return detailed.responseBytes to detailed.rssi
    }

    @SuppressLint("MissingPermission")
    suspend fun exchangeEncryptedDetailed(
        targetDeviceId: String?,
        allowWarmReuse: Boolean = false,
        onBeforeSend: () -> Unit = {},
        frameBuilder: (nonce: ByteArray) -> ByteArray
    ): BleExchangeResult = opMutex.withLock {
        if (!isHardwareSupported()) throw GateApiException("ERR_BLE_UNAVAILABLE", "当前设备不支持 BLE")
        if (!hasBlePermissions()) throw GateApiException("ERR_BLE_PERM", "缺少蓝牙扫描/连接权限")
        if (!isAdapterEnabled()) throw GateApiException("ERR_BLE_OFF", "蓝牙未开启")

        val timing = BleTimingProfile.forSdk(Build.VERSION.SDK_INT, isTopwayHeadUnit = topwayQuirkEnabled)
        val t0 = System.currentTimeMillis()
        val effectiveWarm = allowWarmReuse && warmReuseEnabled
        val targetKey = normalizeMac(targetDeviceId)

        // Optional 12s short-lived GATT+CCCD warm reuse (car mode only, default OFF).
        if (effectiveWarm && targetKey.isNotEmpty()) {
            val activeWarm = synchronized(warmLock) {
                warmSession?.takeIf {
                    it.alive && it.deviceKey == targetKey && System.currentTimeMillis() < it.expiresAtMs
                }
            }
            if (activeWarm != null) {
                var sentFlag = false
                try {
                    val res = runExchangeOnSession(
                        session = activeWarm,
                        timing = timing,
                        startMs = t0,
                        onBeforeSend = {
                            sentFlag = true
                            onBeforeSend()
                        },
                        frameBuilder = frameBuilder
                    )
                    activeWarm.expiresAtMs = System.currentTimeMillis() + WARM_REUSE_TTL_MS
                    scheduleWarmIdleClose(activeWarm)
                    return@withLock res
                } catch (e: CancellationException) {
                    closeWarmSession()
                    throw e
                } catch (e: GateApiException) {
                    closeWarmSession()
                    if (sentFlag || e.code == "ERR_LOCKED_OUT" || e.code == "ERR_AUTH_FAILED" ||
                        e.code == "ERR_NONCE_INVALID" || e.code == "ERR_REPLAY"
                    ) {
                        throw e
                    }
                    // Pre-send warm session failure: fall through seamlessly to full reconnect.
                } catch (_: Exception) {
                    closeWarmSession()
                    if (sentFlag) throw GateApiException("ERR_BLE_TIMEOUT", "等待门控 BLE 回执超时")
                }
            } else {
                closeWarmSession()
            }
        } else {
            closeWarmSession()
        }

        // Wait out remaining post-close quiet window ONLY when starting a subsequent BLE op
        // instead of blocking the previous transaction's return (§6.5).
        val sinceClose = System.currentTimeMillis() - lastGattCloseAtMs
        if (lastGattCloseAtMs > 0L && sinceClose in 0L until timing.interOpGapMs) {
            delay(timing.interOpGapMs - sinceClose)
        }

        // Pause continuous listener only on single-chip API < 26 during GATT TX to avoid 2.4GHz collision
        val pausedLegacyCont = if (timing.skipMtuNegotiation && isContinuousPresenceListenerActive()) {
            stopContinuousPresenceListener("tx_pause")
            true
        } else {
            false
        }
        if (pausedLegacyCont && timing.postScanDelayMs > 0L) {
            delay(timing.postScanDelayMs)
        }

        val cached = getCachedDevice(targetDeviceId)
        // Only direct-connect cached device when a real broadcast was seen within FRESH_BROADCAST_TTL_MS
        if (cached != null && hasFreshBroadcast(targetDeviceId, FRESH_BROADCAST_TTL_MS)) {
            try {
                return@withLock connectWithRetry(cached, targetDeviceId, lastRssi, t0, timing, effectiveWarm, onBeforeSend, frameBuilder)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GateApiException) {
                val key = normalizeMac(targetDeviceId)
                if (e.code != "ERR_LOCKED_OUT" && e.code != "ERR_AUTH_FAILED" &&
                    e.code != "ERR_NONCE_INVALID" && e.code != "ERR_REPLAY"
                ) {
                    if (key.isNotEmpty()) {
                        cachedDevices.remove(key)
                        lastBroadcastSeenMs.remove(key)
                    }
                }
                throw e
            }
        }

        val outcome = scanForDeviceInternal(targetDeviceId, timing.scanTimeoutMs)
        if (outcome.scanErrorCode != null) {
            throw GateApiException("ERR_BLE_SCAN", formatScanError(outcome.scanErrorCode))
        }
        val (device, rssi, _) = outcome.hit ?: run {
            val suffix = targetKey.takeLast(4).ifBlank { "未知" }
            val msg = when {
                outcome.seenAdvPackets == 0 ->
                    "未收到任何 BLE 广播（目标 $suffix），请核对系统蓝牙/定位策略，或检查门控是否被其他手机连接"
                outcome.seenOtherMjGate > 0 ->
                    "扫到其他门控广播但设备 ID 不匹配（目标 $suffix）"
                else ->
                    "附近未发现目标门控蓝牙（目标 $suffix，收到 ${outcome.seenAdvPackets} 个广播包；若手机连着蓝牙请先断开，可用 nRF Connect 检查 RSSI）"
            }
            throw GateApiException("ERR_BLE_NOT_FOUND", msg)
        }

        if (timing.postScanDelayMs > 0L) {
            delay(timing.postScanDelayMs)
        }

        return@withLock connectWithRetry(device, targetDeviceId, rssi, t0, timing, effectiveWarm, onBeforeSend, frameBuilder)
    }

    private suspend fun connectWithRetry(
        device: BluetoothDevice,
        targetDeviceId: String?,
        rssi: Int?,
        startMs: Long,
        timing: BleTimingProfile,
        keepWarmOnSuccess: Boolean,
        onBeforeSend: () -> Unit,
        frameBuilder: (nonce: ByteArray) -> ByteArray
    ): BleExchangeResult {
        var sentFlag = false
        val wrappedBeforeSend: () -> Unit = {
            sentFlag = true
            onBeforeSend()
        }
        return try {
            connectAndExchange(device, targetDeviceId, rssi, startMs, timing, keepWarmOnSuccess, wrappedBeforeSend, frameBuilder, allowRefresh = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GateApiException) {
            val retryable = !sentFlag && (
                e.code == "ERR_BLE_DISCOVER" ||
                    e.code == "ERR_BLE_SERVICE" ||
                    e.code == "ERR_BLE_DISCONNECTED" ||
                    e.code == "ERR_BLE_CONNECT" ||
                    e.code == "ERR_BLE_TIMEOUT" ||
                    e.code == "ERR_BLE_CCCD"
                )
            if (!retryable) throw e
            delay(if (timing.skipMtuNegotiation) 400L else 250L)
            connectAndExchange(device, targetDeviceId, rssi, startMs, timing, keepWarmOnSuccess, wrappedBeforeSend, frameBuilder, allowRefresh = true)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectAndExchange(
        device: BluetoothDevice,
        targetDeviceId: String?,
        rssi: Int?,
        startMs: Long,
        timing: BleTimingProfile,
        keepWarmOnSuccess: Boolean,
        onBeforeSend: () -> Unit,
        frameBuilder: (nonce: ByteArray) -> ByteArray,
        allowRefresh: Boolean
    ): BleExchangeResult {
        val connected = CompletableDeferred<Unit>()
        val disconnected = CompletableDeferred<Unit>()
        var servicesReady = CompletableDeferred<Int>()
        val mtuReady = CompletableDeferred<Int>()
        val cccdWritten = CompletableDeferred<Boolean>()
        var wasConnected = false
        var activeWaiters: ExchangeWaiters? = null
        var owningWarmSession: WarmGattSession? = null

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    wasConnected = true
                    if (!connected.isCompleted) connected.complete(Unit)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!disconnected.isCompleted) disconnected.complete(Unit)
                    val ex = GateApiException("ERR_BLE_DISCONNECTED", "BLE 连接已断开 (status=$status)")
                    if (!connected.isCompleted) connected.completeExceptionally(ex)
                    if (!servicesReady.isCompleted) servicesReady.complete(if (status != 0) status else -1)
                    activeWaiters?.fail(ex)
                    owningWarmSession?.let { ws ->
                        ws.alive = false
                        val cleared = synchronized(warmLock) {
                            if (warmSession === ws) {
                                warmIdleJob?.cancel()
                                warmIdleJob = null
                                warmSession = null
                                true
                            } else {
                                false
                            }
                        }
                        if (cleared) {
                            try {
                                ws.gatt.close()
                            } catch (_: Exception) {
                            }
                            lastGattCloseAtMs = System.currentTimeMillis()
                        }
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (!servicesReady.isCompleted) servicesReady.complete(status)
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                val effective = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtu else 23
                lastMtu = effective
                if (!mtuReady.isCompleted) mtuReady.complete(effective)
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (characteristic.uuid == CHR_INFO_UUID) {
                    @Suppress("DEPRECATION")
                    val v = characteristic.value
                    val w = activeWaiters
                    if (status == BluetoothGatt.GATT_SUCCESS && v != null) {
                        w?.completeInfo(v.copyOf())
                    } else {
                        w?.failInfo(GateApiException("ERR_BLE_READ", "读取挑战码失败 ($status)"))
                    }
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                if (characteristic.uuid == CHR_INFO_UUID) {
                    val w = activeWaiters
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        w?.completeInfo(value.copyOf())
                    } else {
                        w?.failInfo(GateApiException("ERR_BLE_READ", "读取挑战码失败 ($status)"))
                    }
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid == CCCD_UUID && !cccdWritten.isCompleted) {
                    cccdWritten.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (characteristic.uuid == CHR_TX_UUID) {
                    activeWaiters?.completeWrite(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (characteristic.uuid == CHR_RX_UUID) {
                    @Suppress("DEPRECATION")
                    val data = characteristic.value ?: return
                    activeWaiters?.feedNotify(data)
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (characteristic.uuid == CHR_RX_UUID) {
                    activeWaiters?.feedNotify(value)
                }
            }
        }

        val gatt = device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw GateApiException("ERR_BLE_CONNECT", "无法发起 GATT 连接")

        var keptWarm = false
        try {
            withTimeoutOrNull(timing.connectTimeoutMs) { connected.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "BLE 连接超时")

            try {
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            } catch (_: Exception) {
            }

            if (timing.postConnectDelayMs > 0L) {
                delay(timing.postConnectDelayMs)
            }

            var lastDiscStatus = -999
            val svc = run {
                val attempts = if (allowRefresh) 2 else 1
                var foundSvc: android.bluetooth.BluetoothGattService? = null
                for (attempt in 0 until attempts) {
                    if (attempt == 1) {
                        refreshGattCache(gatt)
                        delay(timing.postRefreshDelayMs)
                    }
                    val discDeferred = CompletableDeferred<Int>()
                    servicesReady = discDeferred
                    if (!gatt.discoverServices()) {
                        lastDiscStatus = -1
                        continue
                    }
                    val st = withTimeoutOrNull(timing.discoverTimeoutMs) { discDeferred.await() } ?: -2
                    lastDiscStatus = st
                    if (st == BluetoothGatt.GATT_SUCCESS) {
                        val s = gatt.getService(SVC_UUID)
                        if (s != null &&
                            s.getCharacteristic(CHR_INFO_UUID) != null &&
                            s.getCharacteristic(CHR_TX_UUID) != null &&
                            s.getCharacteristic(CHR_RX_UUID) != null
                        ) {
                            foundSvc = s
                            break
                        }
                    }
                }
                foundSvc
            }

            if (svc == null) {
                if (lastDiscStatus != BluetoothGatt.GATT_SUCCESS) {
                    val reason = when (lastDiscStatus) {
                        -2 -> "超时"
                        -1 -> "启动失败"
                        else -> "status=$lastDiscStatus"
                    }
                    throw GateApiException("ERR_BLE_DISCOVER", "GATT 服务发现失败 ($reason)")
                } else {
                    val svcsSummary = formatServicesShort(gatt)
                    throw GateApiException("ERR_BLE_SERVICE", "未找到 MJGate 服务 UUID (status=$lastDiscStatus, svcs=$svcsSummary)")
                }
            }

            val mtuKey = normalizeMac(targetDeviceId).ifBlank { normalizeMac(try { device.address } catch (_: Exception) { "" }) }
            val cachedMtuEntry = if (mtuKey.isNotEmpty()) mtuCache[mtuKey] else null
            val mtu = if (timing.skipMtuNegotiation ||
                (cachedMtuEntry != null && (System.currentTimeMillis() - cachedMtuEntry.second) <= MTU_CACHE_TTL_MS && cachedMtuEntry.first == 23)
            ) {
                23
            } else {
                val negotiated = try {
                    gatt.requestMtu(247)
                    val res = withTimeoutOrNull(timing.mtuTimeoutMs) { mtuReady.await() }
                    if (res == null && timing.postMtuTimeoutDelayMs > 0L) {
                        delay(timing.postMtuTimeoutDelayMs)
                    }
                    res ?: 23
                } catch (_: Exception) {
                    23
                }
                if (mtuKey.isNotEmpty()) {
                    mtuCache[mtuKey] = negotiated to System.currentTimeMillis()
                }
                negotiated
            }
            lastMtu = mtu

            val chrInfo = svc.getCharacteristic(CHR_INFO_UUID)
                ?: throw GateApiException("ERR_BLE_SERVICE", "缺少 INFO_CHALLENGE 特征")
            val chrTx = svc.getCharacteristic(CHR_TX_UUID)
                ?: throw GateApiException("ERR_BLE_SERVICE", "缺少 CMD_TX 特征")
            val chrRx = svc.getCharacteristic(CHR_RX_UUID)
                ?: throw GateApiException("ERR_BLE_SERVICE", "缺少 CMD_RX 特征")

            // Mandatory: Subscribe CCCD Notify on CMD_RX and VERIFY ACK BEFORE sending CMD_TX.
            gatt.setCharacteristicNotification(chrRx, true)
            val cccd = chrRx.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                val started = writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (!started) {
                    throw GateApiException("ERR_BLE_CCCD", "发起 BLE 通知订阅失败")
                }
                val cccdOk = withTimeoutOrNull(timing.cccdTimeoutMs) { cccdWritten.await() } ?: false
                if (!cccdOk) {
                    throw GateApiException("ERR_BLE_CCCD", "BLE 通知订阅未确认，已取消发包")
                }
            }

            val session = WarmGattSession(
                deviceKey = mtuKey,
                gatt = gatt,
                chrInfo = chrInfo,
                chrTx = chrTx,
                mtu = mtu,
                rssi = rssi,
                expiresAtMs = System.currentTimeMillis() + WARM_REUSE_TTL_MS,
                installWaiters = { w -> activeWaiters = w }
            )
            val result = runExchangeOnSession(session, timing, startMs, onBeforeSend, frameBuilder)

            if (keepWarmOnSuccess && warmReuseEnabled && mtuKey.isNotEmpty()) {
                owningWarmSession = session
                session.expiresAtMs = System.currentTimeMillis() + WARM_REUSE_TTL_MS
                val prev = synchronized(warmLock) {
                    val p = warmSession
                    warmSession = session
                    p
                }
                if (prev != null && prev !== session) {
                    disposeGattSession(prev)
                }
                scheduleWarmIdleClose(session)
                keptWarm = true
            }
            return result
        } finally {
            activeWaiters = null
            if (!keptWarm) {
                try {
                    gatt.disconnect()
                } catch (_: Exception) {
                }
                if (wasConnected && !disconnected.isCompleted) {
                    withTimeoutOrNull(80L) { disconnected.await() }
                }
                try {
                    gatt.close()
                } catch (_: Exception) {
                }
                lastGattCloseAtMs = System.currentTimeMillis()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runExchangeOnSession(
        session: WarmGattSession,
        timing: BleTimingProfile,
        startMs: Long,
        onBeforeSend: () -> Unit,
        frameBuilder: (nonce: ByteArray) -> ByteArray
    ): BleExchangeResult {
        val waiters = ExchangeWaiters()
        session.installWaiters(waiters)
        try {
            if (!session.gatt.readCharacteristic(session.chrInfo)) {
                throw GateApiException("ERR_BLE_READ", "发起读取挑战码失败")
            }
            val infoBytes = withTimeoutOrNull(timing.readInfoTimeoutMs) { waiters.infoRead.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "读取挑战码超时")
            if (infoBytes.size < 20) {
                throw GateApiException("ERR_BLE_READ", "INFO_CHALLENGE 长度异常: ${infoBytes.size}")
            }

            val statusFlags = infoBytes[1].toInt() and 0xFF
            lastStatusFlags = statusFlags
            if ((statusFlags and BLE_FLAG_LOCKED_OUT) != 0) {
                throw GateApiException(
                    "ERR_LOCKED_OUT",
                    "连续验证失败，安全退避保护中（请稍候或重启设备解除）",
                    10_000L
                )
            }

            val nonce = infoBytes.copyOfRange(8, 20)
            val frame = frameBuilder(nonce)

            val chunks = BleChunker.chunk(frame, session.mtu)
            for ((idx, pkt) in chunks.withIndex()) {
                if (idx == chunks.lastIndex) {
                    onBeforeSend()
                }
                waiters.writeAck.reset()
                val initiated = writeCharacteristicCompat(session.gatt, session.chrTx, pkt)
                if (!initiated) throw GateApiException("ERR_BLE_WRITE", "BLE 分包写入失败")
                val ok = withTimeoutOrNull(timing.writeAckTimeoutMs) { waiters.writeAck.await() } ?: false
                if (!ok) throw GateApiException("ERR_BLE_WRITE", "BLE 分包确认失败")
            }

            val resp = withTimeoutOrNull(timing.responseTimeoutMs) { waiters.responseFrame.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "等待门控 BLE 回执超时")

            return BleExchangeResult(
                responseBytes = resp,
                rssi = session.rssi,
                mtu = session.mtu,
                statusFlags = statusFlags,
                totalMs = System.currentTimeMillis() - startMs
            )
        } finally {
            session.installWaiters(null)
        }
    }

    private fun refreshGattCache(gatt: BluetoothGatt) {
        try {
            val method = gatt.javaClass.getMethod("refresh")
            method.invoke(gatt)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                value,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(characteristic)
        }
    }

    private class ExchangeWaiters {
        val infoRead = CompletableDeferred<ByteArray>()
        val writeAck = MutableWriteAck()
        val responseFrame = CompletableDeferred<ByteArray>()
        private val reassembler = BleChunker.BleReassembler(GateCrypto.MAX_RESP_FRAME_LEN)

        fun completeInfo(bytes: ByteArray) {
            if (!infoRead.isCompleted) infoRead.complete(bytes)
        }

        fun failInfo(ex: Throwable) {
            if (!infoRead.isCompleted) infoRead.completeExceptionally(ex)
        }

        fun completeWrite(ok: Boolean) {
            writeAck.complete(ok)
        }

        fun feedNotify(data: ByteArray) {
            reassembler.feed(data)?.let {
                if (!responseFrame.isCompleted) responseFrame.complete(it)
            }
        }

        fun fail(ex: Throwable) {
            if (!infoRead.isCompleted) infoRead.completeExceptionally(ex)
            if (!responseFrame.isCompleted) responseFrame.completeExceptionally(ex)
            writeAck.complete(false)
        }
    }

    private class WarmGattSession(
        val deviceKey: String,
        val gatt: BluetoothGatt,
        val chrInfo: BluetoothGattCharacteristic,
        val chrTx: BluetoothGattCharacteristic,
        val mtu: Int,
        val rssi: Int?,
        @Volatile var expiresAtMs: Long,
        val installWaiters: (ExchangeWaiters?) -> Unit,
        @Volatile var alive: Boolean = true
    )

    private class MutableWriteAck {
        @Volatile
        private var d: CompletableDeferred<Boolean> = CompletableDeferred()

        fun reset() {
            d = CompletableDeferred()
        }

        fun complete(ok: Boolean) {
            if (!d.isCompleted) d.complete(ok)
        }

        suspend fun await(): Boolean = d.await()
    }

    companion object {
        val SVC_UUID: UUID = UUID.fromString("7b9a0001-4d4a-4741-9445-503247415445")
        val CHR_INFO_UUID: UUID = UUID.fromString("7b9a0002-4d4a-4741-9445-503247415445")
        val CHR_TX_UUID: UUID = UUID.fromString("7b9a0003-4d4a-4741-9445-503247415445")
        val CHR_RX_UUID: UUID = UUID.fromString("7b9a0004-4d4a-4741-9445-503247415445")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val SVC_DATA_PARCEL_UUID: ParcelUuid = ParcelUuid.fromString("00004d4a-0000-1000-8000-00805f9b34fb")

        const val BLE_FLAG_WIFI_STA = 1 shl 0
        const val BLE_FLAG_AP_ON = 1 shl 1
        const val BLE_FLAG_PAIR_OPEN = 1 shl 2
        const val BLE_FLAG_LOCKED_OUT = 1 shl 5
        const val BLE_FLAG_SLOT0_BOUND = 1 shl 6

        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val MTU_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val INTER_OP_GAP_MS = 120L
        const val FRESH_BROADCAST_TTL_MS = 12_000L
        const val WARM_REUSE_TTL_MS = 12_000L
        const val MIN_CONT_RESTART_GAP_MS = 10_000L

        fun formatFlagsShort(flags: Int): String {
            val parts = ArrayList<String>(4)
            if ((flags and BLE_FLAG_WIFI_STA) != 0) parts.add("STA")
            if ((flags and BLE_FLAG_AP_ON) != 0) parts.add("AP")
            if ((flags and BLE_FLAG_PAIR_OPEN) != 0) parts.add("配对窗开")
            if ((flags and BLE_FLAG_LOCKED_OUT) != 0) parts.add("安全退避")
            return if (parts.isEmpty()) "待机" else parts.joinToString("/")
        }

        fun formatScanError(errorCode: Int): String = BleTimingProfile.formatScanError(errorCode)

        @SuppressLint("MissingPermission")
        fun formatServicesShort(gatt: BluetoothGatt): String = try {
            val list = gatt.services
            if (list.isEmpty()) {
                "[]"
            } else {
                val head = list.take(3).joinToString(",") { it.uuid.toString().take(8) }
                if (list.size > 3) "[$head,+${list.size - 3}]" else "[$head]"
            }
        } catch (_: Exception) {
            "[?]"
        }
    }
}
