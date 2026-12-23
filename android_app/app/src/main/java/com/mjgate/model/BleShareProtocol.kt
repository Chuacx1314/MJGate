package com.mjgate.model

import com.mjgate.crypto.GateCrypto
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

/**
 * Pure-Kotlin BLE peer-to-peer key transfer protocol (phone GATT Server -> car GATT Client).
 * Uses dedicated 128-bit UUIDs completely isolated from ESP32 firmware UUIDs.
 * Security: car must prove knowledge of the ephemeral 6-digit PIN (via DIR_BLE_SHARE_REQ)
 * BEFORE the phone releases any MJG1: ciphertext. Max 5 failed attempts locks the session.
 */
object BleShareProtocol {
    val SHARE_SVC_UUID: UUID = UUID.fromString("7b5a0001-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val SHARE_NONCE_UUID: UUID = UUID.fromString("7b5a0002-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val SHARE_REQ_UUID: UUID = UUID.fromString("7b5a0003-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val SHARE_RESP_UUID: UUID = UUID.fromString("7b5a0004-6d4e-4c1a-9f8e-3c2b1a0d5e6f")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val PROTO_VERSION: Byte = 0x01
    const val DIR_BLE_SHARE_REQ: Byte = 0x11
    const val DIR_BLE_SHARE_RESP: Byte = 0x12
    const val MAX_SHARE_FRAME_LEN = 8192
    const val MAX_PIN_ATTEMPTS = 5

    // 2-byte control markers (never mistaken for >=36-byte AES-GCM frames)
    const val CTRL_AUTH_FAILED: Byte = 0xFE.toByte()
    const val CTRL_LOCKED: Byte = 0xFD.toByte()

    private val rng = SecureRandom()

    fun generateSessionPin(): String {
        val num = rng.nextInt(1_000_000)
        return String.format(java.util.Locale.US, "%06d", num)
    }

    fun generateNonce(): ByteArray = ByteArray(GateCrypto.NONCE_LEN).also { rng.nextBytes(it) }

    fun buildNoncePacket(nonce: ByteArray): ByteArray {
        require(nonce.size == GateCrypto.NONCE_LEN) { "Nonce must be ${GateCrypto.NONCE_LEN} bytes" }
        return ByteArray(1 + nonce.size).apply {
            this[0] = PROTO_VERSION
            System.arraycopy(nonce, 0, this, 1, nonce.size)
        }
    }

    fun parseNoncePacket(packet: ByteArray): ByteArray {
        require(packet.size >= 1 + GateCrypto.NONCE_LEN) { "BLE 配对 Nonce 长度异常 (${packet.size})" }
        require(packet[0] == PROTO_VERSION) { "不支持的 BLE 分享协议版本: ${packet[0]}" }
        return packet.copyOfRange(1, 1 + GateCrypto.NONCE_LEN)
    }

    fun sealPullRequest(pin: String, sessionNonce: ByteArray): ByteArray {
        val key = GateCrypto.derivePairKey(pin.trim(), sessionNonce)
        val pt = JSONObject().put("cmd", "pull").toString().toByteArray(Charsets.UTF_8)
        return GateCrypto.sealFrame(
            key = key,
            dirFlags = DIR_BLE_SHARE_REQ,
            slotId = 0,
            counter = 1L,
            nonce = sessionNonce,
            plaintext = pt,
            maxFrameLen = GateCrypto.MAX_FRAME_LEN
        )
    }

    fun verifyPullRequest(pin: String, expectedNonce: ByteArray, reqFrame: ByteArray): Boolean {
        return try {
            val key = GateCrypto.derivePairKey(pin.trim(), expectedNonce)
            val (hdr, pt) = GateCrypto.openFrame(key, reqFrame)
            if (hdr.dirFlags != DIR_BLE_SHARE_REQ || hdr.slotId != 0 || hdr.counter != 1L) return false
            if (!GateCrypto.constantTimeEquals(hdr.nonce, expectedNonce)) return false
            val j = JSONObject(String(pt, Charsets.UTF_8))
            j.optString("cmd", "") == "pull"
        } catch (_: Exception) {
            false
        }
    }

    fun sealTokenResponse(pin: String, reqNonce: ByteArray, shareToken: String): ByteArray {
        val key = GateCrypto.derivePairKey(pin.trim(), reqNonce)
        val respNonce = GateCrypto.makeResponseNonce(reqNonce)
        val pt = JSONObject()
            .put("ok", true)
            .put("tok", shareToken.trim())
            .toString()
            .toByteArray(Charsets.UTF_8)
        return GateCrypto.sealFrame(
            key = key,
            dirFlags = DIR_BLE_SHARE_RESP,
            slotId = 0,
            counter = 1L,
            nonce = respNonce,
            plaintext = pt,
            maxFrameLen = MAX_SHARE_FRAME_LEN
        )
    }

    fun openVerifiedTokenResponse(pin: String, reqNonce: ByteArray, respFrame: ByteArray): String {
        val key = GateCrypto.derivePairKey(pin.trim(), reqNonce)
        val str = GateCrypto.openVerifiedResponse(
            key = key,
            frame = respFrame,
            expectedDirFlags = DIR_BLE_SHARE_RESP,
            expectedSlotId = 0,
            expectedCounter = 1L,
            requestNonce = reqNonce
        )
        val j = JSONObject(str)
        require(j.optBoolean("ok", false)) { "发送端拒绝了请求" }
        val tok = j.getString("tok").trim()
        require(tok.startsWith(ShareToken.PREFIX)) { "收到的分享口令格式无效" }
        return tok
    }

    fun makeAuthFailedMarker(remainingAttempts: Int): ByteArray =
        byteArrayOf(CTRL_AUTH_FAILED, remainingAttempts.coerceIn(0, 255).toByte())

    fun makeLockedMarker(): ByteArray = byteArrayOf(CTRL_LOCKED, 0x00)
}
