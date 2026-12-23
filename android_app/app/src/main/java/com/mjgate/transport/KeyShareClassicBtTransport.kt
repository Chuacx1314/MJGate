package com.mjgate.transport

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.mjgate.model.BleShareProtocol
import com.mjgate.model.ClassicBtShareProtocol
import com.mjgate.model.GateApiException
import com.mjgate.model.ShareToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class BondedBtDevice(
    val address: String,
    val name: String,
    val device: BluetoothDevice
)

/**
 * Classic Bluetooth (BR/EDR RFCOMM/SPP) peer-to-peer key transfer.
 * Compatible with Android 6.0.1 x86 car head units lacking FEATURE_BLUETOOTH_LE or BLE scanners
 * (same Bluetooth transport class used by Headunit Reloaded).
 */
class KeyShareClassicBtTransport(context: Context) {
    private val appContext = context.applicationContext

    private fun adapter(): BluetoothAdapter? {
        val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return bm?.adapter ?: try {
            @Suppress("DEPRECATION")
            BluetoothAdapter.getDefaultAdapter()
        } catch (_: Exception) {
            null
        }
    }

    fun hasConnectPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun checkAvailability(): String? {
        val ad = adapter() ?: return "设备无蓝牙适配器"
        if (!hasConnectPermissions()) return "缺少蓝牙连接权限"
        val enabled = try {
            ad.isEnabled
        } catch (_: SecurityException) {
            false
        }
        return if (enabled) null else "请先开启蓝牙"
    }

    @SuppressLint("MissingPermission")
    fun listBondedDevices(): List<BondedBtDevice> {
        if (checkAvailability() != null) return emptyList()
        return try {
            val bonded = adapter()?.bondedDevices.orEmpty()
            bonded.map { dev ->
                val rawName = try { dev.name } catch (_: Exception) { null }
                val addr = try { dev.address } catch (_: Exception) { "" }
                val label = rawName?.takeIf { it.isNotBlank() } ?: "已配对设备 (${addr.takeLast(5)})"
                BondedBtDevice(addr, label, dev)
            }.sortedBy { it.name.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    class SenderSession internal constructor(
        private val adapter: BluetoothAdapter,
        private val shareToken: String,
        val sessionPin: String,
        private val failedAttempts: AtomicInteger,
        private val onStatus: (String) -> Unit,
        private val onSuccess: () -> Unit,
        private val onError: (String) -> Unit
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stopped = AtomicBoolean(false)
        private val completed = AtomicBoolean(false)
        private var serverSocket: BluetoothServerSocket? = null

        @SuppressLint("MissingPermission")
        fun start(): String? {
            return try {
                val ss = adapter.listenUsingRfcommWithServiceRecord(
                    ClassicBtShareProtocol.SERVICE_NAME,
                    ClassicBtShareProtocol.CLASSIC_SHARE_UUID
                )
                serverSocket = ss
                scope.launch { acceptLoop(ss) }
                null
            } catch (e: Exception) {
                stop()
                "经典蓝牙监听启动失败：${e.message}"
            }
        }

        private suspend fun acceptLoop(ss: BluetoothServerSocket) {
            while (!stopped.get() && !completed.get()) {
                val sock = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                if (stopped.get() || completed.get()) {
                    try { sock.close() } catch (_: Exception) {}
                    break
                }
                handleClient(sock)
            }
        }

        private suspend fun handleClient(sock: BluetoothSocket) {
            try {
                sock.use { s ->
                    val input = s.inputStream
                    val out = s.outputStream
                    val sessionNonce = BleShareProtocol.generateNonce()
                    ClassicBtShareProtocol.writePacket(out, BleShareProtocol.buildNoncePacket(sessionNonce))
                    onStatus("车机已通过经典蓝牙连接 · 校验配对码...")

                    val reqFrame = ClassicBtShareProtocol.readPacket(input, 1024)
                    val ok = BleShareProtocol.verifyPullRequest(sessionPin, sessionNonce, reqFrame)
                    if (!ok) {
                        val tries = failedAttempts.incrementAndGet()
                        val left = (BleShareProtocol.MAX_PIN_ATTEMPTS - tries).coerceAtLeast(0)
                        if (left <= 0) {
                            ClassicBtShareProtocol.writePacket(out, BleShareProtocol.makeLockedMarker())
                            onError("配对码连续错误 ${BleShareProtocol.MAX_PIN_ATTEMPTS} 次，已自动终止本次分享")
                            stop()
                        } else {
                            ClassicBtShareProtocol.writePacket(out, BleShareProtocol.makeAuthFailedMarker(left))
                            onStatus("车机配对码错误，剩余 $left 次机会")
                        }
                        return
                    }

                    val respFrame = BleShareProtocol.sealTokenResponse(sessionPin, sessionNonce, shareToken)
                    ClassicBtShareProtocol.writePacket(out, respFrame)
                    completed.set(true)
                    onStatus("已安全发送至车机（经典蓝牙）")
                    delay(350L)
                    onSuccess()
                    stop()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!stopped.get() && !completed.get()) {
                    onStatus("等待车机连接并输入配对码")
                }
            }
        }

        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            try { serverSocket?.close() } catch (_: Exception) {}
            serverSocket = null
            scope.cancel()
        }
    }

    fun startSender(
        shareToken: String,
        sharedPin: String,
        failedAttempts: AtomicInteger,
        onStatus: (String) -> Unit,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ): Pair<SenderSession?, String?> {
        checkAvailability()?.let { return null to it }
        val ad = adapter() ?: return null to "设备无蓝牙适配器"
        try {
            ShareToken.decode(shareToken)
        } catch (e: Exception) {
            return null to "口令无效：${e.message}"
        }
        val session = SenderSession(ad, shareToken, sharedPin, failedAttempts, onStatus, onSuccess, onError)
        val err = session.start()
        return if (err == null) session to null else null to err
    }

    @SuppressLint("MissingPermission")
    suspend fun pullToken(device: BluetoothDevice, pin: String): String = withContext(Dispatchers.IO) {
        checkAvailability()?.let { throw GateApiException("ERR_BT_UNAVAILABLE", it) }

        val sock = connectSocketWithFallback(device)
        try {
            sock.use { s ->
                val input = s.inputStream
                val out = s.outputStream
                val noncePkt = ClassicBtShareProtocol.readPacket(input, 64)
                val sessionNonce = BleShareProtocol.parseNoncePacket(noncePkt)
                val reqFrame = BleShareProtocol.sealPullRequest(pin, sessionNonce)
                ClassicBtShareProtocol.writePacket(out, reqFrame)

                val respPayload = ClassicBtShareProtocol.readPacket(input, ClassicBtShareProtocol.MAX_PACKET_LEN)
                if (respPayload.size == 2 && respPayload[0] == BleShareProtocol.CTRL_AUTH_FAILED) {
                    val left = respPayload[1].toInt() and 0xFF
                    throw GateApiException("ERR_AUTH_FAILED", "配对码错误，还可重试 $left 次")
                }
                if (respPayload.size == 2 && respPayload[0] == BleShareProtocol.CTRL_LOCKED) {
                    throw GateApiException("ERR_LOCKED_OUT", "配对码连续错误次数过多，发送端已终止本次会话")
                }
                val token = BleShareProtocol.openVerifiedTokenResponse(pin, sessionNonce, respPayload)
                ShareToken.decode(token)
                return@withContext token
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GateApiException) {
            throw e
        } catch (e: IOException) {
            throw GateApiException("ERR_BT_IO", "经典蓝牙接收失败，请确认手机已点开「蓝牙发送」且在附近（${e.message}）")
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectSocketWithFallback(device: BluetoothDevice): BluetoothSocket {
        try { adapter()?.cancelDiscovery() } catch (_: Exception) {}
        val attempts = listOf(
            { device.createRfcommSocketToServiceRecord(ClassicBtShareProtocol.CLASSIC_SHARE_UUID) },
            { device.createInsecureRfcommSocketToServiceRecord(ClassicBtShareProtocol.CLASSIC_SHARE_UUID) }
        )
        var lastErr: Exception? = null
        for (factory in attempts) {
            var s: BluetoothSocket? = null
            try {
                s = factory()
                s.connect()
                return s
            } catch (e: Exception) {
                lastErr = e
                try { s?.close() } catch (_: Exception) {}
            }
        }
        throw GateApiException(
            "ERR_BT_CONNECT",
            "无法连接该手机的经典蓝牙通道，请确认手机正停留在「蓝牙发送」弹窗（${lastErr?.message ?: "连接失败"}）"
        )
    }
}
