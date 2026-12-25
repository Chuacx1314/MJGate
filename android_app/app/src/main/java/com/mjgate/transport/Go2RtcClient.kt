package com.mjgate.transport

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.mjgate.crypto.Base64Codec
import com.mjgate.model.GateApiException
import com.mjgate.model.GateDeviceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class ResolvedCamEndpoint(
    val baseUrl: String,
    val isRemote: Boolean,
    val headers: Map<String, String>
)

data class SnapshotResult(
    val bitmap: Bitmap,
    val isRemote: Boolean,
    val latencyMs: Long
)

/**
 * go2rtc client aligned with MJGate backend (docs/GO2RTC_CAMERA_BACKEND_SPEC.md):
 * - LAN reachability probes lightweight GET /api/streams (<20ms, never wakes sleeping camera).
 * - Snapshot GET /api/frame.jpeg uses generous 6s/16s/20s timeouts for Xiaomi CW500 cold wake-up.
 * - Live fMP4 stream GET /api/stream.mp4 uses Media3 + OkHttp (TlsCompat 6-root CA + TLS 1.2)
 *   with unbounded callTimeout and decoder fallback for H.265/AAC-LC streams.
 */
class Go2RtcClient(
    context: Context,
    private val softAp: SoftApHelper,
    private val geo: GateLocationHelper,
    private val localCamTokenProvider: (deviceId: String) -> String = { "" }
) {
    private val appContext = context.applicationContext

    private val lanProbeClient = TlsCompat.createClient(appContext, probeOnly = true)
        .newBuilder()
        .connectTimeout(600, TimeUnit.MILLISECONDS)
        .readTimeout(800, TimeUnit.MILLISECONDS)
        .writeTimeout(800, TimeUnit.MILLISECONDS)
        .callTimeout(900, TimeUnit.MILLISECONDS)
        .build()

    private val snapshotClient = TlsCompat.createClient(appContext, probeOnly = false)
        .newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(16, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val streamClient = TlsCompat.createClient(appContext, probeOnly = false)
        .newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.SECONDS)
        .build()

    suspend fun resolveEndpoint(
        profile: GateDeviceProfile,
        fallbackCamTokenOverride: String? = null
    ): ResolvedCamEndpoint = withContext(Dispatchers.IO) {
        val lanBase = cleanBaseUrl(profile.camLanUrl, defaultScheme = "http")
        val remBase = cleanBaseUrl(profile.camRemoteUrl, defaultScheme = "https")
        val fallbackTok = (fallbackCamTokenOverride ?: localCamTokenProvider(profile.deviceId)).trim()

        if (lanBase.isBlank() && remBase.isBlank()) {
            throw GateApiException("ERR_CAM_UNCONFIGURED", "尚未配置摄像头地址")
        }
        if (lanBase.isBlank()) {
            return@withContext ResolvedCamEndpoint(
                remBase, isRemote = true, buildHeaders(profile, isRemote = true, fallbackCamToken = fallbackTok)
            )
        }
        if (remBase.isBlank()) {
            return@withContext ResolvedCamEndpoint(
                lanBase, isRemote = false, buildHeaders(profile, isRemote = false, fallbackCamToken = fallbackTok)
            )
        }

        val isFar = geo.evaluateCurrentZone(profile).zone == GeoZone.FAR
        val hasVpn = softAp.isVpnActive()
        val hasWifiOrEth = softAp.isWifiOrEthernetActive()

        if ((isFar && !hasVpn) || (!hasWifiOrEth && !hasVpn)) {
            return@withContext ResolvedCamEndpoint(
                remBase, isRemote = true, buildHeaders(profile, isRemote = true, fallbackCamToken = fallbackTok)
            )
        }

        // Probe lightweight /api/streams (<20ms on LAN, never wakes sleeping camera!).
        // MJCamProxy (:1986) intentionally responds 403 on /api/streams, which still confirms LAN is alive.
        val lanHeaders = buildHeaders(profile, isRemote = false, fallbackCamToken = fallbackTok)
        val lanAlive = try {
            val reqB = Request.Builder().url(buildStreamsListUrl(lanBase)).get()
            lanHeaders.forEach { (k, v) -> reqB.addHeader(k, v) }
            lanProbeClient.newCall(reqB.build()).execute().use { resp ->
                resp.code == 200 || resp.code == 401 || resp.code == 403
            }
        } catch (_: Exception) {
            false
        }

        if (lanAlive) {
            ResolvedCamEndpoint(lanBase, isRemote = false, lanHeaders)
        } else {
            ResolvedCamEndpoint(
                remBase, isRemote = true, buildHeaders(profile, isRemote = true, fallbackCamToken = fallbackTok)
            )
        }
    }

    suspend fun fetchSnapshot(
        profile: GateDeviceProfile,
        streamName: String,
        endpointOverride: ResolvedCamEndpoint? = null,
        fallbackCamTokenOverride: String? = null
    ): SnapshotResult = withContext(Dispatchers.IO) {
        val cleanStream = streamName.trim()
        if (cleanStream.isEmpty()) {
            throw GateApiException("ERR_CAM_BAD_STREAM", "未配置流名")
        }
        val ep = endpointOverride ?: resolveEndpoint(profile, fallbackCamTokenOverride = fallbackCamTokenOverride)
        val url = buildFrameUrl(ep.baseUrl, cleanStream)
        val t0 = System.currentTimeMillis()
        val reqB = Request.Builder().url(url).get()
        ep.headers.forEach { (k, v) -> reqB.addHeader(k, v) }

        snapshotClient.newCall(reqB.build()).execute().use { resp ->
            val ctype = resp.header("Content-Type").orEmpty()
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (resp.code in 301..308 || ctype.contains("text/html", ignoreCase = true)) {
                throw GateApiException("ERR_CAM_ACCESS", "被 Cloudflare Access 登录页拦截，请检查 Service Auth 策略")
            }
            if (!resp.isSuccessful) {
                throw mapHttpStatus(resp.code, cleanStream)
            }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw GateApiException("ERR_CAM_BAD_IMAGE", "抓拍返回非有效图片（${ctype.ifBlank { "未知类型" }}）")
            SnapshotResult(bmp, ep.isRemote, System.currentTimeMillis() - t0)
        }
    }

    suspend fun fetchLanStreamNames(
        lanUrl: String,
        basicUser: String = "",
        basicPass: String = ""
    ): List<String> = withContext(Dispatchers.IO) {
        val base = cleanBaseUrl(lanUrl, defaultScheme = "http")
        if (base.isBlank()) {
            throw GateApiException("ERR_CAM_UNCONFIGURED", "请先填写内网 go2rtc 地址")
        }
        val reqB = Request.Builder().url(buildStreamsListUrl(base)).get()
        if (basicUser.isNotBlank()) {
            val raw = "$basicUser:$basicPass".toByteArray(Charsets.UTF_8)
            reqB.addHeader("Authorization", "Basic ${Base64Codec.encode(raw)}")
        }
        lanProbeClient.newBuilder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(3500, TimeUnit.MILLISECONDS)
            .callTimeout(4500, TimeUnit.MILLISECONDS)
            .build()
            .newCall(reqB.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw mapHttpStatus(resp.code, "")
                }
                val text = resp.body?.string().orEmpty()
                val j = JSONObject(text)
                // Only extract top-level stream names; never expose producers[].url credentials!
                buildList {
                    val keys = j.keys()
                    while (keys.hasNext()) {
                        val k = keys.next().trim()
                        if (k.isNotEmpty()) add(k)
                    }
                }.sorted()
            }
    }

    @OptIn(UnstableApi::class)
    fun createExoPlayer(context: Context): ExoPlayer {
        val appCtx = context.applicationContext
        val renderersFactory = DefaultRenderersFactory(appCtx).setEnableDecoderFallback(true)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(250, 1500, 150, 250)
            .build()
        return ExoPlayer.Builder(appCtx, renderersFactory)
            .setLoadControl(loadControl)
            .build()
    }

    @OptIn(UnstableApi::class)
    fun createMediaSource(endpoint: ResolvedCamEndpoint, streamName: String): MediaSource {
        val dataSourceFactory = OkHttpDataSource.Factory(streamClient)
            .setDefaultRequestProperties(endpoint.headers)
        val url = buildMp4StreamUrl(endpoint.baseUrl, streamName)
        return ProgressiveMediaSource.Factory(dataSourceFactory)
            .createMediaSource(MediaItem.fromUri(url))
    }

    fun mapPlaybackError(e: PlaybackException): String {
        val cause = e.cause
        if (cause is HttpDataSource.InvalidResponseCodeException) {
            return when (cause.responseCode) {
                401 -> "监控令牌或账号无效/已吊销 (401)"
                403 -> "监控令牌被拒或 WAF / X-Gate-Key 校验未通过 (403)"
                404 -> "流名不存在，请检查流畅/高清流名 (404)"
                in 301..308 -> "被 Cloudflare Access 拦截 (${cause.responseCode})"
                502, 522, 524, 530 -> "远程隧道在线，但 go2rtc 离线或超时 (${cause.responseCode})"
                else -> "视频流响应异常 (HTTP ${cause.responseCode})"
            }
        }
        return when (e.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                "设备解码器不支持当前视频规格（H.265/高分辨率），请切至流畅档或查看静态抓拍"
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "视频流连接超时，请检查网络或摄像头在线状态"
            else -> "播放失败：${e.message ?: e.errorCodeName}"
        }
    }

    private fun mapHttpStatus(code: Int, streamName: String): GateApiException = when (code) {
        401 -> GateApiException("ERR_CAM_AUTH", "缺少监控令牌或令牌无效/已吊销 (HTTP 401)")
        403 -> GateApiException(
            "ERR_CAM_FORBIDDEN",
            if (streamName.isBlank()) {
                "鉴权代理 (:1986) 已禁用 /api/streams 以防泄露凭据 (HTTP 403)，请直接填写 cw500_sub / cw500"
            } else {
                "被 WAF 拦截或监控令牌无效/已吊销 (HTTP 403)"
            }
        )
        404 -> GateApiException("ERR_CAM_NOT_FOUND", if (streamName.isNotBlank()) "流名「$streamName」不存在 (404)" else "接口不存在 (404)")
        502, 522, 524, 530 -> GateApiException("ERR_CAM_OFFLINE", "远程隧道在线，但 go2rtc 离线或超时 (HTTP $code)")
        else -> GateApiException("ERR_CAM_HTTP", "HTTP $code")
    }

    companion object {
        fun cleanBaseUrl(raw: String, defaultScheme: String = "http"): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isBlank()) return ""
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "$defaultScheme://$trimmed"
            }
        }

        fun buildFrameUrl(baseUrl: String, streamName: String): String =
            "${cleanBaseUrl(baseUrl)}/api/frame.jpeg?src=${encodeQuery(streamName)}"

        fun buildMp4StreamUrl(baseUrl: String, streamName: String): String =
            "${cleanBaseUrl(baseUrl)}/api/stream.mp4?src=${encodeQuery(streamName)}"

        fun buildStreamsListUrl(baseUrl: String): String =
            "${cleanBaseUrl(baseUrl)}/api/streams"

        fun buildHeaders(
            profile: GateDeviceProfile,
            isRemote: Boolean,
            fallbackCamToken: String = ""
        ): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            fun putHeaderIgnoreCase(name: String, value: String) {
                val cleanName = name.trim()
                val cleanVal = value.trim()
                if (cleanName.isEmpty() || cleanVal.isEmpty()) return
                val existingKey = out.keys.firstOrNull { it.equals(cleanName, ignoreCase = true) }
                if (existingKey != null) out.remove(existingKey)
                out[cleanName] = cleanVal
            }

            if (isRemote) {
                // Always keep Cloudflare WAF edge key + Access Service Auth headers on remote HTTPS
                // when configured so MJCamProxy (:1986) X-Cam-Token works seamlessly behind WAF.
                val gateHdrVal = profile.remoteHeaderValue.trim()
                if (gateHdrVal.isNotEmpty()) {
                    val gateHdrName = profile.remoteHeaderName.trim()
                        .ifBlank { GateDeviceProfile.DEFAULT_REMOTE_HEADER }
                    putHeaderIgnoreCase(gateHdrName, gateHdrVal)
                }
                val cfId = profile.cfAccessClientId.trim()
                val cfSecret = profile.cfAccessClientSecret.trim()
                if (cfId.isNotEmpty() && cfSecret.isNotEmpty()) {
                    putHeaderIgnoreCase("CF-Access-Client-Id", cfId)
                    putHeaderIgnoreCase("CF-Access-Client-Secret", cfSecret)
                }
            }

            // Attach independent MJCamProxy / custom camera header (e.g. X-Cam-Token) on BOTH LAN & remote.
            // Runtime-only fallback to local Admin cam_token keeps the admin's own device working without
            // ever copying the admin token into GateDeviceProfile or exported ShareTokens.
            if (!profile.camReuseGateAuth) {
                val effectiveCamVal = profile.camHeaderValue.trim().ifBlank { fallbackCamToken.trim() }
                if (effectiveCamVal.isNotEmpty()) {
                    val camHdrName = profile.camHeaderName.trim()
                        .ifBlank { CamProxyAdminClient.HEADER_CAM_TOKEN }
                    putHeaderIgnoreCase(camHdrName, effectiveCamVal)
                }
            }

            if (profile.camBasicUser.trim().isNotEmpty()) {
                val cred = "${profile.camBasicUser.trim()}:${profile.camBasicPass}".toByteArray(Charsets.UTF_8)
                putHeaderIgnoreCase("Authorization", "Basic ${Base64Codec.encode(cred)}")
            }
            return out
        }

        private fun encodeQuery(value: String): String =
            URLEncoder.encode(value.trim(), "UTF-8")
    }
}
