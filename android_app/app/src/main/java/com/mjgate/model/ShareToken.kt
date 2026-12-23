package com.mjgate.model

import com.mjgate.crypto.Base64Codec
import com.mjgate.crypto.GateCrypto
import com.mjgate.transport.GeoMath
import org.json.JSONObject

data class ShareToken(
    val v: Int = 1,
    val deviceId: String,
    val slotId: Int,
    val role: KeyRole,
    val name: String,
    val keyB64: String,
    val ip: String? = null,
    val host: String? = "mjgate.local",
    val apSsid: String? = null,
    val apPass: String? = null,
    val displayName: String? = null,
    val ch1Label: String? = null,
    val ch2Label: String? = null,
    val ch1Icon: String? = null,
    val ch2Icon: String? = null,
    val ch1Style: ButtonCircleStyle? = null,
    val ch2Style: ButtonCircleStyle? = null,
    val ch1Mode: RelayMode? = null,
    val ch2Mode: RelayMode? = null,
    val ch1InchingMs: Int? = null,
    val ch2InchingMs: Int? = null,
    val remoteUrl: String? = null,
    val remoteHeaderName: String? = null,
    val remoteHeaderValue: String? = null,
    val cfAccessClientId: String? = null,
    val cfAccessClientSecret: String? = null,
    val gateLat: Double? = null,
    val gateLng: Double? = null,
    val geofenceRadiusM: Int? = null,
    val camLanUrl: String? = null,
    val camRemoteUrl: String? = null,
    val camStreamSd: String? = null,
    val camStreamHd: String? = null,
    val camHeaderName: String? = null,
    val camHeaderValue: String? = null,
    val camReuseGateAuth: Boolean = true,
    val camBasicUser: String? = null,
    val camBasicPass: String? = null,
    val homeWifis: List<HomeWifiEntry>? = null,
    val updateUrl: String? = null
) {
    fun encode(): String {
        val j = JSONObject()
        j.put("v", v)
        j.put("id", deviceId.uppercase())
        j.put("s", slotId)
        j.put("r", if (role == KeyRole.ADMIN) "A" else "U")
        j.put("n", name)
        j.put("k", keyB64)
        if (!ip.isNullOrBlank()) j.put("ip", ip.trim())
        if (!host.isNullOrBlank()) j.put("host", host.trim())
        if (!apSsid.isNullOrBlank()) j.put("ap", apSsid)
        if (!apPass.isNullOrBlank()) j.put("app", apPass)
        if (!displayName.isNullOrBlank()) j.put("dn", displayName.trim())
        if (!ch1Label.isNullOrBlank()) j.put("l1", ch1Label.trim())
        if (!ch2Label.isNullOrBlank()) j.put("l2", ch2Label.trim())
        if (!ch1Icon.isNullOrBlank()) j.put("i1", ch1Icon.trim())
        if (!ch2Icon.isNullOrBlank()) j.put("i2", ch2Icon.trim())
        if (ch1Style != null && ch1Style != ButtonCircleStyle.WHITE) j.put("s1", ch1Style.wireCode)
        if (ch2Style != null && ch2Style != ButtonCircleStyle.WHITE) j.put("s2", ch2Style.wireCode)
        if (ch1Mode != null) j.put("m1", ch1Mode.wireName)
        if (ch2Mode != null) j.put("m2", ch2Mode.wireName)
        if (ch1InchingMs != null) j.put("ms1", ch1InchingMs)
        if (ch2InchingMs != null) j.put("ms2", ch2InchingMs)
        if (!remoteUrl.isNullOrBlank()) {
            j.put("ru", remoteUrl.trim())
            val hdrName = remoteHeaderName?.trim().orEmpty()
            if (hdrName.isNotEmpty() && !hdrName.equals(GateDeviceProfile.DEFAULT_REMOTE_HEADER, ignoreCase = true)) {
                j.put("rhn", hdrName)
            }
            if (!remoteHeaderValue.isNullOrBlank()) j.put("rhv", remoteHeaderValue.trim())
            if (!cfAccessClientId.isNullOrBlank()) j.put("cfid", cfAccessClientId.trim())
            if (!cfAccessClientSecret.isNullOrBlank()) j.put("cfs", cfAccessClientSecret.trim())
        }
        if (gateLat != null && gateLng != null && gateLat in -90.0..90.0 && gateLng in -180.0..180.0) {
            j.put("lat", GeoMath.roundCoord5(gateLat))
            j.put("lng", GeoMath.roundCoord5(gateLng))
            if (geofenceRadiusM != null) {
                j.put("rad", GateDeviceProfile.clampGeofenceRadius(geofenceRadiusM))
            }
        }
        if (!camLanUrl.isNullOrBlank() || !camRemoteUrl.isNullOrBlank()) {
            if (!camLanUrl.isNullOrBlank()) j.put("clu", camLanUrl.trim())
            if (!camRemoteUrl.isNullOrBlank()) j.put("cru", camRemoteUrl.trim())
            if (!camStreamSd.isNullOrBlank()) j.put("csd", camStreamSd.trim())
            if (!camStreamHd.isNullOrBlank()) j.put("chd", camStreamHd.trim())
            if (!camReuseGateAuth) {
                j.put("cra", false)
                val chn = camHeaderName?.trim().orEmpty()
                if (chn.isNotEmpty() && !chn.equals(GateDeviceProfile.DEFAULT_REMOTE_HEADER, ignoreCase = true)) {
                    j.put("chn", chn)
                }
                if (!camHeaderValue.isNullOrBlank()) j.put("chv", camHeaderValue.trim())
            }
            if (!camBasicUser.isNullOrBlank()) j.put("cbu", camBasicUser.trim())
            if (!camBasicPass.isNullOrBlank()) j.put("cbp", camBasicPass)
        }
        val cleanHws = homeWifis?.let { HomeWifiEntry.mergeDedupe(it) }.orEmpty()
        if (cleanHws.isNotEmpty()) {
            val arr = org.json.JSONArray()
            for (hw in cleanHws) arr.put(hw.toCompactWire())
            j.put("hw", arr)
        }
        if (!updateUrl.isNullOrBlank()) {
            j.put("upd", updateUrl.trim())
        }
        val encoded = Base64Codec.encodeUrlNoPad(j.toString().toByteArray(Charsets.UTF_8))
        return "$PREFIX$encoded"
    }

    companion object {
        const val PREFIX = "MJG1:"

        fun decode(raw: String): ShareToken {
            val trimmed = raw.trim().replace("\n", "").replace("\r", "").replace(" ", "")
            require(trimmed.startsWith(PREFIX)) { "口令必须以 MJG1: 开头" }
            val payload = trimmed.substring(PREFIX.length)
            require(payload.isNotEmpty()) { "分享口令内容为空" }

            val jsonStr = String(Base64Codec.decodeUrl(payload), Charsets.UTF_8)
            val j = JSONObject(jsonStr)
            val v = j.optInt("v", 0)
            require(v == 1) { "不支持的口令版本: v=$v" }

            val id = j.getString("id").uppercase()
            require(id.length == 12 && id.all { it in '0'..'9' || it in 'A'..'F' }) {
                "无效的设备 ID: $id"
            }

            val slotId = j.getInt("s")
            require(slotId in 0..15) { "无效槽位号: $slotId" }

            val roleStr = j.getString("r").uppercase()
            val role = when (roleStr) {
                "A", "ADMIN" -> KeyRole.ADMIN
                "U", "USER" -> KeyRole.USER
                else -> throw IllegalArgumentException("无效角色: $roleStr")
            }

            val name = j.optString("n", "MJGate User").ifBlank { "MJGate User" }
            val keyB64 = j.getString("k")
            val keyBytes = Base64Codec.decode(keyB64)
            require(keyBytes.size == GateCrypto.KEY_LEN) { "AES 密钥长度必须为 16 字节" }

            val ip = j.optString("ip", "").ifBlank { null }
            val host = j.optString("host", "mjgate.local").ifBlank { "mjgate.local" }
            val ap = j.optString("ap", "").ifBlank { null }
            val app = j.optString("app", "").ifBlank { null }
            val dn = j.optString("dn", "").ifBlank { null }
            val l1 = j.optString("l1", "").ifBlank { null }
            val l2 = j.optString("l2", "").ifBlank { null }
            val i1 = j.optString("i1", "").ifBlank { null }
            val i2 = j.optString("i2", "").ifBlank { null }
            val s1 = j.optString("s1", "").takeIf { it.isNotBlank() }?.let { ButtonCircleStyle.parse(it) }
            val s2 = j.optString("s2", "").takeIf { it.isNotBlank() }?.let { ButtonCircleStyle.parse(it) }
            val m1 = j.optString("m1", "").takeIf { it.isNotBlank() }?.let { RelayMode.parse(it) }
            val m2 = j.optString("m2", "").takeIf { it.isNotBlank() }?.let { RelayMode.parse(it) }
            val ms1 = if (j.has("ms1")) j.optInt("ms1", 500) else null
            val ms2 = if (j.has("ms2")) j.optInt("ms2", 500) else null

            val ru = j.optString("ru", "").ifBlank { null }
            val rhn = j.optString("rhn", "").ifBlank { null }
            val rhv = j.optString("rhv", "").ifBlank { null }
            val cfid = j.optString("cfid", "").ifBlank { null }
            val cfs = j.optString("cfs", "").ifBlank { null }

            val rawLat = if (j.has("lat") && !j.isNull("lat")) j.optDouble("lat", Double.NaN) else Double.NaN
            val rawLng = if (j.has("lng") && !j.isNull("lng")) j.optDouble("lng", Double.NaN) else Double.NaN
            val validGeo = !rawLat.isNaN() && !rawLng.isNaN() && rawLat in -90.0..90.0 && rawLng in -180.0..180.0
            val rad = if (validGeo && j.has("rad")) {
                GateDeviceProfile.clampGeofenceRadius(j.optInt("rad", GateDeviceProfile.DEFAULT_GEOFENCE_RADIUS_M))
            } else {
                null
            }

            return ShareToken(
                v = v,
                deviceId = id,
                slotId = slotId,
                role = role,
                name = name,
                keyB64 = keyB64,
                ip = ip,
                host = host,
                apSsid = ap,
                apPass = app,
                displayName = dn,
                ch1Label = l1,
                ch2Label = l2,
                ch1Icon = i1,
                ch2Icon = i2,
                ch1Style = s1,
                ch2Style = s2,
                ch1Mode = m1,
                ch2Mode = m2,
                ch1InchingMs = ms1,
                ch2InchingMs = ms2,
                remoteUrl = ru,
                remoteHeaderName = rhn,
                remoteHeaderValue = rhv,
                cfAccessClientId = cfid,
                cfAccessClientSecret = cfs,
                gateLat = if (validGeo) rawLat else null,
                gateLng = if (validGeo) rawLng else null,
                geofenceRadiusM = rad,
                camLanUrl = j.optString("clu", "").ifBlank { null },
                camRemoteUrl = j.optString("cru", "").ifBlank { null },
                camStreamSd = j.optString("csd", "").ifBlank { null },
                camStreamHd = j.optString("chd", "").ifBlank { null },
                camHeaderName = j.optString("chn", "").ifBlank { null },
                camHeaderValue = j.optString("chv", "").ifBlank { null },
                camReuseGateAuth = j.optBoolean("cra", true),
                camBasicUser = j.optString("cbu", "").ifBlank { null },
                camBasicPass = j.optString("cbp", "").ifBlank { null },
                homeWifis = j.optJSONArray("hw")?.let { arr ->
                    val list = ArrayList<HomeWifiEntry>(arr.length())
                    for (i in 0 until arr.length()) {
                        HomeWifiEntry.fromCompactWire(arr.optString(i, ""))?.let { list.add(it) }
                    }
                    HomeWifiEntry.mergeDedupe(list).takeIf { it.isNotEmpty() }
                },
                updateUrl = j.optString("upd", "").ifBlank { null }
            )
        }
    }
}
