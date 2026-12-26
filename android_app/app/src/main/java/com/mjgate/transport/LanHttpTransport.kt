package com.mjgate.transport

import com.mjgate.crypto.Base64Codec
import com.mjgate.model.DeviceInfo
import com.mjgate.model.GateApiException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

class LanHttpTransport {
    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(4500, TimeUnit.MILLISECONDS)
        .writeTimeout(4500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1200, TimeUnit.MILLISECONDS)
        .readTimeout(1400, TimeUnit.MILLISECONDS)
        .writeTimeout(1400, TimeUnit.MILLISECONDS)
        .callTimeout(1800, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun client(socketFactory: SocketFactory?, ota: Boolean = false, probe: Boolean = false): OkHttpClient {
        val src = if (probe) probeClient else baseClient
        if (socketFactory == null && !ota) return src
        val b = src.newBuilder()
        if (socketFactory != null) b.socketFactory(socketFactory)
        if (ota) {
            b.connectTimeout(15, TimeUnit.SECONDS)
            b.readTimeout(120, TimeUnit.SECONDS)
            b.writeTimeout(120, TimeUnit.SECONDS)
        }
        return b.build()
    }

    fun getInfoProbe(host: String, socketFactory: SocketFactory? = null): DeviceInfo =
        fetchInfo(host, socketFactory, probe = true)

    fun getInfo(host: String, socketFactory: SocketFactory? = null): DeviceInfo =
        fetchInfo(host, socketFactory, probe = false)

    private fun fetchInfo(host: String, socketFactory: SocketFactory?, probe: Boolean): DeviceInfo {
        val url = "http://${cleanHost(host)}/api/info"
        val req = Request.Builder().url(url).get().build()
        client(socketFactory, probe = probe).newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw GateApiException("ERR_HTTP", "HTTP ${resp.code}: $body")
            }
            val j = JSONObject(body)
            return DeviceInfo(
                deviceId = j.optString("device_id", "").uppercase(),
                model = j.optString("model", "MJ-WIFI-2CH"),
                fw = j.optString("fw", "?"),
                proto = j.optInt("proto", 1),
                pairOpen = j.optBoolean("pair_open", false),
                slot0Bound = j.optBoolean("slot0_bound", false),
                link = j.optString("link", "LAN"),
                lockedOut = j.optBoolean("locked_out", false)
            )
        }
    }

    fun getChallenge(host: String, socketFactory: SocketFactory? = null): ByteArray {
        val url = "http://${cleanHost(host)}/api/challenge"
        val req = Request.Builder().url(url).get().build()
        client(socketFactory).newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 429) {
                val j = safeJson(body)
                val retryMs = j?.optLong("retry_ms", 10_000L) ?: 10_000L
                throw GateApiException(
                    code = j?.optString("err", "ERR_LOCKED_OUT") ?: "ERR_LOCKED_OUT",
                    detail = formatLockoutDetail(retryMs),
                    retryMs = retryMs
                )
            }
            if (!resp.isSuccessful) {
                throw GateApiException("ERR_HTTP", "GET /api/challenge failed: ${resp.code}")
            }
            val j = JSONObject(body)
            val nonceB64 = j.getString("nonce")
            return Base64Codec.decode(nonceB64)
        }
    }

    fun postEncryptedFrame(
        host: String,
        path: String,
        frameBytes: ByteArray,
        socketFactory: SocketFactory? = null,
        onBeforeSend: () -> Unit = {}
    ): ByteArray {
        val url = "http://${cleanHost(host)}$path"
        val body = frameBytes.toRequestBody(OCTET_MEDIA_TYPE)
        val req = Request.Builder()
            .url(url)
            .post(body)
            .build()
        onBeforeSend()
        client(socketFactory).newCall(req).execute().use { resp ->
            val raw = resp.body?.bytes() ?: ByteArray(0)
            val contentType = resp.header("Content-Type").orEmpty()
            if (resp.code == 429 || resp.code == 401 || resp.code == 403 || resp.code == 400 ||
                contentType.contains("json", ignoreCase = true)
            ) {
                val j = safeJson(String(raw, Charsets.UTF_8))
                val errCode = j?.optString("err", "ERR_AUTH_FAILED") ?: "ERR_HTTP_${resp.code}"
                val retryMs = j?.optLong("retry_ms", 0L) ?: 0L
                val detail = if (errCode == "ERR_LOCKED_OUT") {
                    formatLockoutDetail(retryMs.coerceAtLeast(10_000L))
                } else {
                    j?.optString("msg", "HTTP ${resp.code}") ?: "HTTP ${resp.code}"
                }
                throw GateApiException(
                    code = errCode,
                    detail = detail,
                    retryMs = retryMs
                )
            }
            if (!resp.isSuccessful) {
                throw GateApiException("ERR_HTTP", "POST $path HTTP ${resp.code}")
            }
            if (contentType.contains("html", ignoreCase = true) || contentType.contains("text/plain", ignoreCase = true)) {
                throw GateApiException("ERR_HTTP", "HTTP ${resp.code} 返回非协议内容（$contentType），请核对设备地址")
            }
            if (raw.size < com.mjgate.crypto.GateCrypto.MIN_FRAME_LEN) {
                throw GateApiException("ERR_HTTP", "设备返回不完整响应 (${raw.size}B)")
            }
            return raw
        }
    }

    fun uploadOtaBinary(
        host: String,
        authFrameBytes: ByteArray,
        fileLength: Long,
        streamProvider: () -> InputStream,
        onProgress: (Int) -> Unit,
        socketFactory: SocketFactory? = null
    ): ByteArray {
        val url = "http://${cleanHost(host)}/api/ota/upload"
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
        val req = Request.Builder()
            .url(url)
            .addHeader("X-MJGate-Auth", authHdr)
            .post(streamingBody)
            .build()

        client(socketFactory, ota = true).newCall(req).execute().use { resp ->
            val raw = resp.body?.bytes() ?: ByteArray(0)
            val contentType = resp.header("Content-Type").orEmpty()
            if (contentType.contains("octet-stream")) {
                return raw
            }
            val j = safeJson(String(raw, Charsets.UTF_8))
            if (!resp.isSuccessful) {
                throw GateApiException(
                    code = j?.optString("err", "ERR_OTA_FAILED") ?: "ERR_OTA_FAILED",
                    detail = j?.optString("msg", "HTTP ${resp.code}") ?: "HTTP ${resp.code}",
                    retryMs = j?.optLong("retry_ms", 0L) ?: 0L
                )
            }
            return raw
        }
    }

    private fun cleanHost(host: String): String =
        host.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

    private fun formatLockoutDetail(retryMs: Long): String {
        val sec = ((retryMs + 999L) / 1000L).coerceAtLeast(1L)
        return "连续验证失败，安全退避保护中（约 ${sec}s 后恢复，或重启设备立即解除）"
    }

    private fun safeJson(text: String): JSONObject? = try {
        JSONObject(text)
    } catch (_: Exception) {
        null
    }

    companion object {
        private val OCTET_MEDIA_TYPE = "application/octet-stream".toMediaType()
    }
}
