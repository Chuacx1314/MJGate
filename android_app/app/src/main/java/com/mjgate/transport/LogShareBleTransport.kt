package com.mjgate.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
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
import com.mjgate.model.BleLogTransferProtocol
import com.mjgate.model.BleShareProtocol
import com.mjgate.model.GateApiException
import com.mjgate.service.RfScanCoordinator
import com.mjgate.service.TopwayCarPowerHelper
import com.mjgate.util.AppEventLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class DiscoveredLogReceiver(
    val address: String,
    val label: String,
    val rssi: Int,
    val device: BluetoothDevice
)

/**
 * Peer-to-peer BLE redacted log transfer:
 * - Receiver (Phone): GATT Server + BLE Advertiser displaying a 6-digit one-time PIN.
 * - Sender (Car Head Unit): GATT Client scanning LOG_SVC_UUID (works even when the car cannot advertise!),
 *   authenticating with the 6-digit PIN, and pushing a GZIP-compressed AES-128-GCM log frame
 *   compatible with Android 6.0.1 MTU=23 (12ms throttle) through Android 15.
 */
class LogShareBleTransport(context: Context) {
    private val appContext = context.applicationContext

    fun hasAdvertisePermissions(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    fun hasScanPermissions(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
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

    fun canReceive(): String? {
        val adapter = getAdapter() ?: return "设备无蓝牙适配器"
        if (!hasAdvertisePermissions()) return "缺少蓝牙广播/连接权限，请在系统设置中授权"
        val enabled = try { adapter.isEnabled } catch (_: SecurityException) { false }
        if (!enabled) return "请先开启手机蓝牙"
        val adv = try { adapter.bluetoothLeAdvertiser } catch (_: Exception) { null }
        if (adv == null) return "当前手机硬件不支持 BLE 外设广播"
        return null
    }

    fun canSend(): String? {
        val adapter = getAdapter() ?: return "设备无蓝牙适配器"
        if (!hasScanPermissions()) return "缺少蓝牙扫描/连接权限"
        val enabled = try { adapter.isEnabled } catch (_: SecurityException) { false }
        if (!enabled) return "请先开启蓝牙"
        return null
    }

    /** Phone-side GATT Server session waiting for one encrypted GZIP log push. */
    class ReceiverSession internal constructor(
        private val context: Context,
        val sessionPin: String,
        private val onStatus: (String) -> Unit,
        private val onLogReceived: (String) -> Unit,
        private val onError: (String) -> Unit
    ) {
        private val sessionNonce = BleShareProtocol.generateNonce()
        private val noncePacket = BleShareProtocol.buildNoncePacket(sessionNonce)
        private val failedAttempts = AtomicInteger(0)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stopped = AtomicBoolean(false)
        private val completed = AtomicBoolean(false)
        private val advStarted = AtomicBoolean(false)
        private val reassemblers = ConcurrentHashMap<String, BleChunker.BleReassembler>()
        private val peerMtus = ConcurrentHashMap<String, Int>()
        private val subscribedPeers = ConcurrentHashMap<String, Boolean>()
        private val notifyWaiterLock = Any()
        @Volatile
        private var notifyAck: CompletableDeferred<Int>? = null

        private var gattServer: BluetoothGattServer? = null
        private var advertiser: BluetoothLeAdvertiser? = null
        private var respChr: BluetoothGattCharacteristic? = null
        private var pendingAdvSettings: AdvertiseSettings? = null
        private var pendingAdvData: AdvertiseData? = null
        private var pendingScanRespData: AdvertiseData? = null

        private val advCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                onStatus("正在广播 · 等待车机连接并输入 6 位码")
            }

            override fun onStartFailure(errorCode: Int) {
                onError("蓝牙广播启动失败 (code=$errorCode)，请改用扫码导出")
                stop()
            }
        }

        private val serverCallback = object : BluetoothGattServerCallback() {
            @SuppressLint("MissingPermission")
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                if (stopped.get() || service.uuid != BleLogTransferProtocol.LOG_SVC_UUID) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onError("注册日志接收服务失败 (status=$status)")
                    stop()
                    return
                }
                startAdvertisingAfterServiceAdded()
            }

            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    peerMtus.putIfAbsent(device.address, 23)
                    reassemblers[device.address] = BleChunker.BleReassembler(BleLogTransferProtocol.MAX_LOG_FRAME_LEN)
                    if (!completed.get()) onStatus("车机已连接 · 等待接收日志")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    reassemblers.remove(device.address)
                    peerMtus.remove(device.address)
                    subscribedPeers.remove(device.address)
                    if (!stopped.get() && !completed.get()) {
                        onStatus("正在广播 · 等待车机连接并输入 6 位码")
                    }
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                if (mtu >= 23) peerMtus[device.address] = mtu
            }

            @SuppressLint("MissingPermission")
            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic
            ) {
                val server = gattServer ?: return
                if (characteristic.uuid == BleLogTransferProtocol.LOG_NONCE_UUID) {
                    val slice = if (offset in 0 until noncePacket.size) {
                        noncePacket.copyOfRange(offset, noncePacket.size)
                    } else {
                        ByteArray(0)
                    }
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                } else {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) {
                val server = gattServer ?: return
                val isCccd = descriptor.uuid == BleLogTransferProtocol.CCCD_UUID
                val chrUuid = descriptor.characteristic?.uuid
                val matchesResp = chrUuid == null || chrUuid == BleLogTransferProtocol.LOG_RESP_UUID
                AppEventLog.record(
                    "LOGTX",
                    "RX cccd isCccd=$isCccd match=$matchesResp respNeed=$responseNeeded valLen=${value?.size ?: -1}"
                )
                if (isCccd && matchesResp) {
                    val enable = value != null && value.isNotEmpty() && (value[0].toInt() and 0x01) != 0
                    subscribedPeers[device.address] = enable
                    if (responseNeeded) {
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                    }
                } else if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                }
            }

            @SuppressLint("MissingPermission")
            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?
            ) {
                val server = gattServer ?: return
                if (characteristic.uuid != BleLogTransferProtocol.LOG_REQ_UUID || value == null) {
                    if (responseNeeded) {
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                    }
                    return
                }
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                if (completed.get() || stopped.get()) return
                val asm = reassemblers.getOrPut(device.address) {
                    BleChunker.BleReassembler(BleLogTransferProtocol.MAX_LOG_FRAME_LEN)
                }
                val frame = asm.feed(value) ?: return
                scope.launch { handleLogFrame(device, frame) }
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) {
                synchronized(notifyWaiterLock) {
                    notifyAck?.complete(status)
                    notifyAck = null
                }
            }
        }

        private suspend fun handleLogFrame(device: BluetoothDevice, frame: ByteArray) {
            val logText = BleLogTransferProtocol.openLogPush(sessionPin, sessionNonce, frame)
            if (logText == null) {
                val tries = failedAttempts.incrementAndGet()
                val left = (BleLogTransferProtocol.MAX_PIN_ATTEMPTS - tries).coerceAtLeast(0)
                if (left <= 0) {
                    sendChunkedNotify(device, BleLogTransferProtocol.makeLockedMarker())
                    onError("配对码连续错误 ${BleLogTransferProtocol.MAX_PIN_ATTEMPTS} 次，已自动终止")
                    stop()
                } else {
                    sendChunkedNotify(device, BleLogTransferProtocol.makeAuthFailedMarker(left))
                    onStatus("配对码错误，剩余 $left 次机会")
                }
                return
            }
            val ack = BleLogTransferProtocol.sealAck(sessionPin, sessionNonce, logText.length)
            sendChunkedNotify(device, ack)
            completed.set(true)
            onStatus("已收到日志（${logText.length} 字符）")
            delay(350L)
            onLogReceived(logText)
            stop()
        }

        @SuppressLint("MissingPermission")
        private suspend fun sendChunkedNotify(device: BluetoothDevice, payload: ByteArray): Boolean {
            val server = gattServer ?: return false
            val chr = respChr ?: return false
            if (subscribedPeers[device.address] != true) return false
            val mtu = peerMtus[device.address] ?: 23
            val chunks = BleChunker.chunk(payload, mtu)
            for ((idx, pkt) in chunks.withIndex()) {
                if (stopped.get()) return false
                val waiter = CompletableDeferred<Int>()
                synchronized(notifyWaiterLock) { notifyAck = waiter }
                val ok = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        server.notifyCharacteristicChanged(device, chr, false, pkt) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        chr.value = pkt
                        @Suppress("DEPRECATION")
                        server.notifyCharacteristicChanged(device, chr, false)
                    }
                } catch (_: Exception) {
                    false
                }
                if (!ok) return false
                val st = withTimeoutOrNull(2500L) { waiter.await() } ?: return false
                if (st != BluetoothGatt.GATT_SUCCESS) return false
                if (mtu <= 23 && idx < chunks.lastIndex) delay(12L)
            }
            return true
        }

        @SuppressLint("MissingPermission")
        fun start(): String? {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                ?: return "无法访问蓝牙服务"
            val adapter = bm.adapter ?: return "设备无蓝牙适配器"
            val adv = adapter.bluetoothLeAdvertiser ?: return "不支持 BLE 外设广播"
            val server = bm.openGattServer(context, serverCallback) ?: return "无法创建 BLE GATT 服务"
            gattServer = server

            val svc = BluetoothGattService(
                BleLogTransferProtocol.LOG_SVC_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            val chrNonce = BluetoothGattCharacteristic(
                BleLogTransferProtocol.LOG_NONCE_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val chrReq = BluetoothGattCharacteristic(
                BleLogTransferProtocol.LOG_REQ_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val chrResp = BluetoothGattCharacteristic(
                BleLogTransferProtocol.LOG_RESP_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0
            )
            chrResp.addDescriptor(
                BluetoothGattDescriptor(
                    BleLogTransferProtocol.CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )
            svc.addCharacteristic(chrNonce)
            svc.addCharacteristic(chrReq)
            svc.addCharacteristic(chrResp)
            respChr = chrResp
            advertiser = adv

            pendingAdvSettings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true)
                .setTimeout(0)
                .build()
            pendingAdvData = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(ParcelUuid(BleLogTransferProtocol.LOG_SVC_UUID))
                .build()
            pendingScanRespData = AdvertiseData.Builder()
                .setIncludeDeviceName(true)
                .build()

            val added = try {
                server.addService(svc)
            } catch (e: Exception) {
                stop()
                return "注册日志服务失败：${e.message}"
            }
            if (!added) {
                stop()
                return "注册日志服务失败"
            }
            onStatus("正在初始化蓝牙日志接收服务...")
            return null
        }

        @SuppressLint("MissingPermission")
        private fun startAdvertisingAfterServiceAdded() {
            if (stopped.get() || !advStarted.compareAndSet(false, true)) return
            val adv = advertiser ?: return
            val settings = pendingAdvSettings ?: return
            val data = pendingAdvData ?: return
            val scanResp = pendingScanRespData
            try {
                if (scanResp != null) {
                    adv.startAdvertising(settings, data, scanResp, advCallback)
                } else {
                    adv.startAdvertising(settings, data, advCallback)
                }
            } catch (_: Exception) {
                try {
                    adv.startAdvertising(settings, data, advCallback)
                } catch (e: Exception) {
                    onError("启动蓝牙广播失败：${e.message}")
                    stop()
                }
            }
        }

        @SuppressLint("MissingPermission")
        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            try { advertiser?.stopAdvertising(advCallback) } catch (_: Exception) {}
            advertiser = null
            try { gattServer?.close() } catch (_: Exception) {}
            gattServer = null
            scope.cancel()
        }
    }

    fun startReceiverSession(
        onStatus: (String) -> Unit,
        onLogReceived: (String) -> Unit,
        onError: (String) -> Unit
    ): Pair<ReceiverSession?, String?> {
        canReceive()?.let { return null to it }
        val pin = BleShareProtocol.generateSessionPin()
        val session = ReceiverSession(appContext, pin, onStatus, onLogReceived, onError)
        val err = session.start()
        return if (err == null) session to null else null to err
    }

    @SuppressLint("MissingPermission")
    suspend fun scanForReceivers(
        timeoutMs: Long = 7000L,
        bleGattForPause: BleGattTransport? = null
    ): List<DiscoveredLogReceiver> = withContext(Dispatchers.IO) {
        canSend()?.let { throw GateApiException("ERR_BLE_UNAVAILABLE", it) }
        val adapter = getAdapter() ?: throw GateApiException("ERR_BLE_UNAVAILABLE", "无蓝牙适配器")

        // Pause background Wi-Fi/BLE scans on 2.4GHz single-chip car head units during log discovery
        bleGattForPause?.stopContinuousPresenceListener("log_scan")
        RfScanCoordinator.pauseBackgroundScans(12_000L)
        delay(180L)

        val found = ConcurrentHashMap<String, DiscoveredLogReceiver>()
        val scanner = try { adapter.bluetoothLeScanner } catch (_: Exception) { null }
        val t0 = System.currentTimeMillis()

        if (scanner != null && !BleScanFallbackPolicy.shouldPreferLegacyForSdk(Build.VERSION.SDK_INT)) {
            val done = CompletableDeferred<Unit>()
            val seenAdv = AtomicInteger(0)
            var scanErrorCode: Int? = null
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    seenAdv.incrementAndGet()
                    val dev = result.device ?: return
                    val rawAd = BleAdParser.parse(result.scanRecord?.bytes)
                    val hasUuid = (result.scanRecord?.serviceUuids?.any { it.uuid == BleLogTransferProtocol.LOG_SVC_UUID } == true) ||
                        rawAd.serviceUuids128.contains(BleLogTransferProtocol.LOG_SVC_UUID)
                    if (!hasUuid) return
                    val label = try {
                        result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                            ?: dev.name?.takeIf { it.isNotBlank() }
                            ?: rawAd.localName
                            ?: "MJGate 接收手机"
                    } catch (_: SecurityException) {
                        rawAd.localName ?: "MJGate 接收手机"
                    }
                    found[dev.address] = DiscoveredLogReceiver(dev.address, label, result.rssi, dev)
                }

                override fun onScanFailed(errorCode: Int) {
                    scanErrorCode = errorCode
                    done.complete(Unit)
                }
            }
            try {
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                RfScanCoordinator.recordBleScanStarted()
                scanner.startScan(null, settings, cb)
                withTimeoutOrNull(timeoutMs) { done.await() }
            } catch (e: CancellationException) {
                try { scanner.stopScan(cb) } catch (_: Exception) {}
                throw e
            } catch (_: Exception) {
            } finally {
                if (scanErrorCode == null) {
                    try { scanner.stopScan(cb) } catch (_: Exception) {}
                }
            }
            val err = scanErrorCode
            AppEventLog.record(
                "LOGTX",
                "scan mode=modern seen=${seenAdv.get()} matched=${found.size} err=${err ?: 0} elapsed=${System.currentTimeMillis() - t0}ms"
            )
            if (err == null && found.isNotEmpty()) {
                return@withContext found.values.sortedByDescending { it.rssi }
            }
            if (err != null && BleScanFallbackPolicy.shouldFallbackToLegacy(err)) {
                BleScanFallbackPolicy.recordLegacyFallback(err)
                AppEventLog.record("LOGTX", "日志扫描 code=$err，自动回退 legacy startLeScan")
            } else if (err == null && seenAdv.get() == 0) {
                BleScanFallbackPolicy.recordSilentEmptyFallback()
                AppEventLog.record("LOGTX", "日志扫描 0 包，自动回退 legacy startLeScan")
            } else if (err != null) {
                throw GateApiException("ERR_BLE_SCAN", BleTimingProfile.formatScanError(err))
            } else {
                return@withContext emptyList()
            }
            delay(200L)
        }

        // Legacy API 23 scan with 1 automatic retry when nothing matched
        val attempts = longArrayOf(timeoutMs, 3500L)
        for ((idx, winMs) in attempts.withIndex()) {
            if (idx > 0) delay(250L)
            val seenAdv = AtomicInteger(0)
            @Suppress("DEPRECATION")
            val leCb = BluetoothAdapter.LeScanCallback { dev, rssi, scanRecord ->
                seenAdv.incrementAndGet()
                if (dev == null) return@LeScanCallback
                val ad = BleAdParser.parse(scanRecord)
                if (!ad.serviceUuids128.contains(BleLogTransferProtocol.LOG_SVC_UUID)) return@LeScanCallback
                val label = try {
                    dev.name?.takeIf { it.isNotBlank() } ?: ad.localName ?: "MJGate 接收手机"
                } catch (_: SecurityException) {
                    ad.localName ?: "MJGate 接收手机"
                }
                found[dev.address] = DiscoveredLogReceiver(dev.address, label, rssi, dev)
            }
            val startedAt = System.currentTimeMillis()
            var ok = false
            try {
                RfScanCoordinator.recordBleScanStarted()
                @Suppress("DEPRECATION")
                ok = adapter.startLeScan(leCb)
                if (ok) delay(winMs)
            } finally {
                if (ok) {
                    try {
                        @Suppress("DEPRECATION")
                        adapter.stopLeScan(leCb)
                    } catch (_: Exception) {}
                }
            }
            AppEventLog.record(
                "LOGTX",
                "scan mode=legacy#${idx + 1} ok=$ok seen=${seenAdv.get()} matched=${found.size} elapsed=${System.currentTimeMillis() - startedAt}ms"
            )
            if (found.isNotEmpty()) {
                return@withContext found.values.sortedByDescending { it.rssi }
            }
            if (!ok && idx == attempts.lastIndex) {
                BleScanFallbackPolicy.recordLegacyStartFailed()
                // Mutual fallback: on Android 6.0.1 startLeScan shares GattService slots and can return false;
                // give BluetoothLeScanner one final try before reporting failure.
                if (scanner != null) {
                    AppEventLog.record("LOGTX", "legacy startLeScan returned false, retrying modern scanner")
                    delay(180L)
                    val done = CompletableDeferred<Unit>()
                    val seenAdv = AtomicInteger(0)
                    var modernErr: Int? = null
                    val cb = object : ScanCallback() {
                        override fun onScanResult(callbackType: Int, result: ScanResult) {
                            seenAdv.incrementAndGet()
                            val dev = result.device ?: return
                            val rawAd = BleAdParser.parse(result.scanRecord?.bytes)
                            val hasUuid = (result.scanRecord?.serviceUuids?.any { it.uuid == BleLogTransferProtocol.LOG_SVC_UUID } == true) ||
                                rawAd.serviceUuids128.contains(BleLogTransferProtocol.LOG_SVC_UUID)
                            if (!hasUuid) return
                            val label = try {
                                result.scanRecord?.deviceName?.takeIf { it.isNotBlank() }
                                    ?: dev.name?.takeIf { it.isNotBlank() }
                                    ?: rawAd.localName
                                    ?: "MJGate 接收手机"
                            } catch (_: SecurityException) {
                                rawAd.localName ?: "MJGate 接收手机"
                            }
                            found[dev.address] = DiscoveredLogReceiver(dev.address, label, result.rssi, dev)
                        }

                        override fun onScanFailed(errorCode: Int) {
                            modernErr = errorCode
                            done.complete(Unit)
                        }
                    }
                    try {
                        val settings = ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build()
                        RfScanCoordinator.recordBleScanStarted()
                        scanner.startScan(null, settings, cb)
                        withTimeoutOrNull(timeoutMs) { done.await() }
                    } catch (e: CancellationException) {
                        try { scanner.stopScan(cb) } catch (_: Exception) {}
                        throw e
                    } catch (_: Exception) {
                    } finally {
                        if (modernErr == null) {
                            try { scanner.stopScan(cb) } catch (_: Exception) {}
                        }
                    }
                    AppEventLog.record(
                        "LOGTX",
                        "scan mode=modern_retry seen=${seenAdv.get()} matched=${found.size} err=${modernErr ?: 0}"
                    )
                    if (found.isNotEmpty()) {
                        return@withContext found.values.sortedByDescending { it.rssi }
                    }
                    if (modernErr != null) {
                        throw GateApiException(
                            "ERR_BLE_SCAN",
                            "系统蓝牙扫描器暂不可用（legacy=false, modern=code=$modernErr），请重启系统蓝牙或改用扫码导出"
                        )
                    }
                    return@withContext emptyList()
                }
                throw GateApiException(
                    "ERR_BLE_SCAN",
                    "legacy BLE 扫描启动失败，请重启系统蓝牙或改用扫码导出"
                )
            }
        }
        emptyList()
    }

    @SuppressLint("MissingPermission")
    suspend fun pushLog(
        device: BluetoothDevice,
        pin: String,
        logText: String,
        bleGattForPause: BleGattTransport? = null,
        onProgress: ((String) -> Unit)? = null
    ): Int = withContext(Dispatchers.IO) {
        val cleanPin = pin.trim()
        if (cleanPin.length != 6 || cleanPin.any { !it.isDigit() }) {
            throw GateApiException("ERR_BAD_PARAM", "请输入 6 位数字配对码")
        }
        canSend()?.let { throw GateApiException("ERR_BLE_UNAVAILABLE", it) }
        val timing = BleTimingProfile.forSdk(
            Build.VERSION.SDK_INT,
            isTopwayHeadUnit = TopwayCarPowerHelper.isTopwayServiceInstalled(appContext)
        )
        bleGattForPause?.stopContinuousPresenceListener("log_tx")
        RfScanCoordinator.pauseBackgroundScans(20_000L)
        if (timing.postScanDelayMs > 0L) delay(timing.postScanDelayMs)

        var lastErr: Exception? = null
        for (sessionAttempt in 0..1) {
            if (sessionAttempt == 1) {
                onProgress?.invoke("连接不稳定，正在重试一次...")
                delay(450L)
            }
            try {
                return@withContext pushLogOnce(device, cleanPin, logText, timing, onProgress)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GateApiException) {
                lastErr = e
                val retryable = e.code == "ERR_BLE_CCCD" || e.code == "ERR_BLE_CONNECT" ||
                    e.code == "ERR_BLE_SERVICE" || e.code == "ERR_BLE_DISCONNECTED"
                if (!retryable || sessionAttempt == 1) throw e
                AppEventLog.record("LOGTX", "attempt=1 failed (${e.code}: ${e.message}), retrying once")
            } catch (e: Exception) {
                lastErr = e
                if (sessionAttempt == 1) throw e
            }
        }
        throw lastErr ?: GateApiException("ERR_BLE_CONNECT", "蓝牙发送失败")
    }

    @SuppressLint("MissingPermission")
    private suspend fun pushLogOnce(
        device: BluetoothDevice,
        cleanPin: String,
        logText: String,
        timing: BleTimingProfile,
        onProgress: ((String) -> Unit)?
    ): Int {
        var activeGatt: BluetoothGatt? = null
        val connected = CompletableDeferred<Boolean>()
        var discoverDef: CompletableDeferred<Int>? = null
        val mtuDef = CompletableDeferred<Int>()
        val cccdDefRef = AtomicReference<CompletableDeferred<Int>?>(null)
        val nonceDef = CompletableDeferred<ByteArray?>()
        val respComplete = CompletableDeferred<ByteArray>()
        val reassembler = BleChunker.BleReassembler(GateCrypto.MAX_FRAME_LEN)
        val activeWriteAck = AtomicReference<CompletableDeferred<Boolean>?>(null)

        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    connected.complete(true)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    AppEventLog.record("LOGTX", "disconnected status=$status")
                    if (!connected.isCompleted) connected.complete(false)
                    if (!respComplete.isCompleted) respComplete.completeExceptionally(GateApiException("ERR_BLE_DISCONNECTED", "蓝牙连接已断开 (status=$status)"))
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                discoverDef?.complete(status)
            }

            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtuDef.complete(mtu) else mtuDef.complete(23)
            }

            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                cccdDefRef.getAndSet(null)?.complete(status)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    @Suppress("DEPRECATION")
                    nonceDef.complete(c.value?.copyOf())
                } else {
                    nonceDef.complete(null)
                }
            }

            override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
                nonceDef.complete(if (status == BluetoothGatt.GATT_SUCCESS) value.copyOf() else null)
            }

            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                activeWriteAck.getAndSet(null)?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                val v = c.value?.copyOf() ?: return
                reassembler.feed(v)?.let { respComplete.complete(it) }
            }

            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
                reassembler.feed(value)?.let { respComplete.complete(it) }
            }
        }

        try {
            onProgress?.invoke("正在连接手机...")
            activeGatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(appContext, false, cb, BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(appContext, false, cb)
            }
            val gatt = activeGatt ?: throw GateApiException("ERR_BLE_CONNECT", "无法建立 GATT 连接")
            if (withTimeoutOrNull(timing.connectTimeoutMs) { connected.await() } != true) {
                throw GateApiException("ERR_BLE_CONNECT", "连接手机失败或超时")
            }
            try {
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            } catch (_: Exception) {
            }
            if (timing.postConnectDelayMs > 0L) delay(timing.postConnectDelayMs)

            onProgress?.invoke("正在发现日志接收服务...")
            var svc: BluetoothGattService? = null
            for (attempt in 0..1) {
                if (attempt == 1) {
                    try { gatt.javaClass.getMethod("refresh").invoke(gatt) } catch (_: Exception) {}
                    delay(500L)
                }
                val def = CompletableDeferred<Int>()
                discoverDef = def
                if (!gatt.discoverServices()) continue
                val st = withTimeoutOrNull(timing.discoverTimeoutMs) { def.await() } ?: -2
                if (st == BluetoothGatt.GATT_SUCCESS) {
                    svc = gatt.getService(BleLogTransferProtocol.LOG_SVC_UUID)
                    if (svc != null) break
                }
            }
            if (svc == null) throw GateApiException("ERR_BLE_SERVICE", "未找到 MJGate 日志接收服务")

            val chrNonce = svc.getCharacteristic(BleLogTransferProtocol.LOG_NONCE_UUID)
            val chrReq = svc.getCharacteristic(BleLogTransferProtocol.LOG_REQ_UUID)
            val chrResp = svc.getCharacteristic(BleLogTransferProtocol.LOG_RESP_UUID)
            if (chrNonce == null || chrReq == null || chrResp == null) {
                throw GateApiException("ERR_BLE_SERVICE", "日志接收特征缺失")
            }

            if (timing.skipMtuNegotiation) {
                delay(150L)
            }
            val mtu = if (timing.skipMtuNegotiation) {
                23
            } else {
                try {
                    if (gatt.requestMtu(247)) withTimeoutOrNull(timing.mtuTimeoutMs) { mtuDef.await() } ?: 23 else 23
                } catch (_: Exception) {
                    23
                }
            }

            gatt.setCharacteristicNotification(chrResp, true)
            delay(120L)
            val cccd = chrResp.getDescriptor(BleLogTransferProtocol.CCCD_UUID)
                ?: throw GateApiException("ERR_BLE_CCCD", "缺少通知描述符")
            var cccdDone = false
            var lastCccdInit = false
            var lastCccdStatus: Int? = null
            for (attempt in 0..1) {
                if (attempt == 1) delay(200L)
                val waitDef = CompletableDeferred<Int>()
                cccdDefRef.set(waitDef)
                val initiated = try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        gatt.writeDescriptor(cccd)
                    }
                } catch (_: Exception) {
                    false
                }
                lastCccdInit = initiated
                val st = if (initiated) withTimeoutOrNull(timing.cccdTimeoutMs) { waitDef.await() } else null
                lastCccdStatus = st
                AppEventLog.record("LOGTX", "CCCD attempt=${attempt + 1} init=$initiated status=${st ?: "timeout"}")
                if (initiated && st == BluetoothGatt.GATT_SUCCESS) {
                    cccdDone = true
                    break
                }
            }
            if (!cccdDone) {
                throw GateApiException(
                    "ERR_BLE_CCCD",
                    "订阅接收回执失败 (init=$lastCccdInit, status=${lastCccdStatus ?: "timeout"})"
                )
            }

            if (!gatt.readCharacteristic(chrNonce)) {
                throw GateApiException("ERR_BLE_READ", "读取配对随机数失败")
            }
            val noncePkt = withTimeoutOrNull(timing.readInfoTimeoutMs) { nonceDef.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "读取配对随机数超时")
            val sessionNonce = BleShareProtocol.parseNoncePacket(noncePkt)

            val reqFrame = BleLogTransferProtocol.sealLogPush(cleanPin, sessionNonce, logText)
            val chunks = BleChunker.chunk(reqFrame, mtu)
            AppEventLog.record("LOGTX", "BLE push bytes=${reqFrame.size} chunks=${chunks.size} mtu=$mtu")

            for ((idx, pkt) in chunks.withIndex()) {
                if (idx == 0 || idx % 15 == 0 || idx == chunks.lastIndex) {
                    onProgress?.invoke("正在推送压缩日志 (${idx + 1}/${chunks.size})...")
                }
                val ack = CompletableDeferred<Boolean>()
                activeWriteAck.set(ack)
                val initiated = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeCharacteristic(chrReq, pkt, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    chrReq.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    chrReq.value = pkt
                    @Suppress("DEPRECATION")
                    gatt.writeCharacteristic(chrReq)
                }
                if (!initiated) throw GateApiException("ERR_BLE_WRITE", "写入日志分包失败 (${idx + 1}/${chunks.size})")
                val ok = withTimeoutOrNull(2500L) { ack.await() } ?: false
                if (!ok) throw GateApiException("ERR_BLE_WRITE", "日志分包确认超时 (${idx + 1}/${chunks.size})")
                if (mtu <= 23 && idx < chunks.lastIndex) delay(12L)
            }

            onProgress?.invoke("等待手机校验确认...")
            val resp = withTimeoutOrNull(10_000L) { respComplete.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "等待手机确认超时")
            if (resp.size == 2 && resp[0] == BleLogTransferProtocol.CTRL_AUTH_FAILED) {
                val left = resp[1].toInt() and 0xFF
                throw GateApiException("ERR_AUTH_FAILED", "配对码错误，还可重试 $left 次")
            }
            if (resp.size == 2 && resp[0] == BleLogTransferProtocol.CTRL_LOCKED) {
                throw GateApiException("ERR_LOCKED_OUT", "配对码连续错误过多，手机端已终止本次接收")
            }
            return BleLogTransferProtocol.openVerifiedAck(cleanPin, sessionNonce, resp)
        } finally {
            try { activeGatt?.disconnect() } catch (_: Exception) {}
            try { activeGatt?.close() } catch (_: Exception) {}
        }
    }
}
