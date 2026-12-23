package com.mjgate.model

import com.mjgate.crypto.Base64Codec
import com.mjgate.crypto.GateCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

data class ReverseSharePayload(
    val v: Int = 1,
    val port: Int,
    val ips: List<String>,
    val keyB64Url: String,
    val sid: String
) {
    fun keyBytes(): ByteArray = Base64Codec.decodeUrl(keyB64Url)

    fun encode(): String {
        val arr = JSONArray()
        ips.forEach { arr.put(it) }
        val j = JSONObject().apply {
            put("v", v)
            put("p", port)
            put("ips", arr)
            put("k", keyB64Url)
            put("sid", sid)
        }
        return PREFIX + Base64Codec.encodeUrlNoPad(j.toString().toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val PREFIX = "MJGR1:"
        const val DIR_SHARE_PUSH: Byte = 0x13
        const val DIR_SHARE_ACK: Byte = 0x14
        const val MAX_SHARE_FRAME_LEN = 8192
        const val PUSH_PATH = "/mjgate_share"

        private val rng = SecureRandom()

        fun createSession(port: Int, candidateIps: List<String>): ReverseSharePayload {
            val key = ByteArray(GateCrypto.KEY_LEN).also { rng.nextBytes(it) }
            val sidBytes = ByteArray(8).also { rng.nextBytes(it) }
            val sortedIps = sortCandidateIpv4s(candidateIps)
            return ReverseSharePayload(
                v = 1,
                port = port,
                ips = sortedIps,
                keyB64Url = Base64Codec.encodeUrlNoPad(key),
                sid = GateCrypto.bytesToHex(sidBytes)
            )
        }

        fun decode(raw: String): ReverseSharePayload {
            val clean = raw.trim().replace("\n", "").replace("\r", "").replace(" ", "")
            require(clean.startsWith(PREFIX)) { "反向二维码必须以 $PREFIX 开头" }
            val body = clean.substring(PREFIX.length)
            require(body.isNotEmpty()) { "反向二维码内容为空" }
            val j = JSONObject(String(Base64Codec.decodeUrl(body), Charsets.UTF_8))
            val v = j.optInt("v", 0)
            require(v == 1) { "不支持的反向配对版本: v=$v" }
            val port = j.getInt("p")
            require(port in 1..65535) { "无效端口: $port" }
            val ipsArr = j.getJSONArray("ips")
            val ips = ArrayList<String>(ipsArr.length())
            for (i in 0 until ipsArr.length()) {
                val ip = ipsArr.optString(i, "").trim()
                if (isValidIpv4Literal(ip)) ips.add(ip)
            }
            require(ips.isNotEmpty()) { "车机未提供有效的局域网地址" }
            val keyB64Url = j.getString("k")
            val keyBytes = Base64Codec.decodeUrl(keyB64Url)
            require(keyBytes.size == GateCrypto.KEY_LEN) { "会话密钥长度无效" }
            val sid = j.getString("sid").trim().lowercase()
            require(sid.length in 8..32 && sid.all { it in '0'..'9' || it in 'a'..'f' }) {
                "会话标识无效"
            }
            return ReverseSharePayload(v = v, port = port, ips = ips, keyB64Url = keyB64Url, sid = sid)
        }

        fun sealPushFrame(
            session: ReverseSharePayload,
            shareToken: String,
            nonce: ByteArray = ByteArray(GateCrypto.NONCE_LEN).also { rng.nextBytes(it) }
        ): ByteArray {
            val pt = JSONObject()
                .put("sid", session.sid)
                .put("tok", shareToken.trim())
                .toString()
                .toByteArray(Charsets.UTF_8)
            return GateCrypto.sealFrame(
                key = session.keyBytes(),
                dirFlags = DIR_SHARE_PUSH,
                slotId = 0,
                counter = 1L,
                nonce = nonce,
                plaintext = pt,
                maxFrameLen = MAX_SHARE_FRAME_LEN
            )
        }

        /**
         * Returns Pair(shareTokenString, requestNonce).
         */
        fun openPushFrame(session: ReverseSharePayload, frame: ByteArray): Pair<String, ByteArray> {
            require(frame.size in GateCrypto.MIN_FRAME_LEN..MAX_SHARE_FRAME_LEN) {
                "密文帧长度超出范围 (${frame.size})"
            }
            val (hdr, pt) = GateCrypto.openFrame(session.keyBytes(), frame)
            if (hdr.dirFlags != DIR_SHARE_PUSH) throw SecurityException("无效推送方向标志")
            if (hdr.slotId != 0 || hdr.counter != 1L) throw SecurityException("无效推送帧头参数")
            val j = JSONObject(String(pt, Charsets.UTF_8))
            val sid = j.optString("sid", "").lowercase()
            if (sid != session.sid.lowercase()) throw SecurityException("会话标识不匹配")
            val tok = j.getString("tok").trim()
            if (!tok.startsWith(ShareToken.PREFIX)) throw IllegalArgumentException("收到的口令格式无效")
            return tok to hdr.nonce
        }

        fun sealAckFrame(session: ReverseSharePayload, reqNonce: ByteArray): ByteArray {
            val respNonce = GateCrypto.makeResponseNonce(reqNonce)
            val pt = JSONObject()
                .put("ok", true)
                .put("sid", session.sid)
                .toString()
                .toByteArray(Charsets.UTF_8)
            return GateCrypto.sealFrame(
                key = session.keyBytes(),
                dirFlags = DIR_SHARE_ACK,
                slotId = 0,
                counter = 1L,
                nonce = respNonce,
                plaintext = pt,
                maxFrameLen = MAX_SHARE_FRAME_LEN
            )
        }

        fun verifyAckFrame(session: ReverseSharePayload, ackFrame: ByteArray, reqNonce: ByteArray): Boolean {
            val str = GateCrypto.openVerifiedResponse(
                key = session.keyBytes(),
                frame = ackFrame,
                expectedDirFlags = DIR_SHARE_ACK,
                expectedSlotId = 0,
                expectedCounter = 1L,
                requestNonce = reqNonce
            )
            val j = JSONObject(str)
            return j.optBoolean("ok", false) && j.optString("sid", "").equals(session.sid, ignoreCase = true)
        }

        fun isValidIpv4Literal(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4) return false
            return parts.all { p ->
                p.isNotEmpty() && p.all { it in '0'..'9' } && (p.toIntOrNull() in 0..255)
            }
        }

        fun sortCandidateIpv4s(rawIps: List<String>): List<String> {
            return rawIps.asSequence()
                .map { it.trim() }
                .filter { isValidIpv4Literal(it) }
                .filterNot { it.startsWith("127.") || it.startsWith("169.254.") || it == "0.0.0.0" }
                .distinct()
                .sortedBy { ip ->
                    when {
                        ip.startsWith("192.168.43.") || ip.startsWith("192.168.") -> 0
                        ip.startsWith("10.") -> 1
                        ip.startsWith("172.") -> {
                            val second = ip.split('.')[1].toIntOrNull() ?: 0
                            if (second in 16..31) 2 else 3
                        }
                        else -> 4
                    }
                }
                .toList()
        }

        fun collectLocalIpv4s(): List<String> {
            val out = ArrayList<String>()
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
                for (ni in ifaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            addr.hostAddress?.let { out.add(it) }
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return sortCandidateIpv4s(out)
        }
    }
}
