package com.mjgate.data

import android.content.Context
import com.mjgate.model.DockPlacement
import com.mjgate.model.TransportMode

class AppPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var confirmBeforeTrigger: Boolean
        get() = prefs.getBoolean("confirm_before_trigger", false)
        set(value) = prefs.edit().putBoolean("confirm_before_trigger", value).apply()

    var appLockEnabled: Boolean
        get() = prefs.getBoolean("app_lock_enabled", false)
        set(value) { prefs.edit().putBoolean("app_lock_enabled", value).commit() }

    var carModeEnabled: Boolean
        get() = prefs.getBoolean("car_mode_enabled", false)
        set(value) { prefs.edit().putBoolean("car_mode_enabled", value).commit() }

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("auto_start_on_boot", false)
        set(value) { prefs.edit().putBoolean("auto_start_on_boot", value).commit() }

    /**
     * Enables dormant static-dark WallpaperService ONLY when carModeEnabled && com.syu.ms exists,
     * keeping MJGate in FYT's killAllAppButSome() dynamicWhite exemption list.
     */
    var carFytWallpaperKeepAlive: Boolean
        get() = prefs.getBoolean("car_fyt_wallpaper_keep_alive", true)
        set(value) { prefs.edit().putBoolean("car_fyt_wallpaper_keep_alive", value).commit() }

    /**
     * Optional 12s short-lived GATT+CCCD reuse in car mode for faster rapid double-presses.
     * Disabled by default to avoid holding the ESP32's single BLE connection slot.
     */
    var carBleWarmReuse: Boolean
        get() = prefs.getBoolean("car_ble_warm_reuse", false)
        set(value) { prefs.edit().putBoolean("car_ble_warm_reuse", value).commit() }

    /**
     * System-wide floating gate button mode:
     * - "OFF": disabled
     * - "PROXIMITY": hidden outside range, continuously shown inside range (no cooldown)
     * - "ALWAYS": always visible with zero background BLE/Wi-Fi/GPS scans
     */
    var floatingOverlayMode: String
        get() {
            val saved = prefs.getString("floating_overlay_mode", null)
            if (saved != null) return normalizeOverlayMode(saved)
            // Migrate legacy proximityEnabled flag cleanly
            return if (prefs.getBoolean("proximity_enabled", false)) OVERLAY_PROXIMITY else OVERLAY_OFF
        }
        set(value) {
            val normalized = normalizeOverlayMode(value)
            val editor = prefs.edit()
                .putString("floating_overlay_mode", normalized)
                .putBoolean("proximity_enabled", normalized == OVERLAY_PROXIMITY)
            if (normalized == OVERLAY_OFF) {
                editor.putBoolean("last_proximity_in_range", false)
            }
            editor.commit()
        }

    /**
     * Remembers whether the vehicle was last parked inside range so wake/cold-boot
     * keeps the floating overlay visible during the 45s reconnect grace window.
     * Committed synchronously to survive sudden 12V ACC cuts.
     */
    var lastProximityInRange: Boolean
        get() = prefs.getBoolean("last_proximity_in_range", false)
        set(value) { prefs.edit().putBoolean("last_proximity_in_range", value).commit() }

    /**
     * Proximity trigger sources (car-optimized default: ALL = GPS geofence + BLE + Wi-Fi/SoftAP):
     * - "ALL" | "GPS" | "BLE_WIFI"
     */
    var floatingTriggerSource: String
        get() {
            val saved = prefs.getString("floating_trigger_source", null)
            if (saved != null) return normalizeTriggerSource(saved)
            return TRIGGER_ALL
        }
        set(value) = prefs.edit().putString("floating_trigger_source", normalizeTriggerSource(value)).apply()

    var floatingSideRight: Boolean
        get() = prefs.getBoolean("floating_side_right", true)
        set(value) = prefs.edit().putBoolean("floating_side_right", value).apply()

    var floatingPosYRatio: Float
        get() = prefs.getFloat("floating_pos_y_ratio", 0.42f).coerceIn(0.05f, 0.90f)
        set(value) = prefs.edit().putFloat("floating_pos_y_ratio", value.coerceIn(0.05f, 0.90f)).apply()

    /**
     * When true, the system floating overlay starts expanded and never auto-collapses
     * until the user manually taps the collapse chevron button.
     */
    var floatingKeepExpanded: Boolean
        get() = prefs.getBoolean("floating_keep_expanded", false)
        set(value) { prefs.edit().putBoolean("floating_keep_expanded", value).commit() }

    /**
     * Expanded floating UI style:
     * - "ISLAND" (default): Top-center car Dynamic Island with wide side-by-side buttons
     * - "CAPSULE": Edge-anchored side capsule
     */
    var floatingExpandStyle: String
        get() = normalizeExpandStyle(prefs.getString("floating_expand_style", EXPAND_ISLAND).orEmpty())
        set(value) { prefs.edit().putString("floating_expand_style", normalizeExpandStyle(value)).commit() }

    var floatingBallSizeDp: Int
        get() = prefs.getInt("floating_ball_size_dp", DEFAULT_BALL_SIZE_DP).coerceIn(MIN_BALL_SIZE_DP, MAX_BALL_SIZE_DP)
        set(value) = prefs.edit().putInt("floating_ball_size_dp", value.coerceIn(MIN_BALL_SIZE_DP, MAX_BALL_SIZE_DP)).apply()

    var floatingExpandedScalePct: Int
        get() = prefs.getInt("floating_expanded_scale_pct", DEFAULT_EXPANDED_SCALE_PCT).coerceIn(MIN_EXPANDED_SCALE_PCT, MAX_EXPANDED_SCALE_PCT)
        set(value) = prefs.edit().putInt("floating_expanded_scale_pct", value.coerceIn(MIN_EXPANDED_SCALE_PCT, MAX_EXPANDED_SCALE_PCT)).apply()

    var floatingButtonSizeDp: Int
        get() = prefs.getInt("floating_button_size_dp", DEFAULT_BUTTON_SIZE_DP).coerceIn(MIN_BUTTON_SIZE_DP, MAX_BUTTON_SIZE_DP)
        set(value) = prefs.edit().putInt("floating_button_size_dp", value.coerceIn(MIN_BUTTON_SIZE_DP, MAX_BUTTON_SIZE_DP)).apply()

    var floatingIslandTopMarginDp: Int
        get() = prefs.getInt("floating_island_top_margin_dp", DEFAULT_ISLAND_TOP_MARGIN_DP).coerceIn(MIN_ISLAND_TOP_MARGIN_DP, MAX_ISLAND_TOP_MARGIN_DP)
        set(value) = prefs.edit().putInt("floating_island_top_margin_dp", value.coerceIn(MIN_ISLAND_TOP_MARGIN_DP, MAX_ISLAND_TOP_MARGIN_DP)).apply()

    var floatingCollapseHeightDp: Int
        get() = prefs.getInt("floating_collapse_height_dp", DEFAULT_COLLAPSE_HEIGHT_DP).coerceIn(MIN_COLLAPSE_HEIGHT_DP, MAX_COLLAPSE_HEIGHT_DP)
        set(value) = prefs.edit().putInt("floating_collapse_height_dp", value.coerceIn(MIN_COLLAPSE_HEIGHT_DP, MAX_COLLAPSE_HEIGHT_DP)).apply()

    var floatingCollapseGapDp: Int
        get() = prefs.getInt("floating_collapse_gap_dp", DEFAULT_COLLAPSE_GAP_DP).coerceIn(MIN_COLLAPSE_GAP_DP, MAX_COLLAPSE_GAP_DP)
        set(value) = prefs.edit().putInt("floating_collapse_gap_dp", value.coerceIn(MIN_COLLAPSE_GAP_DP, MAX_COLLAPSE_GAP_DP)).apply()

    /**
     * Topway-only: when true, entering reverse gear re-pins the 2038 overlay above CameraView
     * AND collapses the expanded Dynamic Island / capsule down to the floating ball.
     */
    var floatingCollapseOnReverse: Boolean
        get() = prefs.getBoolean("floating_collapse_on_reverse", false)
        set(value) { prefs.edit().putBoolean("floating_collapse_on_reverse", value).commit() }

    fun resetFloatingSizingDefaults() {
        prefs.edit()
            .putInt("floating_ball_size_dp", DEFAULT_BALL_SIZE_DP)
            .putInt("floating_expanded_scale_pct", DEFAULT_EXPANDED_SCALE_PCT)
            .putInt("floating_button_size_dp", DEFAULT_BUTTON_SIZE_DP)
            .putInt("floating_island_top_margin_dp", DEFAULT_ISLAND_TOP_MARGIN_DP)
            .putInt("floating_collapse_height_dp", DEFAULT_COLLAPSE_HEIGHT_DP)
            .putInt("floating_collapse_gap_dp", DEFAULT_COLLAPSE_GAP_DP)
            .apply()
    }

    /**
     * In-app update source URL. Defaults to the official GitHub repository Releases API
     * (https://github.com/Chuacx1314/MJGate). Blank reverts to DEFAULT_UPDATE_URL.
     */
    var appUpdateUrl: String
        get() {
            val saved = prefs.getString("app_update_url", "").orEmpty().trim()
            return saved.ifBlank { DEFAULT_UPDATE_URL }
        }
        set(value) = prefs.edit().putString("app_update_url", value.trim()).apply()

    var appUpdateUseRemoteAuth: Boolean
        get() = prefs.getBoolean("app_update_use_remote_auth", false)
        set(value) = prefs.edit().putBoolean("app_update_use_remote_auth", value).apply()

    var proximityRssiThreshold: Int
        get() = prefs.getInt("proximity_rssi_threshold", -72)
        set(value) = prefs.edit().putInt("proximity_rssi_threshold", value.coerceIn(-95, -40)).apply()

    var intentBroadcastToken: String
        get() = prefs.getString("intent_broadcast_token", "") ?: ""
        set(value) { prefs.edit().putString("intent_broadcast_token", value.trim()).commit() }

    var homeWifiSsid: String
        get() = prefs.getString("home_wifi_ssid", "") ?: ""
        set(value) = prefs.edit().putString("home_wifi_ssid", value.trim()).apply()

    var transportMode: TransportMode
        get() = TransportMode.parse(prefs.getString("transport_mode", TransportMode.AUTO.wireName))
        set(value) = prefs.edit().putString("transport_mode", value.wireName).apply()

    var cameraPreviewEnabled: Boolean
        get() = prefs.getBoolean("camera_preview_enabled", false)
        set(value) = prefs.edit().putBoolean("camera_preview_enabled", value).apply()

    var cameraDefaultHd: Boolean
        get() = prefs.getBoolean("camera_default_hd", false)
        set(value) = prefs.edit().putBoolean("camera_default_hd", value).apply()

    /**
     * Independent local placement state for the in-app fullscreen camera floating gate dock.
     * Strictly isolated from car/system overlay prefs (floating_side_right / floating_pos_y_ratio).
     */
    var camDockPlacement: DockPlacement
        get() = DockPlacement(
            isExpanded = prefs.getBoolean("cam_dock_expanded", true),
            dockedRight = prefs.getBoolean("cam_dock_right", true),
            isSnappedToEdge = prefs.getBoolean("cam_dock_snapped", true),
            xFraction = prefs.getFloat("cam_dock_x_frac", 1f),
            yFraction = prefs.getFloat("cam_dock_y_frac", 0.56f)
        ).normalized()
        set(value) {
            val n = value.normalized()
            prefs.edit()
                .putBoolean("cam_dock_expanded", n.isExpanded)
                .putBoolean("cam_dock_right", n.dockedRight)
                .putBoolean("cam_dock_snapped", n.isSnappedToEdge)
                .putFloat("cam_dock_x_frac", n.xFraction)
                .putFloat("cam_dock_y_frac", n.yFraction)
                .apply()
        }

    /**
     * Local-only optional home Wi-Fi password for disconnected-only reconnect nudges
     * (Android 12+ WifiNetworkSuggestion). NEVER exported into ShareToken or logs.
     * Included ONLY inside password-encrypted .mjgbak local backups (v2+).
     */
    fun getLocalHomeWifiPassword(entry: com.mjgate.model.HomeWifiEntry): String =
        prefs.getString(localWifiPasswordKey(entry), "").orEmpty()

    fun setLocalHomeWifiPassword(entry: com.mjgate.model.HomeWifiEntry, password: String) {
        val k = localWifiPasswordKey(entry)
        val clean = password.trim()
        if (clean.isEmpty()) {
            prefs.edit().remove(k).apply()
        } else {
            prefs.edit().putString(k, clean).apply()
        }
    }

    fun removeLocalHomeWifiPassword(entry: com.mjgate.model.HomeWifiEntry) {
        prefs.edit().remove(localWifiPasswordKey(entry)).apply()
    }

    /**
     * Local-only MJCamProxy (:1986) Admin cam_token keyed by deviceId.
     * NEVER written into ShareToken, remote payloads, or AppEventLog.
     * Included ONLY inside password-encrypted .mjgbak local backups (v2+).
     */
    fun getLocalCamAdminToken(deviceId: String): String =
        prefs.getString(PREFIX_LOCAL_CAM_ADMIN_TOKEN + deviceId.trim().uppercase(), "").orEmpty()

    fun setLocalCamAdminToken(deviceId: String, token: String) {
        val k = PREFIX_LOCAL_CAM_ADMIN_TOKEN + deviceId.trim().uppercase()
        val clean = token.trim()
        if (clean.isEmpty()) {
            prefs.edit().remove(k).apply()
        } else {
            prefs.edit().putString(k, clean).apply()
        }
    }

    fun exportLocalSecrets(): com.mjgate.crypto.BackupLocalSecrets {
        val all = prefs.all
        val camTokens = LinkedHashMap<String, String>()
        val wifiPasswords = LinkedHashMap<String, String>()
        for ((k, v) in all) {
            val s = (v as? String)?.trim().orEmpty()
            if (s.isEmpty()) continue
            when {
                k.startsWith(PREFIX_LOCAL_CAM_ADMIN_TOKEN) -> {
                    val devId = k.removePrefix(PREFIX_LOCAL_CAM_ADMIN_TOKEN).trim().uppercase()
                    if (devId.isNotEmpty()) camTokens[devId] = s
                }
                k.startsWith(PREFIX_LOCAL_WIFI_PASS) -> {
                    val suffix = k.removePrefix(PREFIX_LOCAL_WIFI_PASS).trim()
                    if (suffix.isNotEmpty()) wifiPasswords[suffix] = s
                }
            }
        }
        return com.mjgate.crypto.BackupLocalSecrets(
            camAdminTokens = camTokens,
            homeWifiPasswords = wifiPasswords,
            intentBroadcastToken = intentBroadcastToken
        )
    }

    fun importLocalSecrets(secrets: com.mjgate.crypto.BackupLocalSecrets, replaceAll: Boolean) {
        val editor = prefs.edit()
        if (replaceAll) {
            for (k in prefs.all.keys) {
                if (k.startsWith(PREFIX_LOCAL_CAM_ADMIN_TOKEN) || k.startsWith(PREFIX_LOCAL_WIFI_PASS)) {
                    editor.remove(k)
                }
            }
            editor.putString("intent_broadcast_token", secrets.intentBroadcastToken.trim())
        } else if (secrets.intentBroadcastToken.isNotBlank()) {
            editor.putString("intent_broadcast_token", secrets.intentBroadcastToken.trim())
        }
        secrets.camAdminTokens.forEach { (devId, token) ->
            val ck = devId.trim().uppercase()
            val cv = token.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) {
                editor.putString(PREFIX_LOCAL_CAM_ADMIN_TOKEN + ck, cv)
            }
        }
        secrets.homeWifiPasswords.forEach { (suffix, pass) ->
            val ck = suffix.trim()
            val cv = pass.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) {
                editor.putString(PREFIX_LOCAL_WIFI_PASS + ck, cv)
            }
        }
        editor.commit()
    }

    companion object {
        private const val PREFS_NAME = "mjgate_prefs"

        const val OVERLAY_OFF = "OFF"
        const val OVERLAY_PROXIMITY = "PROXIMITY"
        const val OVERLAY_ALWAYS = "ALWAYS"

        const val TRIGGER_ALL = "ALL"
        const val TRIGGER_GPS = "GPS"
        const val TRIGGER_BLE_WIFI = "BLE_WIFI"

        const val EXPAND_ISLAND = "ISLAND"
        const val EXPAND_CAPSULE = "CAPSULE"

        const val DEFAULT_BALL_SIZE_DP = 50
        const val MIN_BALL_SIZE_DP = 36
        const val MAX_BALL_SIZE_DP = 76

        const val DEFAULT_EXPANDED_SCALE_PCT = 115
        const val MIN_EXPANDED_SCALE_PCT = 80
        const val MAX_EXPANDED_SCALE_PCT = 160

        const val DEFAULT_BUTTON_SIZE_DP = 56
        const val MIN_BUTTON_SIZE_DP = 40
        const val MAX_BUTTON_SIZE_DP = 88

        const val DEFAULT_ISLAND_TOP_MARGIN_DP = 14
        const val MIN_ISLAND_TOP_MARGIN_DP = 0
        const val MAX_ISLAND_TOP_MARGIN_DP = 120

        const val DEFAULT_COLLAPSE_HEIGHT_DP = 36
        const val MIN_COLLAPSE_HEIGHT_DP = 28
        const val MAX_COLLAPSE_HEIGHT_DP = 56

        const val DEFAULT_COLLAPSE_GAP_DP = 10
        const val MIN_COLLAPSE_GAP_DP = 4
        const val MAX_COLLAPSE_GAP_DP = 28

        const val DEFAULT_UPDATE_URL = "https://github.com/Chuacx1314/MJGate"

        private const val PREFIX_LOCAL_WIFI_PASS = "local_home_wifi_pass_"
        private const val PREFIX_LOCAL_CAM_ADMIN_TOKEN = "local_cam_admin_token_"

        fun localWifiPasswordKey(entry: com.mjgate.model.HomeWifiEntry): String =
            PREFIX_LOCAL_WIFI_PASS + if (entry.bssid.isNotEmpty()) {
                "b_${entry.bssid.uppercase()}"
            } else {
                "s_${entry.ssid.trim().lowercase()}"
            }

        private fun normalizeExpandStyle(raw: String): String = when (raw.trim().uppercase()) {
            EXPAND_CAPSULE -> EXPAND_CAPSULE
            else -> EXPAND_ISLAND
        }

        private fun normalizeOverlayMode(raw: String): String = when (raw.trim().uppercase()) {
            OVERLAY_PROXIMITY -> OVERLAY_PROXIMITY
            OVERLAY_ALWAYS -> OVERLAY_ALWAYS
            else -> OVERLAY_OFF
        }

        private fun normalizeTriggerSource(raw: String): String = when (raw.trim().uppercase()) {
            TRIGGER_GPS -> TRIGGER_GPS
            TRIGGER_BLE_WIFI -> TRIGGER_BLE_WIFI
            else -> TRIGGER_ALL
        }

        @Volatile
        private var instance: AppPreferences? = null

        fun get(context: Context): AppPreferences =
            instance ?: synchronized(this) {
                instance ?: AppPreferences(context.applicationContext).also { instance = it }
            }
    }
}
