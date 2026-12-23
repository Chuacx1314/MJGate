package com.mjgate.transport

import android.content.Context
import com.mjgate.crypto.Base64Codec
import com.mjgate.model.DeviceInfo
import com.mjgate.model.GateApiException
import com.mjgate.model.GateDeviceProfile
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.InputStream
import java.security.SecureRandom
import javax.net.SocketFactory

data class RemoteProbeResult(
    val ok: Boolean,
    val info: DeviceInfo? = null,
    val latencyMs: Long = 0L,
    val errorCode: String = "",
    val detail: String = ""
)

/**
 * Provider-agnostic Remote HTTPS Encrypted Tunnel transport (e.g., Cloudflare Tunnel PAR + WAF
 * header gatekeeper, optional Cloudflare Access Service Token).
 *
 * Uses the exact same MJGate Crypto v1 binary AES-128-GCM protocol as LAN/SoftAP/BLE,
 * giving full remote capabilities (status, trigger, audit logs with exact slot actor, settings, OTA)
 * without Home Assistant REST or Long-Lived Tokens.
 */
class RemoteTunnelTransport(context: Context) {
    private val appContext = context.applicationContext
    private val probeClient = TlsCompat.createClient(appContext, probeOnly = true)
    private val cmdClient = TlsCompat.createClient(appContext, probeOnly = false)
    private val otaClient = TlsCompat.createClient(appContext, ota = true)

    fun probeInfo(profile: GateDeviceProfile): RemoteProbeResult {
        val base = cleanBaseUrl(profile.remoteUrl)
        if (base.isBlank()) {
            return RemoteProbeResult(false, errorCode = "ERR_REMOTE_UNCONFIGURED", detail = "未配置远程通道地址")
        }
        val t0 = System.currentTimeMillis()
        return try {
            val req = applyHeaders(Request.Builder().url("$base/api/info").get(), profile).build()
            probeClient.newCall(req).execute().use { resp ->
                val dt = System.currentTimeMillis() - t0
                val ctype = resp.header("Content-Type").orEmpty()
                val body = resp.body?.string().orEmpty()
                if (resp.code in 301..308 || isHtmlLoginPage(ctype, body)) {
                    return RemoteProbeResult(
                        ok = false, latencyMs = dt, errorCode = "ERR_REMOTE_ACCESS",
                        detail = "被 Access 登录页拦截，请检查 Service Auth 策略"
                    )
                }
                if (!resp.isSuccessful) {
                    val mapped = mapEdgeError(resp.code, body)
                    return RemoteProbeResult(false, latencyMs = dt, errorCode = mapped.code, detail = mapped.detail)
                }
                val j = safeJson(body) ?: return RemoteProbeResult(
                    false, latencyMs = dt, errorCode = "ERR_REMOTE_BAD_RESP", detail = "远程返回非 JSON 响应"
                )
                val info = DeviceInfo(
                    deviceId = j.optString("device_id", "").uppercase(),
                    model = j.optString("model", "MJ-WIFI-2CH"),
                    fw = j.optString("fw", "?"),
                    proto = j.optInt("proto", 1),
                    pairOpen = j.optBoolean("pair_open", false),
                    slot0Bound = j.optBoolean("slot0_bound", false),
                    link = "REM",
                    lockedOut = j.optBoolean("locked_out", false)
                )
                if (profile.deviceId.isNotBlank() && info.deviceId.isNotBlank() &&
                    !info.deviceId.equals(profile.deviceId, ignoreCase = true)
                ) {
                    return RemoteProbeResult(
                        false, latencyMs = dt, errorCode = "ERR_REMOTE_WRONG_DEVICE",
                        detail = "设备 ID 不匹配 (${info.deviceId})"
                    )
                }
                if (info.lockedOut) {
                    return RemoteProbeResult(
                        true, info = info, latencyMs = dt, errorCode = "ERR_LOCKED_OUT",
                        detail = "连通正常 (${dt}ms · 退避锁定中)"
                    )
                }
                RemoteProbeResult(true, info = info, latencyMs = dt, detail = "连通正常 (${dt}ms · v${info.fw})")
            }
        } catch (e: Exception) {
            val dt = System.currentTimeMillis() - t0
            RemoteProbeResult(false, latencyMs = dt, errorCode = "ERR_REMOTE_UNREACHABLE", detail = e.message ?: "连接失败")
        }
    }

    fun getChallenge(profile: GateDeviceProfile): ByteArray {
        val base = cleanBaseUrl(profile.remoteUrl)
        if (base.isBlank()) {
            throw GateApiException("ERR_REMOTE_UNCONFIGURED", "未配置远程加密通道地址")
        }
        val req = applyHeaders(Request.Builder().url("$base/api/challenge").get(), profile).build()
        cmdClient.newCall(req).execute().use { resp ->
            val ctype = resp.header("Content-Type").orEmpty()
            val body = resp.body?.string().orEmpty()
            if (resp.code == 429) {
                val j = safeJson(body)
                if (j != null && j.has("err")) {
                    val retryMs = j.optLong("retry_ms", 10_000L)
                    throw GateApiException(
                        code = j.optString("err", "ERR_LOCKED_OUT"),
                        detail = formatLockoutDetail(retryMs),
                        retryMs = retryMs
                    )
                }
                throw GateApiException("ERR_REMOTE_RATE_LIMIT", "请求过于频繁，被边缘限流 (HTTP 429)")
            }
            throwOnEdgeStatus(resp.code, ctype, body)
            if (!resp.isSuccessful) {
                throw GateApiException("ERR_REMOTE_HTTP", "远程 challenge 失败: HTTP ${resp.code}")
            }
            val j = JSONObject(body)
            return Base64Codec.decode(j.getString("nonce"))
        }
    }

    fun postEncryptedFrame(
        profile: GateDeviceProfile,
        path: String,
        frameBytes: ByteArray,
        onBeforeSend: () -> Unit = {}
    ): ByteArray {
        val base = cleanBaseUrl(profile.remoteUrl)
        if (base.isBlank()) {
            throw GateApiException("ERR_REMOTE_UNCONFIGURED", "未配置远程加密通道地址")
        }
        // ByteArray.toRequestBody sets explicit fixed Content-Length (never chunked)
        val body = frameBytes.toRequestBody(OCTET_MEDIA_TYPE)
        val req = applyHeaders(Request.Builder().url("$base$path").post(body), profile).build()
        onBeforeSend()
        cmdClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.bytes() ?: ByteArray(0)
            val ctype = resp.header("Content-Type").orEmpty()
            val bodyStr = if (ctype.contains("octet-stream", ignoreCase = true)) "" else String(raw, Charsets.UTF_8)

            if (resp.code in 301..308 || isHtmlLoginPage(ctype, bodyStr)) {
                throw mapAccessError()
            }
            if (resp.code == 431 || resp.code == 501 || resp.code in listOf(502, 522, 524, 530)) {
                throw mapEdgeError(resp.code, bodyStr)
            }
            if (resp.code == 429 || resp.code == 401 || resp.code == 403 || resp.code == 400 ||
                ctype.contains("json", ignoreCase = true)
            ) {
                val j = safeJson(bodyStr)
                if (j != null && j.has("err")) {
                    val errCode = j.optString("err", "ERR_AUTH_FAILED")
                    val retryMs = j.optLong("retry_ms", 0L)
                    val detail = if (errCode == "ERR_LOCKED_OUT") {
                        formatLockoutDetail(retryMs.coerceAtLeast(10_000L))
                    } else {
                        j.optString("msg", "HTTP ${resp.code}")
                    }
                    throw GateApiException(errCode, detail, retryMs)
                }
                if (resp.code == 403) {
                    throw mapEdgeError(403, bodyStr)
                }
                if (resp.code == 429) {
                    throw GateApiException("ERR_REMOTE_RATE_LIMIT", "请求过于频繁，被边缘限流 (HTTP 429)")
                }
                throw GateApiException("ERR_REMOTE_HTTP", "远程调用失败: HTTP ${resp.code}")
            }
            if (!resp.isSuccessful) {
                throw GateApiException("ERR_REMOTE_HTTP", "POST $path HTTP ${resp.code}")
            }
            if (ctype.contains("html", ignoreCase = true) || ctype.contains("text/plain", ignoreCase = true)) {
                throw GateApiException("ERR_REMOTE_HTTP", "HTTP ${resp.code} 返回非协议内容（$ctype），请核对远程隧道地址")
            }
            if (raw.size < com.mjgate.crypto.GateCrypto.MIN_FRAME_LEN) {
                throw GateApiException("ERR_REMOTE_HTTP", "设备返回不完整响应 (${raw.size}B)")
            }
            return raw
        }
    }

    fun uploadOtaBinary(
        profile: GateDeviceProfile,
        authFrameBytes: ByteArray,
        fileLength: Long,
        streamProvider: () -> InputStream,
        onProgress: (Int) -> Unit
    ): ByteArray {
        val base = cleanBaseUrl(profile.remoteUrl)
        if (base.isBlank()) {
            throw GateApiException("ERR_REMOTE_UNCONFIGURED", "未配置远程加密通道地址")
        }
        // Strict fixed Content-Length required by ESP-IDF esp_http_server
        val streamingBody = object : RequestBody() {
            override fun contentType() = OCTET_MEDIA_TYPE
            override fun contentLength(): Long = fileLength

            override fun writeTo(sink: BufferedSink) {
                val buf = ByteArray(4096)
                var sent = 0L
                var lastPct = -1
                streamProvider().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        sink.write(buf, 0, n)
                        sent += n
                        if (fileLength > 0) {
                            val pct = ((sent * 100L) / fileLength).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        }

        val authHdr = Base64Codec.encode(authFrameBytes)
        val req = applyHeaders(
            Request.Builder()
                .url("$base/api/ota/upload")
                .addHeader("X-MJGate-Auth", authHdr)
                .post(streamingBody),
            profile
        ).build()

        otaClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.bytes() ?: ByteArray(0)
            val ctype = resp.header("Content-Type").orEmpty()
            if (ctype.contains("octet-stream", ignoreCase = true)) {
                return raw
            }
            val bodyStr = String(raw, Charsets.UTF_8)
            if (resp.code in 301..308 || isHtmlLoginPage(ctype, bodyStr)) {
                throw mapAccessError()
            }
            if (resp.code == 431 || resp.code == 501 || resp.code in listOf(502, 522, 524, 530)) {
                throw mapEdgeError(resp.code, bodyStr)
            }
            val j = safeJson(bodyStr)
            if (!resp.isSuccessful) {
                if (resp.code == 403 && j == null) throw mapEdgeError(403, bodyStr)
                throw GateApiException(
                    code = j?.optString("err", "ERR_OTA_FAILED") ?: "ERR_OTA_FAILED",
                    detail = j?.optString("msg", "HTTP ${resp.code}") ?: "HTTP ${resp.code}",
                    retryMs = j?.optLong("retry_ms", 0L) ?: 0L
                )
            }
            return raw
        }
    }

    private fun applyHeaders(builder: Request.Builder, profile: GateDeviceProfile): Request.Builder {
        val hdrVal = profile.remoteHeaderValue.trim()
        if (hdrVal.isNotEmpty()) {
            val hdrName = profile.remoteHeaderName.trim().ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
            builder.addHeader(hdrName, hdrVal)
        }
        val cfId = profile.cfAccessClientId.trim()
        val cfSecret = profile.cfAccessClientSecret.trim()
        if (cfId.isNotEmpty() && cfSecret.isNotEmpty()) {
            builder.addHeader("CF-Access-Client-Id", cfId)
            builder.addHeader("CF-Access-Client-Secret", cfSecret)
        }
        return builder
    }

    private fun throwOnEdgeStatus(code: Int, contentType: String, body: String) {
        if (code in 301..308 || isHtmlLoginPage(contentType, body)) {
            throw mapAccessError()
        }
        if (code == 403 || code == 431 || code == 501 || code in listOf(502, 522, 524, 530)) {
            val j = safeJson(body)
            if (code == 403 && j != null && j.has("err")) {
                throw GateApiException(j.optString("err", "ERR_FORBIDDEN"), j.optString("msg", "被设备拒绝"))
            }
            throw mapEdgeError(code, body)
        }
    }

    private fun mapAccessError(): GateApiException =
        GateApiException("ERR_REMOTE_ACCESS", "被 Cloudflare Access 拦截，请检查 Service Auth 策略与 Token")

    private fun mapEdgeError(code: Int, body: String): GateApiException = when (code) {
        403 -> GateApiException("ERR_REMOTE_FORBIDDEN", "远程边缘校验未通过 (HTTP 403)，请检查 X-Gate-Key 或 WAF 规则")
        431 -> GateApiException("ERR_REMOTE_HDR_TOO_LARGE", "请求头超限 (HTTP 431)，请升级门控固件至 v1.0.3+ (4096B)")
        501 -> GateApiException("ERR_REMOTE_CHUNKED", "隧道分块编码被拒 (HTTP 501)，请在 Cloudflare PAR 开启 Disable Chunked Encoding")
        502, 522, 524, 530 -> GateApiException("ERR_REMOTE_ORIGIN_OFFLINE", "远程隧道在线，但内网门控离线或超时 (HTTP $code)")
        else -> {
            val j = safeJson(body)
            val msg = j?.optString("msg", "").orEmpty().ifBlank { "HTTP $code" }
            GateApiException("ERR_REMOTE_HTTP", "远程服务异常：$msg")
        }
    }

    private fun isHtmlLoginPage(contentType: String, body: String): Boolean {
        if (contentType.contains("text/html", ignoreCase = true)) return true
        val trimmed = body.trimStart()
        return trimmed.startsWith("<!DOCTYPE html", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true) ||
            body.contains("cloudflareaccess", ignoreCase = true)
    }

    private fun formatLockoutDetail(retryMs: Long): String {
        val sec = ((retryMs + 999L) / 1000L).coerceAtLeast(1L)
        return "连续验证失败，安全退避保护中（约 ${sec}s 后恢复，或重启设备立即解除）"
    }

    private fun safeJson(text: String): JSONObject? = try {
        if (text.isBlank()) null else JSONObject(text)
    } catch (_: Exception) {
        null
    }

    companion object {
        private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()
        private const val BASE62 = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        private val secureRandom = SecureRandom()

        fun cleanBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "https://$trimmed"
            }
        }

        fun extractHostDisplay(raw: String): String {
            val clean = cleanBaseUrl(raw)
            return clean.removePrefix("https://").removePrefix("http://").substringBefore("/")
        }

        fun generateEdgeSecret(length: Int = 32): String {
            val sb = StringBuilder(length)
            repeat(length) {
                sb.append(BASE62[secureRandom.nextInt(BASE62.length)])
            }
            return sb.toString()
        }
    }
}
