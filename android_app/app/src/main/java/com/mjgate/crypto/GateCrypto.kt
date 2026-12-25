package com.mjgate.crypto

import java.io.InputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * MJGate Crypto v1 — byte-for-byte compatible with firmware/mj_gate_ctrl/src/crypto_auth.cpp
 * and docs/APP_PROTOCOL_SPEC.md.
 */
object GateCrypto {
    const val PROTO_VERSION: Byte = 0x01
    const val DIR_CLIENT_CMD: Byte = 0x01
    const val DIR_ESP_RESP: Byte = 0x02
    const val DIR_PAIR_BIND: Byte = 0x03
    const val DIR_PAIR_RESP: Byte = 0x04

    const val HDR_LEN = 20
    const val TAG_LEN = 16
    const val NONCE_LEN = 12
    const val KEY_LEN = 16
    const val MIN_FRAME_LEN = HDR_LEN + TAG_LEN
    const val MAX_FRAME_LEN = 1088
    const val MAX_RESP_FRAME_LEN = 16384

    private val PAIR_PREFIX = "MJGATE-PAIR-V1:".toByteArray(Charsets.UTF_8)
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    data class EnvelopeHeader(
        val version: Byte,
        val dirFlags: Byte,
        val slotId: Int,
        val reserved: Byte,
        val counter: Long,
        val nonce: ByteArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is EnvelopeHeader) return false
            return version == other.version &&
                dirFlags == other.dirFlags &&
                slotId == other.slotId &&
                reserved == other.reserved &&
                counter == other.counter &&
                nonce.contentEquals(other.nonce)
        }

        override fun hashCode(): Int {
            var result = version.toInt()
            result = 31 * result + dirFlags.toInt()
            result = 31 * result + slotId
            result = 31 * result + reserved.toInt()
            result = 31 * result + counter.hashCode()
            result = 31 * result + nonce.contentHashCode()
            return result
        }
    }

    fun buildHeader(dirFlags: Byte, slotId: Int, counter: Long, nonce: ByteArray): ByteArray {
        require(nonce.size == NONCE_LEN) { "Nonce must be $NONCE_LEN bytes" }
        require(slotId in 0..15) { "slotId out of range: $slotId" }
        require(counter in 0L..0xFFFFFFFFL) { "counter out of uint32 range: $counter" }
        val hdr = ByteArray(HDR_LEN)
        hdr[0] = PROTO_VERSION
        hdr[1] = dirFlags
        hdr[2] = slotId.toByte()
        hdr[3] = 0x00
        hdr[4] = (counter and 0xFFL).toByte()
        hdr[5] = ((counter ushr 8) and 0xFFL).toByte()
        hdr[6] = ((counter ushr 16) and 0xFFL).toByte()
        hdr[7] = ((counter ushr 24) and 0xFFL).toByte()
        System.arraycopy(nonce, 0, hdr, 8, NONCE_LEN)
        return hdr
    }

    fun parseHeader(frame: ByteArray, maxFrameLen: Int = MAX_RESP_FRAME_LEN): EnvelopeHeader? {
        if (frame.size < MIN_FRAME_LEN || frame.size > maxFrameLen) return null
        val ver = frame[0]
        val res = frame[3]
        if (ver != PROTO_VERSION || res != 0x00.toByte()) return null
        val counter = (frame[4].toLong() and 0xFFL) or
            ((frame[5].toLong() and 0xFFL) shl 8) or
            ((frame[6].toLong() and 0xFFL) shl 16) or
            ((frame[7].toLong() and 0xFFL) shl 24)
        val nonce = frame.copyOfRange(8, 20)
        return EnvelopeHeader(
            version = ver,
            dirFlags = frame[1],
            slotId = frame[2].toInt() and 0xFF,
            reserved = res,
            counter = counter,
            nonce = nonce
        )
    }

    fun derivePairKey(setupPin: String, nonce: ByteArray): ByteArray {
        require(nonce.size == NONCE_LEN) { "Nonce must be $NONCE_LEN bytes" }
        val md = MessageDigest.getInstance("SHA-256")
        md.update(PAIR_PREFIX)
        md.update(setupPin.toByteArray(Charsets.UTF_8))
        md.update(nonce)
        return md.digest().copyOfRange(0, KEY_LEN)
    }

    fun makeResponseNonce(reqNonce: ByteArray): ByteArray {
        require(reqNonce.size == NONCE_LEN) { "Nonce must be $NONCE_LEN bytes" }
        val out = reqNonce.copyOf()
        out[11] = (out[11].toInt() xor 0xFF).toByte()
        return out
    }

    fun sealFrame(
        key: ByteArray,
        dirFlags: Byte,
        slotId: Int,
        counter: Long,
        nonce: ByteArray,
        plaintext: ByteArray,
        maxFrameLen: Int = MAX_FRAME_LEN
    ): ByteArray {
        require(key.size == KEY_LEN) { "Key must be $KEY_LEN bytes" }
        val header = buildHeader(dirFlags, slotId, counter, nonce)
        val total = HDR_LEN + plaintext.size + TAG_LEN
        require(total <= maxFrameLen) { "Frame exceeds maxFrameLen($maxFrameLen): $total" }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(header)
        val ctAndTag = cipher.doFinal(plaintext)

        val frame = ByteArray(HDR_LEN + ctAndTag.size)
        System.arraycopy(header, 0, frame, 0, HDR_LEN)
        System.arraycopy(ctAndTag, 0, frame, HDR_LEN, ctAndTag.size)
        return frame
    }

    fun openFrame(
        key: ByteArray,
        frame: ByteArray,
        maxFrameLen: Int = MAX_RESP_FRAME_LEN
    ): Pair<EnvelopeHeader, ByteArray> {
        require(key.size == KEY_LEN) { "Key must be $KEY_LEN bytes" }
        val hdr = parseHeader(frame, maxFrameLen = maxFrameLen)
            ?: throw SecurityException("Invalid MJGate frame header (len=${frame.size})")
        val header = frame.copyOfRange(0, HDR_LEN)
        val ctAndTag = frame.copyOfRange(HDR_LEN, frame.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, hdr.nonce))
        cipher.updateAAD(header)
        val pt = cipher.doFinal(ctAndTag)
        return hdr to pt
    }

    fun openVerifiedResponse(
        key: ByteArray,
        frame: ByteArray,
        expectedDirFlags: Byte,
        expectedSlotId: Int,
        expectedCounter: Long,
        requestNonce: ByteArray
    ): String {
        val (hdr, pt) = openFrame(key, frame)
        if (hdr.dirFlags != expectedDirFlags) {
            throw SecurityException("Unexpected response dir_flags: ${hdr.dirFlags}")
        }
        if (hdr.slotId != expectedSlotId) {
            throw SecurityException("Unexpected response slot_id: ${hdr.slotId}")
        }
        if (hdr.counter != expectedCounter) {
            throw SecurityException("Unexpected response counter: ${hdr.counter} != $expectedCounter")
        }
        val expectedNonce = makeResponseNonce(requestNonce)
        if (!constantTimeEquals(hdr.nonce, expectedNonce)) {
            throw SecurityException("Response nonce flip mismatch")
        }
        return String(pt, Charsets.UTF_8)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(clean[i * 2])
            val lo = hexDigit(clean[i * 2 + 1])
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> 10 + (c - 'a')
        in 'A'..'F' -> 10 + (c - 'A')
        else -> throw IllegalArgumentException("Invalid hex char: $c")
    }

    fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return bytesToHex(md.digest(bytes))
    }

    fun sha256Hex(stream: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            md.update(buf, 0, n)
        }
        return bytesToHex(md.digest())
    }
}
