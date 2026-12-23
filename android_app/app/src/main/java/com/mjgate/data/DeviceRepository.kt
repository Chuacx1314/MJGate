package com.mjgate.data

import android.content.Context
import com.mjgate.CameraSnapshotCache
import com.mjgate.model.GateDeviceProfile
import com.mjgate.model.HomeWifiEntry
import org.json.JSONArray
import org.json.JSONObject

class DeviceRepository(context: Context) {
    private val appContext = context.applicationContext
    private val secure = SecureKeyStorage(appContext)
    private val metaPrefs = appContext.getSharedPreferences(META_PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun getDevices(): List<GateDeviceProfile> {
        val raw = secure.getSecret(KEY_DEVICES_JSON) ?: return emptyList()
        val legacySsid = try {
            AppPreferences.get(appContext).homeWifiSsid
        } catch (_: Exception) {
            ""
        }
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<GateDeviceProfile>(arr.length())
            for (i in 0 until arr.length()) {
                val p = GateDeviceProfile.fromJson(arr.getJSONObject(i))
                // Smoothly migrate legacy single-SSID preference when profile list is empty
                val migrated = if (p.homeWifis.isEmpty() && legacySsid.isNotBlank()) {
                    HomeWifiEntry.create(legacySsid, null)?.let { p.copy(homeWifis = listOf(it)) } ?: p
                } else {
                    p
                }
                list.add(migrated)
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun getActiveDevice(): GateDeviceProfile? {
        val list = getDevices()
        if (list.isEmpty()) return null
        val activeId = metaPrefs.getString(KEY_ACTIVE_ID, null)
        return list.firstOrNull { it.id == activeId } ?: list.first()
    }

    @Synchronized
    fun getDeviceByIdOrHardwareId(idOrMac: String?): GateDeviceProfile? {
        if (idOrMac.isNullOrBlank()) return getActiveDevice()
        val list = getDevices()
        return list.firstOrNull { it.id == idOrMac || it.deviceId.equals(idOrMac, ignoreCase = true) }
            ?: list.firstOrNull()
    }

    @Synchronized
    fun setActiveDevice(id: String) {
        metaPrefs.edit().putString(KEY_ACTIVE_ID, id).commit()
    }

    @Synchronized
    fun upsertDevice(profile: GateDeviceProfile, setActive: Boolean = false) {
        val list = getDevices().toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) {
            val existing = list[idx]
            val merged = if (existing.keyB64 == profile.keyB64) {
                profile.copy(
                    lastSentCounter = maxOf(existing.lastSentCounter, profile.lastSentCounter),
                    lastFwVersion = profile.lastFwVersion.ifBlank { existing.lastFwVersion }
                )
            } else {
                profile
            }
            list[idx] = merged
        } else {
            list.add(profile)
        }
        saveDevices(list)
        if (setActive || metaPrefs.getString(KEY_ACTIVE_ID, null).isNullOrBlank()) {
            metaPrefs.edit().putString(KEY_ACTIVE_ID, profile.id).commit()
        }
    }

    @Synchronized
    fun deleteDevice(id: String) {
        val list = getDevices().filterNot { it.id == id }
        saveDevices(list)
        if (metaPrefs.getString(KEY_ACTIVE_ID, null) == id) {
            metaPrefs.edit().putString(KEY_ACTIVE_ID, list.firstOrNull()?.id).commit()
        }
        try {
            (appContext as? com.mjgate.MJGateApp)?.snapshotCache?.clearDevice(id)
                ?: CameraSnapshotCache(appContext).clearDevice(id)
        } catch (_: Exception) {
        }
    }

    /**
     * Strictly monotonic counter allocation: increments +1 and persists synchronously BEFORE returning.
     */
    @Synchronized
    fun allocateNextCounter(profileId: String): Long {
        val list = getDevices().toMutableList()
        val idx = list.indexOfFirst { it.id == profileId }
        if (idx < 0) return (System.currentTimeMillis() / 1000L).coerceIn(1L, 0xFFFFFFFFL)
        val current = list[idx]
        val epochSec = (System.currentTimeMillis() / 1000L).coerceIn(1L, 0xFFFFFFFEL)
        val next = maxOf(current.lastSentCounter + 1L, epochSec).coerceAtMost(0xFFFFFFFFL)
        list[idx] = current.copy(lastSentCounter = next)
        saveDevices(list)
        return next
    }

    @Synchronized
    fun syncCounterAtLeast(profileId: String, nextCounterToSend: Long) {
        val minLastSent = (nextCounterToSend - 1L).coerceAtLeast(0L)
        val list = getDevices().toMutableList()
        val idx = list.indexOfFirst { it.id == profileId }
        if (idx < 0) return
        val current = list[idx]
        if (current.lastSentCounter < minLastSent) {
            list[idx] = current.copy(lastSentCounter = minLastSent)
            saveDevices(list)
        }
    }

    @Synchronized
    fun updateCachedFwVersion(profileId: String, fw: String) {
        val clean = fw.trim()
        if (clean.isBlank()) return
        val list = getDevices().toMutableList()
        val idx = list.indexOfFirst { it.id == profileId }
        if (idx < 0) return
        val current = list[idx]
        if (current.lastFwVersion != clean) {
            list[idx] = current.copy(lastFwVersion = clean)
            saveDevices(list)
        }
    }

    @Synchronized
    fun updateGateLocation(profileId: String, lat: Double?, lng: Double?, radiusM: Int) {
        val list = getDevices().toMutableList()
        val idx = list.indexOfFirst { it.id == profileId }
        if (idx < 0) return
        val current = list[idx]
        val clamped = GateDeviceProfile.clampGeofenceRadius(radiusM)
        val validCoords = lat != null && lng != null && lat in -90.0..90.0 && lng in -180.0..180.0
        list[idx] = current.copy(
            gateLat = if (validCoords) lat else null,
            gateLng = if (validCoords) lng else null,
            geofenceRadiusM = clamped
        )
        saveDevices(list)
    }

    @Synchronized
    fun addHomeWifiEntry(profileId: String, entry: HomeWifiEntry): List<HomeWifiEntry> {
        val list = getDevices().toMutableList()
        val idx = list.indexOfFirst { it.id == profileId }
        if (idx < 0) return emptyList()
        val current = list[idx]
        val merged = HomeWifiEntry.mergeDedupe(current.homeWifis, entry)
        if (merged != current.homeWifis) {
            list[idx] = current.copy(homeWifis = merged)
            saveDevices(list)
        }
        return merged
    }

    @Synchronized
    fun removeHomeWifiEntry(profileId: String, entry: HomeWifiEntry): List<HomeWifiEntry> {
        val list = getDevices().toMutableList()
        val idx = list.indexOfFirst { it.id == profileId }
        if (idx < 0) return emptyList()
        val current = list[idx]
        val next = current.homeWifis.filterNot { it == entry }
        list[idx] = current.copy(homeWifis = next)
        saveDevices(list)
        return next
    }

    /**
     * Minimal backup payload: gate devices & keys ONLY (excludes local UI preferences).
     */
    @Synchronized
    fun exportDevicesPayloadJson(): String {
        val devices = getDevices()
        val arr = JSONArray()
        for (p in devices) arr.put(p.toJson())
        return JSONObject().apply {
            put("type", "mjgate_devices_only")
            put("v", 1)
            put("exportedAtMs", System.currentTimeMillis())
            put("activeDeviceId", metaPrefs.getString(KEY_ACTIVE_ID, "").orEmpty())
            put("devices", arr)
        }.toString()
    }

    fun parseBackupPayload(plaintextJson: String): Pair<String?, List<GateDeviceProfile>> {
        val j = JSONObject(plaintextJson)
        val arr = j.optJSONArray("devices") ?: throw IllegalArgumentException("备份内容缺少设备列表")
        val parsed = ArrayList<GateDeviceProfile>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            parsed.add(GateDeviceProfile.fromJson(obj))
        }
        if (parsed.isEmpty()) throw IllegalArgumentException("备份文件中没有可恢复的门控设备")
        val activeId = j.optString("activeDeviceId", "").ifBlank { null }
        return activeId to parsed
    }

    @Synchronized
    fun restoreDevices(devices: List<GateDeviceProfile>, activeDeviceId: String?, replaceAll: Boolean) {
        if (devices.isEmpty()) return
        if (replaceAll) {
            saveDevices(devices)
            val chosen = activeDeviceId?.takeIf { id -> devices.any { it.id == id } } ?: devices.first().id
            metaPrefs.edit().putString(KEY_ACTIVE_ID, chosen).commit()
        } else {
            for (p in devices) {
                upsertDevice(p, setActive = false)
            }
            if (metaPrefs.getString(KEY_ACTIVE_ID, null).isNullOrBlank()) {
                val chosen = activeDeviceId?.takeIf { id -> devices.any { it.id == id } } ?: devices.first().id
                metaPrefs.edit().putString(KEY_ACTIVE_ID, chosen).commit()
            }
        }
    }

    fun getLastEventText(): String = metaPrefs.getString(KEY_LAST_EVENT, "") ?: ""

    fun setLastEventText(text: String) {
        metaPrefs.edit().putString(KEY_LAST_EVENT, text).apply()
    }

    fun getLastLinkLabel(): String = metaPrefs.getString(KEY_LAST_LINK, "") ?: ""

    fun setLastLinkLabel(label: String) {
        metaPrefs.edit().putString(KEY_LAST_LINK, label).apply()
    }

    private fun saveDevices(list: List<GateDeviceProfile>) {
        val arr = JSONArray()
        for (p in list) {
            arr.put(p.toJson())
        }
        secure.putSecret(KEY_DEVICES_JSON, arr.toString())
    }

    companion object {
        private const val META_PREFS = "mjgate_meta"
        private const val KEY_DEVICES_JSON = "devices_json_v1"
        private const val KEY_ACTIVE_ID = "active_device_id"
        private const val KEY_LAST_EVENT = "last_event_text"
        private const val KEY_LAST_LINK = "last_link_label"

        @Volatile
        private var instance: DeviceRepository? = null

        fun get(context: Context): DeviceRepository =
            instance ?: synchronized(this) {
                instance ?: DeviceRepository(context.applicationContext).also { instance = it }
            }
    }
}
