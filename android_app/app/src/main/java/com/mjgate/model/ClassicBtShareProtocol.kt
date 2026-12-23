package com.mjgate.model

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * Pure-Kotlin length-prefixed framing for Classic Bluetooth (RFCOMM / SPP) key transfer.
 * Reuses BleShareProtocol's 6-digit PIN + GateCrypto AES-128-GCM auth & response verification.
 * Works on Classic-only (BR/EDR) Android 6.0.1 car head units just like Headunit Reloaded.
 */
object ClassicBtShareProtocol {
    val CLASSIC_SHARE_UUID: UUID = UUID.fromString("7b5a0005-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    const val SERVICE_NAME = "MJGateShare"
    const val MAX_PACKET_LEN = BleShareProtocol.MAX_SHARE_FRAME_LEN

    fun writePacket(out: OutputStream, payload: ByteArray) {
        require(payload.isNotEmpty() && payload.size <= MAX_PACKET_LEN) {
            "Packet length out of range: ${payload.size}"
        }
        val len = payload.size
        val hdr = byteArrayOf(
            (len and 0xFF).toByte(),
            ((len ushr 8) and 0xFF).toByte(),
            ((len ushr 16) and 0xFF).toByte(),
            ((len ushr 24) and 0xFF).toByte()
        )
        out.write(hdr)
        out.write(payload)
        out.flush()
    }

    fun readPacket(input: InputStream, maxLen: Int = MAX_PACKET_LEN): ByteArray {
        val hdr = readExact(input, 4)
        val len = (hdr[0].toInt() and 0xFF) or
            ((hdr[1].toInt() and 0xFF) shl 8) or
            ((hdr[2].toInt() and 0xFF) shl 16) or
            ((hdr[3].toInt() and 0xFF) shl 24)
        if (len <= 0 || len > maxLen) {
            throw IOException("蓝牙数据包长度异常 ($len)")
        }
        return readExact(input, len)
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(out, off, count - off)
            if (n < 0) throw EOFException("蓝牙连接提前关闭")
            off += n
        }
        return out
    }
}
