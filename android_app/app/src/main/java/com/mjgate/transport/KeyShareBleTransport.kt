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
import com.mjgate.model.BleAdParser
import com.mjgate.model.BleShareProtocol
import com.mjgate.model.GateApiException
import com.mjgate.model.ShareToken
import com.mjgate.service.RfScanCoordinator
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

data class DiscoveredShareSender(
    val address: String,
    val label: String,
    val rssi: Int,
    val device: BluetoothDevice
)

/**
 * Peer-to-peer BLE key transfer (Admin Phone GATT Server -> Car Head Unit GATT Client).
 * Compatible with Android 6.0.1 (MTU=23) through Android 15 (BLUETOOTH_ADVERTISE/SCAN/CONNECT).
 */
class KeyShareBleTransport(context: Context) {
    private val appContext = context.applicationContext

    fun hasAdvertisePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasScanPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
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

    fun canAdvertise(): String? {
        val adapter = getAdapter() ?: return "设备无蓝牙适配器"
        if (!hasAdvertisePermissions()) return "缺少蓝牙广播/连接权限，请在系统设置中授权"
        val enabled = try { adapter.isEnabled } catch (_: SecurityException) { false }
        if (!enabled) return "请先开启手机蓝牙"
        val adv = try { adapter.bluetoothLeAdvertiser } catch (_: Exception) { null }
        if (adv == null) return "当前手机硬件不支持 BLE 外设广播"
        return null
    }

    fun canScan(): String? {
        val adapter = getAdapter() ?: return "设备无蓝牙适配器，请改用局域网反向扫码"
        if (!hasScanPermissions()) return "缺少蓝牙扫描/连接权限"
        val enabled = try { adapter.isEnabled } catch (_: SecurityException) { false }
        if (!enabled) return "请先开启蓝牙"
        return null
    }

    fun hasLeScanner(): Boolean {
        val adapter = getAdapter() ?: return false
        return try {
            adapter.isEnabled && adapter.bluetoothLeScanner != null
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Starts a one-shot GATT Server + BLE advertiser carrying [shareToken] protected by [sessionPin].
     * Caller MUST invoke [stop] when the transfer dialog closes.
     */
    class SenderSession internal constructor(
        private val context: Context,
        private val shareToken: String,
        val sessionPin: String,
        private val failedAttempts: AtomicInteger,
        private val onStatus: (String) -> Unit,
        private val onSuccess: () -> Unit,
        private val onError: (String) -> Unit
    ) {
        private val sessionNonce = BleShareProtocol.generateNonce()
        private val noncePacket = BleShareProtocol.buildNoncePacket(sessionNonce)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stopped = AtomicBoolean(false)
        private val completed = AtomicBoolean(false)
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
        private val advStarted = AtomicBoolean(false)

        private val advCallback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                onStatus("正在广播 · 等待车机连接并输入配对码")
            }

            override fun onStartFailure(errorCode: Int) {
                onError("蓝牙广播启动失败 (code=$errorCode)，请改用局域网反向扫码")
                stop()
            }
        }

        private val serverCallback = object : BluetoothGattServerCallback() {
            @SuppressLint("MissingPermission")
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                if (stopped.get() || service.uuid != BleShareProtocol.SHARE_SVC_UUID) return
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    onError("注册 BLE 分享服务失败 (status=$status)，请改用局域网反向扫码")
                    stop()
                    return
                }
                startAdvertisingAfterServiceAdded()
            }

            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    peerMtus.putIfAbsent(device.address, 23)
                    reassemblers[device.address] = BleChunker.BleReassembler(1024)
                    if (!completed.get()) onStatus("车机已连接 · 等待输入配对码")
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    reassemblers.remove(device.address)
                    peerMtus.remove(device.address)
                    subscribedPeers.remove(device.address)
                    if (!stopped.get() && !completed.get()) {
                        onStatus("正在广播 · 等待车机连接并输入配对码")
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
                if (characteristic.uuid == BleShareProtocol.SHARE_NONCE_UUID) {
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
                if (descriptor.uuid == BleShareProtocol.CCCD_UUID &&
                    descriptor.characteristic?.uuid == BleShareProtocol.SHARE_RESP_UUID
                ) {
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
                if (characteristic.uuid != BleShareProtocol.SHARE_REQ_UUID || value == null) {
                    if (responseNeeded) {
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null)
                    }
                    return
                }
                if (responseNeeded) {
                    server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
                if (completed.get() || stopped.get()) return
                val asm = reassemblers.getOrPut(device.address) { BleChunker.BleReassembler(1024) }
                val reqFrame = asm.feed(value) ?: return
                scope.launch {
                    handlePullRequest(device, reqFrame)
                }
            }

            override fun onNotificationSent(device: BluetoothDevice, status: Int) {
                synchronized(notifyWaiterLock) {
                    notifyAck?.complete(status)
                }
            }
        }

        private suspend fun handlePullRequest(device: BluetoothDevice, reqFrame: ByteArray) {
            if (stopped.get() || completed.get()) return
            onStatus("正在校验车机配对码...")
            val ok = BleShareProtocol.verifyPullRequest(sessionPin, sessionNonce, reqFrame)
            if (!ok) {
                val tries = failedAttempts.incrementAndGet()
                val left = (BleShareProtocol.MAX_PIN_ATTEMPTS - tries).coerceAtLeast(0)
                if (left <= 0) {
                    sendChunkedNotify(device, BleShareProtocol.makeLockedMarker())
                    onError("配对码连续错误 ${BleShareProtocol.MAX_PIN_ATTEMPTS} 次，已自动终止本次分享")
                    stop()
                } else {
                    sendChunkedNotify(device, BleShareProtocol.makeAuthFailedMarker(left))
                    onStatus("车机配对码错误，剩余 $left 次机会")
                }
                return
            }

            onStatus("校验通过，正在加密发送密钥...")
            val respFrame = try {
                BleShareProtocol.sealTokenResponse(sessionPin, sessionNonce, shareToken)
            } catch (e: Exception) {
                onError("打包密钥失败：${e.message}")
                stop()
                return
            }
            val sent = sendChunkedNotify(device, respFrame)
            if (sent) {
                completed.set(true)
                onStatus("已安全发送至车机")
                delay(450L)
                onSuccess()
                stop()
            } else {
                onError("蓝牙分包发送中断，请靠近重试或改用反向扫码")
            }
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
                synchronized(notifyWaiterLock) {
                    notifyAck = waiter
                }
                val initiated = try {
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
                if (!initiated) return false
                val status = withTimeoutOrNull(2500L) { waiter.await() } ?: return false
                if (status != BluetoothGatt.GATT_SUCCESS) return false
                if (mtu <= 23 && idx < chunks.lastIndex) {
                    delay(12L)
                }
            }
            return true
        }

        @SuppressLint("MissingPermission")
        fun start(): String? {
            val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                ?: return "无法访问蓝牙服务"
            val adapter = bm.adapter ?: return "设备无蓝牙适配器"
            val adv = adapter.bluetoothLeAdvertiser ?: return "不支持 BLE 外设广播"

            val server = bm.openGattServer(context, serverCallback)
                ?: return "无法创建 BLE GATT 服务"
            gattServer = server

            val svc = BluetoothGattService(
                BleShareProtocol.SHARE_SVC_UUID,
                BluetoothGattService.SERVICE_TYPE_PRIMARY
            )
            val chrNonce = BluetoothGattCharacteristic(
                BleShareProtocol.SHARE_NONCE_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            val chrReq = BluetoothGattCharacteristic(
                BleShareProtocol.SHARE_REQ_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val chrResp = BluetoothGattCharacteristic(
                BleShareProtocol.SHARE_RESP_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0
            )
            val cccd = BluetoothGattDescriptor(
                BleShareProtocol.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
            chrResp.addDescriptor(cccd)
            respChr = chrResp

            svc.addCharacteristic(chrNonce)
            svc.addCharacteristic(chrReq)
            svc.addCharacteristic(chrResp)

            advertiser = adv
            pendingAdvSettings = AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true)
                .setTimeout(180_000)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .build()
            // Omit device name to stay safely inside legacy 31-byte BLE adv packet
            pendingAdvData = AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .setIncludeTxPowerLevel(false)
                .addServiceUuid(ParcelUuid(BleShareProtocol.SHARE_SVC_UUID))
                .build()
            onStatus("正在注册蓝牙分享服务...")
            if (!server.addService(svc)) {
                stop()
                return "注册 BLE 分享服务失败"
            }
            return null
        }

        @SuppressLint("MissingPermission")
        private fun startAdvertisingAfterServiceAdded() {
            if (stopped.get() || !advStarted.compareAndSet(false, true)) return
            val adv = advertiser ?: return
            val settings = pendingAdvSettings ?: return
            val data = pendingAdvData ?: return
            try {
                adv.startAdvertising(settings, data, advCallback)
            } catch (e: Exception) {
                onError("无法启动 BLE 广播：${e.message}")
                stop()
            }
        }

        @SuppressLint("MissingPermission")
        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            try {
                advertiser?.stopAdvertising(advCallback)
            } catch (_: Exception) {
            }
            advertiser = null
            try {
                gattServer?.clearServices()
                gattServer?.close()
            } catch (_: Exception) {
            }
            gattServer = null
            scope.cancel()
        }
    }

    fun startSender(
        shareToken: String,
        sharedPin: String = BleShareProtocol.generateSessionPin(),
        failedAttempts: AtomicInteger = AtomicInteger(0),
        onStatus: (String) -> Unit,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ): Pair<SenderSession?, String?> {
        val checkErr = canAdvertise()
        if (checkErr != null) return null to checkErr
        // Validate token before advertising
        try {
            ShareToken.decode(shareToken)
        } catch (e: Exception) {
            return null to "口令无效：${e.message}"
        }
        val session = SenderSession(appContext, shareToken, sharedPin, failedAttempts, onStatus, onSuccess, onError)
        val startErr = session.start()
        return if (startErr == null) session to null else null to startErr
    }

    @SuppressLint("MissingPermission")
    suspend fun scanSenders(
        timeoutMs: Long = 8000L,
        onFound: (List<DiscoveredShareSender>) -> Unit
    ): List<DiscoveredShareSender> = withContext(Dispatchers.IO) {
        canScan()?.let { throw GateApiException("ERR_BLE_UNAVAILABLE", it) }
        val adapter = getAdapter() ?: throw GateApiException("ERR_BLE_UNAVAILABLE", "设备无蓝牙适配器")
        val scanner = try { adapter.bluetoothLeScanner } catch (_: Exception) { null }
        val found = LinkedHashMap<String, DiscoveredShareSender>()

        if (scanner == null) {
            return@withContext legacyScanSenders(adapter, timeoutMs, found, onFound)
        }
        if (BleScanFallbackPolicy.shouldPreferLegacyForSdk(Build.VERSION.SDK_INT)) {
            try {
                return@withContext legacyScanSenders(adapter, timeoutMs, found, onFound)
            } catch (e: GateApiException) {
                if (e.code != "ERR_BLE_SCAN") throw e
                BleScanFallbackPolicy.recordLegacyStartFailed()
                com.mjgate.util.AppEventLog.record("BLE", "传钥匙 legacy 扫描失败，反试新版 BluetoothLeScanner")
            }
        }
        val scanFailure = CompletableDeferred<Int>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val rawAd = BleAdParser.parse(result.scanRecord?.bytes)
                val hasUuid = (result.scanRecord?.serviceUuids?.any { it.uuid == BleShareProtocol.SHARE_SVC_UUID } == true) ||
                    rawAd.serviceUuids128.contains(BleShareProtocol.SHARE_SVC_UUID)
                if (!hasUuid) return
                val addr = try { dev.address } catch (_: Exception) { return }
                val rawName = try {
                    result.scanRecord?.deviceName ?: rawAd.localName ?: dev.name
                } catch (_: Exception) {
                    rawAd.localName
                }
                val label = rawName?.takeIf { it.isNotBlank() } ?: "MJGate 分享手机 (${addr.takeLast(5)})"
                synchronized(found) {
                    found[addr] = DiscoveredShareSender(addr, label, result.rssi, dev)
                    onFound(found.values.sortedByDescending { it.rssi })
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!scanFailure.isCompleted) scanFailure.complete(errorCode)
            }
        }

        var recordedScanErr: Int? = null
        try {
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            RfScanCoordinator.recordBleScanStarted()
            scanner.startScan(null, settings, cb)
            val errCode = withTimeoutOrNull(timeoutMs) { scanFailure.await() }
            if (errCode != null) {
                recordedScanErr = errCode
                if (BleScanFallbackPolicy.shouldFallbackToLegacy(errCode)) {
                    BleScanFallbackPolicy.recordLegacyFallback(errCode)
                    com.mjgate.util.AppEventLog.record("BLE", "传钥匙扫描 code=$errCode，自动回退 legacy startLeScan")
                    return@withContext legacyScanSenders(adapter, timeoutMs, found, onFound)
                }
                throw GateApiException("ERR_BLE_SCAN", BleGattTransport.formatScanError(errCode))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GateApiException) {
            throw e
        } catch (_: Exception) {
            try { scanner.stopScan(cb) } catch (_: Exception) {}
            return@withContext legacyScanSenders(adapter, timeoutMs, found, onFound)
        } finally {
            if (recordedScanErr == null) {
                try {
                    scanner.stopScan(cb)
                } catch (_: Exception) {
                }
            }
        }
        synchronized(found) {
            found.values.sortedByDescending { it.rssi }
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun legacyScanSenders(
        adapter: BluetoothAdapter,
        timeoutMs: Long,
        found: LinkedHashMap<String, DiscoveredShareSender>,
        onFound: (List<DiscoveredShareSender>) -> Unit
    ): List<DiscoveredShareSender> {
        val leCb = BluetoothAdapter.LeScanCallback { dev, rssi, scanRecord ->
            if (dev == null) return@LeScanCallback
            val ad = BleAdParser.parse(scanRecord)
            if (!ad.serviceUuids128.contains(BleShareProtocol.SHARE_SVC_UUID)) return@LeScanCallback
            val addr = try { dev.address } catch (_: Exception) { return@LeScanCallback }
            val label = ad.localName?.takeIf { it.isNotBlank() }
                ?: try { dev.name?.takeIf { it.isNotBlank() } } catch (_: Exception) { null }
                ?: "MJGate 分享手机 (${addr.takeLast(5)})"
            synchronized(found) {
                found[addr] = DiscoveredShareSender(addr, label, rssi, dev)
                onFound(found.values.sortedByDescending { it.rssi })
            }
        }
        try {
            RfScanCoordinator.recordBleScanStarted()
            if (!adapter.startLeScan(leCb)) {
                throw GateApiException("ERR_BLE_SCAN", "车机不支持 BLE 扫描，请使用上方已配对手机（经典蓝牙）")
            }
            delay(timeoutMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: GateApiException) {
            throw e
        } catch (e: Exception) {
            throw GateApiException("ERR_BLE_SCAN", "车机 BLE 扫描不可用，请改用上方已配对手机（经典蓝牙）")
        } finally {
            try { adapter.stopLeScan(leCb) } catch (_: Exception) {}
        }
        return synchronized(found) {
            found.values.sortedByDescending { it.rssi }
        }
    }

    private data class DiscoverResult(
        val service: BluetoothGattService?,
        val lastStatus: Int,
        val servicesSummary: String
    )

    @SuppressLint("MissingPermission")
    suspend fun pullToken(device: BluetoothDevice, pin: String): String = withContext(Dispatchers.IO) {
        canScan()?.let { throw GateApiException("ERR_BLE_UNAVAILABLE", it) }

        var lastErr: GateApiException? = null
        for (attempt in 0..1) {
            if (attempt == 1) {
                delay(450L)
            }
            try {
                return@withContext pullTokenOnce(device, pin)
            } catch (e: CancellationException) {
                throw e
            } catch (e: GateApiException) {
                lastErr = e
                val retryable = e.code == "ERR_BLE_SERVICE" ||
                    e.code == "ERR_BLE_DISCOVER" ||
                    e.code == "ERR_BLE_DISCONNECTED"
                if (!retryable || attempt == 1) throw e
            }
        }
        throw lastErr ?: GateApiException("ERR_BLE_CONNECT", "蓝牙接收失败")
    }

    @SuppressLint("MissingPermission")
    private suspend fun pullTokenOnce(device: BluetoothDevice, pin: String): String {

        val connected = CompletableDeferred<Unit>()
        val servicesReady = CompletableDeferred<Int>()
        val mtuReady = CompletableDeferred<Int>()
        val nonceRead = CompletableDeferred<ByteArray>()
        val cccdWritten = CompletableDeferred<Boolean>()
        val writeAck = CompletableDeferred<Boolean>()
        val respComplete = CompletableDeferred<ByteArray>()
        val reassembler = BleChunker.BleReassembler(BleShareProtocol.MAX_SHARE_FRAME_LEN)

        var activeServicesReady = servicesReady
        var activeWriteAck = writeAck

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!connected.isCompleted) connected.complete(Unit)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val ex = GateApiException("ERR_BLE_DISCONNECTED", "蓝牙连接已断开 ($status)")
                    if (!connected.isCompleted) connected.completeExceptionally(ex)
                    if (!activeServicesReady.isCompleted) activeServicesReady.complete(status)
                    if (!nonceRead.isCompleted) nonceRead.completeExceptionally(ex)
                    if (!respComplete.isCompleted) respComplete.completeExceptionally(ex)
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (!activeServicesReady.isCompleted) activeServicesReady.complete(status)
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                val eff = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtu else 23
                if (!mtuReady.isCompleted) mtuReady.complete(eff)
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (characteristic.uuid == BleShareProtocol.SHARE_NONCE_UUID) {
                    @Suppress("DEPRECATION")
                    val v = characteristic.value
                    if (status == BluetoothGatt.GATT_SUCCESS && v != null) {
                        if (!nonceRead.isCompleted) nonceRead.complete(v.copyOf())
                    } else if (!nonceRead.isCompleted) {
                        nonceRead.completeExceptionally(GateApiException("ERR_BLE_READ", "读取配对随机数失败 ($status)"))
                    }
                }
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                if (characteristic.uuid == BleShareProtocol.SHARE_NONCE_UUID) {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        if (!nonceRead.isCompleted) nonceRead.complete(value.copyOf())
                    } else if (!nonceRead.isCompleted) {
                        nonceRead.completeExceptionally(GateApiException("ERR_BLE_READ", "读取配对随机数失败 ($status)"))
                    }
                }
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (descriptor.uuid == BleShareProtocol.CCCD_UUID && !cccdWritten.isCompleted) {
                    cccdWritten.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (characteristic.uuid == BleShareProtocol.SHARE_REQ_UUID && !activeWriteAck.isCompleted) {
                    activeWriteAck.complete(status == BluetoothGatt.GATT_SUCCESS)
                }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (characteristic.uuid == BleShareProtocol.SHARE_RESP_UUID) {
                    @Suppress("DEPRECATION")
                    val v = characteristic.value ?: return
                    reassembler.feed(v)?.let { if (!respComplete.isCompleted) respComplete.complete(it) }
                }
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (characteristic.uuid == BleShareProtocol.SHARE_RESP_UUID) {
                    reassembler.feed(value)?.let { if (!respComplete.isCompleted) respComplete.complete(it) }
                }
            }
        }

        val gatt = device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw GateApiException("ERR_BLE_CONNECT", "无法连接发送端手机")

        try {
            withTimeoutOrNull(5000L) { connected.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "连接发送端手机超时")

            try {
                gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            } catch (_: Exception) {
            }

            // Let peer GATT server & marlin3_lite link parameters stabilize before service discovery
            delay(450L)

            val disc = discoverShareService(gatt, { activeServicesReady = it }, allowRefreshRetry = true)
            val service = disc.service ?: throw GateApiException(
                "ERR_BLE_SERVICE",
                "未找到 MJGate 蓝牙分享服务 (status=${disc.lastStatus}, svcs=${disc.servicesSummary})；可点上方「已配对经典蓝牙」或改用反向扫码"
            )

            val mtu = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                23
            } else {
                try {
                    gatt.requestMtu(247)
                    withTimeoutOrNull(600L) { mtuReady.await() } ?: 23
                } catch (_: Exception) {
                    23
                }
            }
            val chrNonce = service.getCharacteristic(BleShareProtocol.SHARE_NONCE_UUID)
                ?: throw GateApiException("ERR_BLE_SERVICE", "缺少配对 Nonce 特征")
            val chrReq = service.getCharacteristic(BleShareProtocol.SHARE_REQ_UUID)
                ?: throw GateApiException("ERR_BLE_SERVICE", "缺少配对请求特征")
            val chrResp = service.getCharacteristic(BleShareProtocol.SHARE_RESP_UUID)
                ?: throw GateApiException("ERR_BLE_SERVICE", "缺少配对响应特征")

            gatt.setCharacteristicNotification(chrResp, true)
            val cccd = chrResp.getDescriptor(BleShareProtocol.CCCD_UUID)
            if (cccd != null) {
                writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                withTimeoutOrNull(1800L) { cccdWritten.await() }
            }

            if (!gatt.readCharacteristic(chrNonce)) {
                throw GateApiException("ERR_BLE_READ", "读取配对随机数失败")
            }
            val noncePkt = withTimeoutOrNull(2500L) { nonceRead.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "读取配对随机数超时")
            val sessionNonce = BleShareProtocol.parseNoncePacket(noncePkt)

            val reqFrame = BleShareProtocol.sealPullRequest(pin, sessionNonce)
            val reqChunks = BleChunker.chunk(reqFrame, mtu)
            for ((idx, pkt) in reqChunks.withIndex()) {
                val ack = CompletableDeferred<Boolean>()
                activeWriteAck = ack
                if (!writeCharacteristicCompat(gatt, chrReq, pkt)) {
                    throw GateApiException("ERR_BLE_WRITE", "发送配对请求失败")
                }
                val ok = withTimeoutOrNull(2000L) { ack.await() } ?: false
                if (!ok) throw GateApiException("ERR_BLE_WRITE", "配对请求写入确认失败")
                if (mtu <= 23 && idx < reqChunks.lastIndex) delay(12L)
            }

            val respPayload = withTimeoutOrNull(12_000L) { respComplete.await() }
                ?: throw GateApiException("ERR_BLE_TIMEOUT", "等待钥匙传输超时")

            if (respPayload.size == 2 && respPayload[0] == BleShareProtocol.CTRL_AUTH_FAILED) {
                val left = respPayload[1].toInt() and 0xFF
                throw GateApiException("ERR_AUTH_FAILED", "配对码错误，还可重试 $left 次")
            }
            if (respPayload.size == 2 && respPayload[0] == BleShareProtocol.CTRL_LOCKED) {
                throw GateApiException("ERR_LOCKED_OUT", "配对码连续错误次数过多，发送端已终止本次会话")
            }

            val token = BleShareProtocol.openVerifiedTokenResponse(pin, sessionNonce, respPayload)
            ShareToken.decode(token)
            return token
        } finally {
            try {
                gatt.disconnect()
            } catch (_: Exception) {
            }
            try {
                gatt.close()
            } catch (_: Exception) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun discoverShareService(
        gatt: BluetoothGatt,
        setDeferred: (CompletableDeferred<Int>) -> Unit,
        allowRefreshRetry: Boolean
    ): DiscoverResult {
        var lastStatus = -999
        for (attempt in 0..if (allowRefreshRetry) 1 else 0) {
            if (attempt == 1) {
                try {
                    val m = gatt.javaClass.getMethod("refresh")
                    m.invoke(gatt)
                } catch (_: Exception) {
                }
                delay(500L)
            }
            val def = CompletableDeferred<Int>()
            setDeferred(def)
            if (!gatt.discoverServices()) {
                lastStatus = -1
                continue
            }
            val status = withTimeoutOrNull(4500L) { def.await() } ?: -2
            lastStatus = status
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val svc = gatt.getService(BleShareProtocol.SHARE_SVC_UUID)
                if (svc != null) {
                    return DiscoverResult(svc, status, BleGattTransport.formatServicesShort(gatt))
                }
            }
        }
        return DiscoverResult(null, lastStatus, BleGattTransport.formatServicesShort(gatt))
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        descriptor.value = value
        @Suppress("DEPRECATION")
        gatt.writeDescriptor(descriptor)
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        @Suppress("DEPRECATION")
        characteristic.value = value
        @Suppress("DEPRECATION")
        gatt.writeCharacteristic(characteristic)
    }
}
