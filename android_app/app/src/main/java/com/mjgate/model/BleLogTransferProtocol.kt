package com.mjgate.model

import com.mjgate.crypto.GateCrypto
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Pure-Kotlin BLE peer-to-peer redacted log transfer protocol
 * (Phone GATT Server Receiver <- Car Head Unit GATT Client Sender).
 *
 * Uses isolated 128-bit UUIDs (7b5a0011..0014), completely separate from ESP32 gate UUIDs
 * and BleShareProtocol (7b5a0001..0004). Protected by an ephemeral 6-digit PIN
 * (max 5 attempts) + AES-128-GCM via GateCrypto.
 */
object BleLogTransferProtocol {
    val LOG_SVC_UUID: UUID = UUID.fromString("7b5a0011-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val LOG_NONCE_UUID: UUID = UUID.fromString("7b5a0012-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val LOG_REQ_UUID: UUID = UUID.fromString("7b5a0013-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val LOG_RESP_UUID: UUID = UUID.fromString("7b5a0014-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val CCCD_UUID: UUID = BleShareProtocol.CCCD_UUID

    const val DIR_BLE_LOG_PUSH: Byte = 0x21
    const val DIR_BLE_LOG_ACK: Byte = 0x22
    const val MAX_GZIP_BYTES = 31_000
    const val MAX_LOG_FRAME_LEN = 32_768
    const val MAX_DECOMPRESSED_BYTES = 256 * 1024
    const val MAX_PIN_ATTEMPTS = BleShareProtocol.MAX_PIN_ATTEMPTS

    const val CTRL_AUTH_FAILED: Byte = BleShareProtocol.CTRL_AUTH_FAILED
    const val CTRL_LOCKED: Byte = BleShareProtocol.CTRL_LOCKED

    fun gzipCompress(text: String): ByteArray {
        var trimmed = text
        while (true) {
            val bytes = gzipRaw(trimmed.toByteArray(Charsets.UTF_8))
            if (bytes.size <= MAX_GZIP_BYTES || trimmed.length <= 256) {
                return bytes
            }
            // AppEventLog puts newest lines on top; keep newest entries if exceeding frame limit
            val keep = (trimmed.length * 3) / 4
            trimmed = trimmed.take(keep) + "\n...（超出 BLE 单帧上限，较早日志已截断）"
        }
    }

    private fun gzipRaw(raw: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(raw) }
        return out.toByteArray()
    }

    fun gzipDecompress(gz: ByteArray): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        GZIPInputStream(ByteArrayInputStream(gz)).use { gis ->
            while (true) {
                val n = gis.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_DECOMPRESSED_BYTES) {
                    throw IllegalArgumentException("解压后日志超过上限 (${MAX_DECOMPRESSED_BYTES / 1024}KB)")
                }
                out.write(buf, 0, n)
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    fun sealLogPush(pin: String, sessionNonce: ByteArray, logText: String): ByteArray {
        val key = GateCrypto.derivePairKey(pin.trim(), sessionNonce)
        val gz = gzipCompress(logText)
        return GateCrypto.sealFrame(
            key = key,
            dirFlags = DIR_BLE_LOG_PUSH,
            slotId = 0,
            counter = 1L,
            nonce = sessionNonce,
            plaintext = gz,
            maxFrameLen = MAX_LOG_FRAME_LEN
        )
    }

    /** Returns decompressed log text if PIN & nonce & GCM tag verify; null on wrong PIN/tampered frame. */
    fun openLogPush(pin: String, expectedNonce: ByteArray, reqFrame: ByteArray): String? {
        return try {
            val key = GateCrypto.derivePairKey(pin.trim(), expectedNonce)
            val (hdr, pt) = GateCrypto.openFrame(key, reqFrame, maxFrameLen = MAX_LOG_FRAME_LEN)
            if (hdr.dirFlags != DIR_BLE_LOG_PUSH || hdr.slotId != 0 || hdr.counter != 1L) return null
            if (!GateCrypto.constantTimeEquals(hdr.nonce, expectedNonce)) return null
            gzipDecompress(pt)
        } catch (_: Exception) {
            null
        }
    }

    fun sealAck(pin: String, reqNonce: ByteArray, receivedChars: Int): ByteArray {
        val key = GateCrypto.derivePairKey(pin.trim(), reqNonce)
        val respNonce = GateCrypto.makeResponseNonce(reqNonce)
        val pt = JSONObject()
            .put("ok", true)
            .put("chars", receivedChars)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return GateCrypto.sealFrame(
            key = key,
            dirFlags = DIR_BLE_LOG_ACK,
            slotId = 0,
            counter = 1L,
            nonce = respNonce,
            plaintext = pt,
            maxFrameLen = GateCrypto.MAX_FRAME_LEN
        )
    }

    fun openVerifiedAck(pin: String, reqNonce: ByteArray, respFrame: ByteArray): Int {
        val key = GateCrypto.derivePairKey(pin.trim(), reqNonce)
        val str = GateCrypto.openVerifiedResponse(
            key = key,
            frame = respFrame,
            expectedDirFlags = DIR_BLE_LOG_ACK,
            expectedSlotId = 0,
            expectedCounter = 1L,
            requestNonce = reqNonce
        )
        val j = JSONObject(str)
        require(j.optBoolean("ok", false)) { "接收端拒绝了日志" }
        return j.optInt("chars", 0)
    }

    fun makeAuthFailedMarker(remainingAttempts: Int): ByteArray =
        byteArrayOf(CTRL_AUTH_FAILED, remainingAttempts.coerceIn(0, 255).toByte())

    fun makeLockedMarker(): ByteArray = byteArrayOf(CTRL_LOCKED, 0x00)
}
