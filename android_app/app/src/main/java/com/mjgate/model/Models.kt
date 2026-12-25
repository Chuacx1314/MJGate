package com.mjgate.model

import com.mjgate.crypto.Base64Codec
import org.json.JSONObject

enum class KeyRole {
    USER, ADMIN;

    fun wireName(): String = if (this == ADMIN) "ADMIN" else "USER"
    fun displayName(): String = if (this == ADMIN) "管理员" else "普通用户"

    companion object {
        fun parse(raw: String?): KeyRole =
            if (raw.equals("ADMIN", ignoreCase = true) || raw.equals("A", ignoreCase = true)) ADMIN else USER
    }
}

enum class TransportLink(val shortCode: String, val displayLabel: String) {
    LAN("LAN", "LAN 已连接"),
    BLE("BLE", "BLE 已连接"),
    AP("AP", "热点已连接"),
    REMOTE("REM", "远程已连接"),
    OFFLINE("OFF", "未连接")
}

enum class TransportMode(val wireName: String, val shortLabel: String, val fullLabel: String) {
    AUTO("AUTO", "自动", "自动（并行竞速 · 最快链路）"),
    BLE("BLE", "蓝牙", "仅蓝牙（BLE）"),
    LAN("LAN", "LAN", "仅局域网（LAN）"),
    AP("AP", "AP", "仅热点（SoftAP）"),
    REMOTE("REMOTE", "远程", "仅远程（加密通道）");

    companion object {
        fun parse(raw: String?): TransportMode = when {
            raw.equals("HA", ignoreCase = true) -> REMOTE
            else -> values().firstOrNull { it.wireName.equals(raw, ignoreCase = true) } ?: AUTO
        }
    }
}

enum class RelayMode(val wireName: String, val title: String, val subtitle: String) {
    INCHING("INCHING", "点动", "定时吸合断开"),
    LATCH("LATCH", "自锁", "开关翻转"),
    MOMENTARY_HOLD("MOMENTARY_HOLD", "长按吸合", "松开自动断开"),
    INTERLOCK("INTERLOCK", "双路互锁", "防同时吸合"),
    LINKAGE("LINKAGE", "通道联动", "触发联动另一路"),
    COUNTDOWN("COUNTDOWN", "倒计时", "定时自动关闭");

    companion object {
        fun parse(raw: String?): RelayMode =
            values().firstOrNull { it.wireName.equals(raw, ignoreCase = true) } ?: INCHING
    }
}

enum class PowerPolicy(val wireName: String, val title: String) {
    FORCE_OFF("FORCE_OFF", "强制断开"),
    RESTORE("RESTORE", "恢复上次"),
    ON("ON", "吸合");

    companion object {
        fun parse(raw: String?): PowerPolicy =
            values().firstOrNull { it.wireName.equals(raw, ignoreCase = true) } ?: FORCE_OFF
    }
}

class GateApiException(
    val code: String,
    val detail: String = code,
    val retryMs: Long = 0L
) : Exception(if (detail.isNotBlank()) "$code: $detail" else code)

object RbacGuard {
    private val ADMIN_COMMANDS = setOf(
        "relay_config_get", "relay_config_set",
        "net_get", "net_set",
        "mqtt_get", "mqtt_set",
        "periph_get", "periph_set",
        "key_list", "key_add", "key_del", "key_rename", "key_reset_counts",
        "logs_get",
        "ota_status", "ota_url", "ota_confirm", "ota_upload",
        "reboot", "factory_reset"
    )

    fun isAdminCommand(cmd: String): Boolean = ADMIN_COMMANDS.contains(cmd)

    fun requireAdmin(role: KeyRole, cmd: String) {
        if (isAdminCommand(cmd) && role != KeyRole.ADMIN) {
            throw GateApiException("ERR_FORBIDDEN", "需要管理员权限: $cmd")
        }
    }
}

/**
 * Home Wi-Fi proximity rule supporting 3 modes:
 * - Locked router: ssid + bssid (exact BSSID match, prevents common SSID collision)
 * - Hidden Wi-Fi: ssid empty + bssid set (exact BSSID match even when SSID is hidden)
 * - Mesh / multi-node: ssid set + bssid empty (matches all APs sharing the SSID)
 */
data class HomeWifiEntry(
    val ssid: String = "",
    val bssid: String = ""
) {
    fun isValid(): Boolean = ssid.isNotEmpty() || bssid.isNotEmpty()

    fun isLocked(): Boolean = bssid.isNotEmpty()

    fun toDisplayLabel(): String = when {
        ssid.isNotEmpty() && bssid.isNotEmpty() -> "$ssid (锁 ..:${bssid.takeLast(5)})"
        bssid.isNotEmpty() -> "隐藏路由 (..:${bssid.takeLast(5)})"
        else -> ssid
    }

    fun toCompactWire(): String = if (bssid.isNotEmpty()) "$ssid|$bssid" else ssid

    fun toJson(): JSONObject = JSONObject().apply {
        if (ssid.isNotEmpty()) put("ssid", ssid)
        if (bssid.isNotEmpty()) put("bssid", bssid)
    }

    companion object {
        const val MAX_ENTRIES = 16
        private val BSSID_REGEX = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")
        private val PLACEHOLDER_BSSIDS = setOf("00:00:00:00:00:00", "02:00:00:00:00:00", "FF:FF:FF:FF:FF:FF")

        fun normalizeSsid(raw: String?): String {
            val clean = raw?.trim().orEmpty()
                .removePrefix("\"")
                .removeSuffix("\"")
                .trim()
            return if (clean.equals("<unknown ssid>", ignoreCase = true)) "" else clean
        }

        fun normalizeBssid(raw: String?): String {
            val clean = raw?.trim()?.uppercase()?.replace('-', ':').orEmpty()
            return if (BSSID_REGEX.matches(clean) && clean !in PLACEHOLDER_BSSIDS) clean else ""
        }

        fun create(ssid: String?, bssid: String?): HomeWifiEntry? {
            val s = normalizeSsid(ssid)
            val b = normalizeBssid(bssid)
            if (s.isEmpty() && b.isEmpty()) return null
            return HomeWifiEntry(s, b)
        }

        fun parseManualInput(raw: String?): HomeWifiEntry? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            val asBssid = normalizeBssid(trimmed)
            return if (asBssid.isNotEmpty()) {
                HomeWifiEntry(ssid = "", bssid = asBssid)
            } else {
                create(ssid = trimmed, bssid = null)
            }
        }

        fun fromCompactWire(raw: String?): HomeWifiEntry? {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val idx = clean.indexOf('|')
            return if (idx >= 0) {
                create(clean.substring(0, idx), clean.substring(idx + 1))
            } else {
                create(clean, null)
            }
        }

        fun fromJson(j: JSONObject): HomeWifiEntry? =
            create(j.optString("ssid", ""), j.optString("bssid", ""))

        fun mergeDedupe(list: List<HomeWifiEntry>, extra: HomeWifiEntry? = null): List<HomeWifiEntry> {
            val out = ArrayList<HomeWifiEntry>(list.size + 1)
            val seen = HashSet<String>()
            fun tryAdd(e: HomeWifiEntry?) {
                if (e == null || !e.isValid()) return
                val norm = create(e.ssid, e.bssid) ?: return
                val key = if (norm.bssid.isNotEmpty()) "B:${norm.bssid}" else "S:${norm.ssid}"
                if (seen.add(key) && out.size < MAX_ENTRIES) {
                    out.add(norm)
                }
            }
            for (item in list) tryAdd(item)
            tryAdd(extra)
            return out
        }
    }
}

data class GateDeviceProfile(
    val id: String,
    val displayName: String,
    val deviceId: String,
    val slotId: Int,
    val role: KeyRole,
    val keyB64: String,
    val lastSentCounter: Long = 0L,
    val staticIp: String = "",
    val mdnsHost: String = "mjgate.local",
    val apSsid: String = "",
    val apPass: String = "",
    val remoteUrl: String = "",
    val remoteHeaderName: String = DEFAULT_REMOTE_HEADER,
    val remoteHeaderValue: String = "",
    val cfAccessClientId: String = "",
    val cfAccessClientSecret: String = "",
    val gateLat: Double? = null,
    val gateLng: Double? = null,
    val geofenceRadiusM: Int = DEFAULT_GEOFENCE_RADIUS_M,
    val ch1Label: String = "大门",
    val ch2Label: String = "单扇门",
    val ch1Icon: String = GateIconCatalog.DEFAULT_CH1_ICON,
    val ch2Icon: String = GateIconCatalog.DEFAULT_CH2_ICON,
    val ch1Style: ButtonCircleStyle = ButtonCircleStyle.WHITE,
    val ch2Style: ButtonCircleStyle = ButtonCircleStyle.WHITE,
    val ch1Mode: RelayMode = RelayMode.INCHING,
    val ch2Mode: RelayMode = RelayMode.INCHING,
    val ch1InchingMs: Int = 500,
    val ch2InchingMs: Int = 500,
    val ch1CooldownMs: Int = 800,
    val ch2CooldownMs: Int = 800,
    val ch1CountdownSec: Int = 60,
    val ch2CountdownSec: Int = 60,
    val keyLabel: String = "OwnerPhone",
    val lastFwVersion: String = "",
    val camLanUrl: String = "",
    val camRemoteUrl: String = "",
    val camStreamSd: String = "",
    val camStreamHd: String = "",
    val camHeaderName: String = DEFAULT_REMOTE_HEADER,
    val camHeaderValue: String = "",
    val camReuseGateAuth: Boolean = true,
    val camBasicUser: String = "",
    val camBasicPass: String = "",
    val homeWifis: List<HomeWifiEntry> = emptyList()
) {
    fun keyBytes(): ByteArray = Base64Codec.decode(keyB64)

    fun shortSuffix(): String = if (deviceId.length >= 4) deviceId.takeLast(4).uppercase() else deviceId

    fun hasRemoteConfig(): Boolean = remoteUrl.isNotBlank()

    fun hasCameraConfig(): Boolean =
        (camLanUrl.isNotBlank() || camRemoteUrl.isNotBlank()) &&
            (camStreamSd.isNotBlank() || camStreamHd.isNotBlank())

    fun hasDualCameraStreams(): Boolean =
        camStreamSd.isNotBlank() && camStreamHd.isNotBlank() &&
            camStreamSd.trim() != camStreamHd.trim()

    fun resolveCameraStream(preferHd: Boolean): String =
        if (preferHd) camStreamHd.ifBlank { camStreamSd } else camStreamSd.ifBlank { camStreamHd }

    fun hasGateLocation(): Boolean =
        gateLat != null && gateLng != null &&
            gateLat in -90.0..90.0 && gateLng in -180.0..180.0

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("displayName", displayName)
        put("deviceId", deviceId)
        put("slotId", slotId)
        put("role", role.wireName())
        put("keyB64", keyB64)
        put("lastSentCounter", lastSentCounter)
        put("staticIp", staticIp)
        put("mdnsHost", mdnsHost)
        put("apSsid", apSsid)
        put("apPass", apPass)
        put("remoteUrl", remoteUrl)
        put("remoteHeaderName", remoteHeaderName.ifBlank { DEFAULT_REMOTE_HEADER })
        put("remoteHeaderValue", remoteHeaderValue)
        put("cfAccessClientId", cfAccessClientId)
        put("cfAccessClientSecret", cfAccessClientSecret)
        if (hasGateLocation()) {
            put("gateLat", gateLat)
            put("gateLng", gateLng)
        }
        put("geofenceRadiusM", clampGeofenceRadius(geofenceRadiusM))
        put("ch1Label", ch1Label)
        put("ch2Label", ch2Label)
        put("ch1Icon", ch1Icon)
        put("ch2Icon", ch2Icon)
        put("ch1Style", ch1Style.wireCode)
        put("ch2Style", ch2Style.wireCode)
        put("ch1Mode", ch1Mode.wireName)
        put("ch2Mode", ch2Mode.wireName)
        put("ch1InchingMs", ch1InchingMs)
        put("ch2InchingMs", ch2InchingMs)
        put("ch1CooldownMs", ch1CooldownMs)
        put("ch2CooldownMs", ch2CooldownMs)
        put("ch1CountdownSec", ch1CountdownSec)
        put("ch2CountdownSec", ch2CountdownSec)
        put("keyLabel", keyLabel)
        put("lastFwVersion", lastFwVersion)
        put("camLanUrl", camLanUrl)
        put("camRemoteUrl", camRemoteUrl)
        put("camStreamSd", camStreamSd)
        put("camStreamHd", camStreamHd)
        put("camHeaderName", camHeaderName.ifBlank { DEFAULT_REMOTE_HEADER })
        put("camHeaderValue", camHeaderValue)
        put("camReuseGateAuth", camReuseGateAuth)
        put("camBasicUser", camBasicUser)
        put("camBasicPass", camBasicPass)
        if (homeWifis.isNotEmpty()) {
            val hwArr = org.json.JSONArray()
            for (hw in HomeWifiEntry.mergeDedupe(homeWifis)) {
                hwArr.put(hw.toJson())
            }
            put("homeWifis", hwArr)
        }
    }

    companion object {
        const val DEFAULT_REMOTE_HEADER = "X-Gate-Key"
        const val DEFAULT_GEOFENCE_RADIUS_M = 300
        const val MIN_GEOFENCE_RADIUS_M = 100
        const val MAX_GEOFENCE_RADIUS_M = 5000

        fun clampGeofenceRadius(raw: Int): Int =
            raw.coerceIn(MIN_GEOFENCE_RADIUS_M, MAX_GEOFENCE_RADIUS_M)

        fun fromJson(j: JSONObject): GateDeviceProfile {
            val rawLat = if (j.has("gateLat") && !j.isNull("gateLat")) j.optDouble("gateLat", Double.NaN) else Double.NaN
            val rawLng = if (j.has("gateLng") && !j.isNull("gateLng")) j.optDouble("gateLng", Double.NaN) else Double.NaN
            val validCoords = !rawLat.isNaN() && !rawLng.isNaN() && rawLat in -90.0..90.0 && rawLng in -180.0..180.0
            val radius = clampGeofenceRadius(j.optInt("geofenceRadiusM", DEFAULT_GEOFENCE_RADIUS_M))

            return GateDeviceProfile(
                id = j.getString("id"),
                displayName = j.optString("displayName", "MJGate").ifBlank { "MJGate" },
                deviceId = j.getString("deviceId").uppercase(),
                slotId = j.getInt("slotId"),
                role = KeyRole.parse(j.optString("role", "USER")),
                keyB64 = j.getString("keyB64"),
                lastSentCounter = j.optLong("lastSentCounter", 0L),
                staticIp = j.optString("staticIp", ""),
                mdnsHost = j.optString("mdnsHost", "mjgate.local"),
                apSsid = j.optString("apSsid", ""),
                apPass = j.optString("apPass", ""),
                remoteUrl = j.optString("remoteUrl", ""),
                remoteHeaderName = j.optString("remoteHeaderName", DEFAULT_REMOTE_HEADER).ifBlank { DEFAULT_REMOTE_HEADER },
                remoteHeaderValue = j.optString("remoteHeaderValue", ""),
                cfAccessClientId = j.optString("cfAccessClientId", ""),
                cfAccessClientSecret = j.optString("cfAccessClientSecret", ""),
                gateLat = if (validCoords) rawLat else null,
                gateLng = if (validCoords) rawLng else null,
                geofenceRadiusM = radius,
                ch1Label = j.optString("ch1Label", "大门"),
                ch2Label = j.optString("ch2Label", "单扇门"),
                ch1Icon = GateIconCatalog.normalize(j.optString("ch1Icon", GateIconCatalog.DEFAULT_CH1_ICON), 1),
                ch2Icon = GateIconCatalog.normalize(j.optString("ch2Icon", GateIconCatalog.DEFAULT_CH2_ICON), 2),
                ch1Style = ButtonCircleStyle.parse(j.optString("ch1Style", ButtonCircleStyle.WHITE.wireCode)),
                ch2Style = ButtonCircleStyle.parse(j.optString("ch2Style", ButtonCircleStyle.WHITE.wireCode)),
                ch1Mode = RelayMode.parse(j.optString("ch1Mode", "INCHING")),
                ch2Mode = RelayMode.parse(j.optString("ch2Mode", "INCHING")),
                ch1InchingMs = j.optInt("ch1InchingMs", 500),
                ch2InchingMs = j.optInt("ch2InchingMs", 500),
                ch1CooldownMs = j.optInt("ch1CooldownMs", 800),
                ch2CooldownMs = j.optInt("ch2CooldownMs", 800),
                ch1CountdownSec = j.optInt("ch1CountdownSec", 60),
                ch2CountdownSec = j.optInt("ch2CountdownSec", 60),
                keyLabel = j.optString("keyLabel", "MJGate"),
                lastFwVersion = j.optString("lastFwVersion", ""),
                camLanUrl = j.optString("camLanUrl", ""),
                camRemoteUrl = j.optString("camRemoteUrl", ""),
                camStreamSd = j.optString("camStreamSd", ""),
                camStreamHd = j.optString("camStreamHd", ""),
                camHeaderName = j.optString("camHeaderName", DEFAULT_REMOTE_HEADER).ifBlank { DEFAULT_REMOTE_HEADER },
                camHeaderValue = j.optString("camHeaderValue", ""),
                camReuseGateAuth = j.optBoolean("camReuseGateAuth", true),
                camBasicUser = j.optString("camBasicUser", ""),
                camBasicPass = j.optString("camBasicPass", ""),
                homeWifis = run {
                    val arr = j.optJSONArray("homeWifis") ?: return@run emptyList()
                    val parsed = ArrayList<HomeWifiEntry>(arr.length())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        HomeWifiEntry.fromJson(obj)?.let { parsed.add(it) }
                    }
                    HomeWifiEntry.mergeDedupe(parsed)
                }
            )
        }
    }
}

data class DeviceInfo(
    val deviceId: String,
    val model: String,
    val fw: String,
    val proto: Int,
    val pairOpen: Boolean,
    val slot0Bound: Boolean,
    val link: String,
    val lockedOut: Boolean
)

data class DeviceStatus(
    val fw: String,
    val proto: Int,
    val uptimeS: Long,
    val ch1: Boolean,
    val ch2: Boolean,
    val ch1RemMs: Long,
    val ch2RemMs: Long,
    val link: String,
    val staOk: Boolean,
    val staIp: String,
    val rssi: Int,
    val apOn: Boolean,
    val apIp: String,
    val pairOpen: Boolean,
    val mqttOk: Boolean,
    val otaPart: String,
    val otaPending: Boolean
)

data class RelayChannelConfig(
    val ch: Int,
    val label: String,
    val mode: RelayMode,
    val inchingMs: Int,
    val cooldownMs: Int,
    val maxOnSec: Int,
    val interlockDeadMs: Int,
    val countdownSec: Int,
    val powerPolicy: PowerPolicy
)

data class LinkageConfig(
    val enabled: Boolean,
    val triggerCh: Int,
    val targetCh: Int,
    val delayMs: Int,
    val targetOffSec: Int
)

data class RelayAllConfig(
    val channels: List<RelayChannelConfig>,
    val linkage: LinkageConfig
)

object RelayConfigValidator {
    fun validate(channel: RelayChannelConfig): String? {
        if (channel.ch !in 1..2) return "通道编号必须为 1 或 2"
        if (channel.inchingMs !in 100..60000) return "点动时长范围 100~60000 ms"
        if (channel.cooldownMs !in 0..10000) return "防连击冷却范围 0~10000 ms"
        if (channel.maxOnSec < 0) return "最长通电保护不能为负数"
        if (channel.interlockDeadMs !in 50..5000) return "互锁死区延时范围 50~5000 ms"
        if (channel.countdownSec !in 1..86400) return "倒计时范围 1~86400 秒"
        return null
    }

    fun validate(linkage: LinkageConfig): String? {
        if (linkage.triggerCh !in 1..2 || linkage.targetCh !in 1..2) return "联动通道必须为 1 或 2"
        if (linkage.enabled && linkage.triggerCh == linkage.targetCh) return "触发与目标通道不能相同"
        if (linkage.delayMs !in 0..60000) return "触发延时范围 0~60000 ms"
        if (linkage.targetOffSec !in 0..86400) return "目标自动关闭范围 0~86400 秒"
        return null
    }
}

data class KeySlotInfo(
    val slotId: Int,
    val role: KeyRole,
    val name: String,
    val lastCounter: Long,
    val useCount: Long
)

data class IssuedKeyResult(
    val slotId: Int,
    val role: KeyRole,
    val name: String,
    val keyB64: String
)

data class NetConfigModel(
    val wifiEnabled: Boolean,
    val staSsid: String,
    val staIp: String,
    val useStaticIp: Boolean,
    val staticIp: String,
    val staticGw: String,
    val staticMask: String,
    val staticDns: String,
    val apSsid: String,
    val apAlwaysOn: Boolean,
    val apOfflineDelaySec: Int,
    val mdnsHost: String,
    val bleName: String = ""
)

object BleNameValidator {
    const val MAX_UTF8_BYTES = 23

    /**
     * Empty string is allowed and resets firmware BLE advertising name to default MJGate-<suffix>.
     * Returns null when valid, or a Chinese user-facing error message when invalid.
     */
    fun validate(raw: String): String? {
        if (raw.isEmpty()) return null
        val bytes = raw.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_UTF8_BYTES) {
            return "蓝牙广播名不能超过 $MAX_UTF8_BYTES 字节（当前 ${bytes.size} 字节，中文约占 3 字节/字）"
        }
        for (ch in raw) {
            val code = ch.code
            if (code < 0x20 || code == 0x7F) {
                return "蓝牙广播名不能包含控制字符"
            }
        }
        return null
    }
}

data class MqttConfigModel(
    val enabled: Boolean,
    val connected: Boolean,
    val host: String,
    val port: Int,
    val user: String,
    val topicPrefix: String
)

data class PeriphConfigModel(
    val buttonLock: Boolean,
    val ttlLocked: Boolean,
    val rf433Enabled: Boolean,
    val ledEnabled: Boolean = true
)

data class AuditLogEntry(
    val seq: Long,
    val uptimeS: Long,
    val src: String,
    val ch: Int,
    val slotId: Int?,
    val actor: String,
    val action: String,
    val detail: String
)

data class OtaStatusModel(
    val fw: String,
    val part: String,
    val pendingVerify: Boolean,
    val state: String,
    val progress: Int,
    val err: String
)
