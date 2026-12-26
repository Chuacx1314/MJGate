package com.mjgate.model

import com.mjgate.crypto.GateCrypto
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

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
    const val CTRL_PENDING: Byte = 0xFC.toByte()
    const val CTRL_ACK_OK: Byte = 0xFB.toByte()
    const val COMPACT_ACK_LEN = 20
    private val COMPACT_ACK_DOMAIN = "MJLOG_ACK2".toByteArray(Charsets.US_ASCII)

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

    fun makePendingMarker(): ByteArray = byteArrayOf(CTRL_PENDING)

    /**
     * Compact 20-byte authenticated ACK fit inside a single ATT Read (MTU=23, zero Read Blob):
     * [0]=0xFB | [1..4]=receivedChars (BE uint32) | [5..19]=HMAC-SHA256(pairKey, domain||nonce||charsBe4)[0..14]
     */
    fun sealCompactAck(pin: String, reqNonce: ByteArray, receivedChars: Int): ByteArray {
        val key = GateCrypto.derivePairKey(pin.trim(), reqNonce)
        val out = ByteArray(COMPACT_ACK_LEN)
        out[0] = CTRL_ACK_OK
        val c = receivedChars.coerceAtLeast(0)
        out[1] = ((c ushr 24) and 0xFF).toByte()
        out[2] = ((c ushr 16) and 0xFF).toByte()
        out[3] = ((c ushr 8) and 0xFF).toByte()
        out[4] = (c and 0xFF).toByte()
        val mac = computeCompactAckTag(key, reqNonce, out, 1, 4)
        System.arraycopy(mac, 0, out, 5, 15)
        return out
    }

    fun openVerifiedCompactAck(pin: String, reqNonce: ByteArray, respBytes: ByteArray): Int {
        if (respBytes.size != COMPACT_ACK_LEN || respBytes[0] != CTRL_ACK_OK) {
            throw SecurityException("无效的日志回执格式 (len=${respBytes.size})")
        }
        val key = GateCrypto.derivePairKey(pin.trim(), reqNonce)
        val expected = computeCompactAckTag(key, reqNonce, respBytes, 1, 4).copyOfRange(0, 15)
        val actual = respBytes.copyOfRange(5, COMPACT_ACK_LEN)
        if (!GateCrypto.constantTimeEquals(expected, actual)) {
            throw SecurityException("日志回执校验失败")
        }
        return ((respBytes[1].toInt() and 0xFF) shl 24) or
            ((respBytes[2].toInt() and 0xFF) shl 16) or
            ((respBytes[3].toInt() and 0xFF) shl 8) or
            (respBytes[4].toInt() and 0xFF)
    }

    private fun computeCompactAckTag(
        key: ByteArray,
        reqNonce: ByteArray,
        charsBuf: ByteArray,
        charsOffset: Int,
        charsLen: Int
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(COMPACT_ACK_DOMAIN)
        mac.update(reqNonce)
        mac.update(charsBuf, charsOffset, charsLen)
        return mac.doFinal()
    }
}
