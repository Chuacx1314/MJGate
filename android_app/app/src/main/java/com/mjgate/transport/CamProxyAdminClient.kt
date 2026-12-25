package com.mjgate.transport

import android.content.Context
import com.mjgate.model.GateApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

data class CamTokenInfo(
    val id: String,
    val name: String,
    val role: String,
    val slotHint: Int?,
    val revoked: Boolean,
    val createdAt: String = ""
)

data class IssuedCamToken(
    val id: String,
    val token: String,
    val name: String,
    val role: String,
    val slotHint: Int?
)

/**
 * Pure-LAN client for MJCamProxy (:1986) Admin API (docs/GO2RTC_CAMERA_BACKEND_SPEC.md §7).
 * - Requires direct LAN connection (192.168.0.0/24 or 127.0.0.1, rejected behind Cloudflare proxy).
 * - Requires role=admin cam_token (stored strictly locally, NEVER exported in ShareToken/logs).
 */
class CamProxyAdminClient(context: Context) {
    private val client = TlsCompat.createClient(context.applicationContext, probeOnly = true)
        .newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(3, TimeUnit.SECONDS)
        .callTimeout(7, TimeUnit.SECONDS)
        .build()

    suspend fun listTokens(lanBaseUrl: String, adminToken: String): List<CamTokenInfo> = withContext(Dispatchers.IO) {
        val base = Go2RtcClient.cleanBaseUrl(lanBaseUrl, "http")
        val cleanTok = adminToken.trim()
        requireConfig(base, cleanTok)

        val req = Request.Builder()
            .url("$base/admin/tokens")
            .header(HEADER_CAM_TOKEN, cleanTok)
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw mapAdminError(resp.code, body)
            parseTokenList(body)
        }
    }

    suspend fun issueToken(
        lanBaseUrl: String,
        adminToken: String,
        name: String,
        role: String = "viewer",
        slotHint: Int? = null
    ): IssuedCamToken = withContext(Dispatchers.IO) {
        val base = Go2RtcClient.cleanBaseUrl(lanBaseUrl, "http")
        val cleanTok = adminToken.trim()
        requireConfig(base, cleanTok)

        val payload = JSONObject().apply {
            put("name", name.trim().ifBlank { "MJGate Viewer" })
            put("role", if (role == "admin") "admin" else "viewer")
            if (slotHint != null && slotHint in 0..15) put("slot_hint", slotHint)
        }.toString()

        val req = Request.Builder()
            .url("$base/admin/tokens")
            .header(HEADER_CAM_TOKEN, cleanTok)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw mapAdminError(resp.code, body)
            parseIssuedToken(body)
        }
    }

    suspend fun revokeToken(lanBaseUrl: String, adminToken: String, tokenId: String) = withContext(Dispatchers.IO) {
        val base = Go2RtcClient.cleanBaseUrl(lanBaseUrl, "http")
        val cleanTok = adminToken.trim()
        requireConfig(base, cleanTok)
        val req = Request.Builder()
            .url("$base/admin/tokens/${tokenId.trim()}/revoke")
            .header(HEADER_CAM_TOKEN, cleanTok)
            .post("{}".toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw mapAdminError(resp.code, resp.body?.string().orEmpty())
        }
    }

    suspend fun deleteToken(lanBaseUrl: String, adminToken: String, tokenId: String) = withContext(Dispatchers.IO) {
        val base = Go2RtcClient.cleanBaseUrl(lanBaseUrl, "http")
        val cleanTok = adminToken.trim()
        requireConfig(base, cleanTok)
        val req = Request.Builder()
            .url("$base/admin/tokens/${tokenId.trim()}")
            .header(HEADER_CAM_TOKEN, cleanTok)
            .delete()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw mapAdminError(resp.code, resp.body?.string().orEmpty())
        }
    }

    private fun requireConfig(base: String, adminToken: String) {
        if (base.isBlank()) throw GateApiException("ERR_CAM_UNCONFIGURED", "请先填写内网代理地址（如 http://192.168.0.250:1986）")
        if (adminToken.isBlank()) throw GateApiException("ERR_CAM_AUTH", "请先填写本机 Admin cam_token（role=admin）")
    }

    private fun mapAdminError(code: Int, body: String): GateApiException = when (code) {
        401 -> GateApiException("ERR_CAM_AUTH", "Admin cam_token 无效或已吊销 (HTTP 401)")
        403 -> GateApiException("ERR_FORBIDDEN", "被拒绝访问 (HTTP 403)：需家庭内网直连 :1986 且使用 role=admin 令牌")
        404 -> GateApiException("ERR_CAM_NOT_FOUND", "接口或令牌不存在 (HTTP 404)，请确认内网地址已切至 :1986")
        else -> GateApiException("ERR_CAM_HTTP", "代理管理接口异常 (HTTP $code): ${body.take(80)}")
    }

    companion object {
        const val HEADER_CAM_TOKEN = "X-Cam-Token"
        const val PROXY_PORT = 1986
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /**
         * Selects non-admin cam_token records bound to the revoked gate slot_id.
         * Strictly excludes Slot 0 and role=admin so revoking a key can never lock out the admin.
         */
        fun findLinkedViewerTokensForSlot(tokens: List<CamTokenInfo>, slotId: Int): List<CamTokenInfo> {
            if (slotId !in 1..15) return emptyList()
            return tokens.filter { it.slotHint == slotId && !it.role.equals("admin", ignoreCase = true) }
        }

        /** Safely rewrites an existing go2rtc URL (e.g. http://192.168.0.250:1984) to :1986. */
        fun replacePortWith1986(rawUrl: String): String {
            val cleaned = Go2RtcClient.cleanBaseUrl(rawUrl, "http")
            if (cleaned.isBlank()) return "http://192.168.0.250:$PROXY_PORT"
            return try {
                val uri = URI(cleaned)
                val scheme = uri.scheme?.lowercase() ?: "http"
                val host = uri.host ?: return cleaned
                val portPart = ":$PROXY_PORT"
                val path = uri.rawPath?.trimEnd('/').orEmpty()
                "$scheme://$host$portPart$path"
            } catch (_: Exception) {
                cleaned.replace(":1984", ":$PROXY_PORT")
            }
        }

        fun parseTokenList(rawJson: String): List<CamTokenInfo> {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) return emptyList()
            val arr: JSONArray = if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                JSONObject(trimmed).optJSONArray("tokens") ?: JSONArray()
            }
            val out = ArrayList<CamTokenInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "").trim()
                if (id.isEmpty()) continue
                val slotVal = if (o.has("slot_hint") && !o.isNull("slot_hint")) o.optInt("slot_hint", -1) else -1
                out.add(
                    CamTokenInfo(
                        id = id,
                        name = o.optString("name", "未命名"),
                        role = o.optString("role", "viewer"),
                        slotHint = slotVal.takeIf { it in 0..15 },
                        revoked = o.optBoolean("revoked", false),
                        createdAt = o.optString("created_at", "")
                    )
                )
            }
            return out
        }

        fun parseIssuedToken(rawJson: String): IssuedCamToken {
            val j = JSONObject(rawJson)
            val id = j.optString("id", "").trim()
            val token = j.optString("token", "").trim()
            if (token.isEmpty()) {
                throw GateApiException("ERR_CAM_HTTP", "签发响应缺少 token 字段")
            }
            val slotVal = if (j.has("slot_hint") && !j.isNull("slot_hint")) j.optInt("slot_hint", -1) else -1
            return IssuedCamToken(
                id = id,
                token = token,
                name = j.optString("name", "viewer"),
                role = j.optString("role", "viewer"),
                slotHint = slotVal.takeIf { it in 0..15 }
            )
        }
    }
}
