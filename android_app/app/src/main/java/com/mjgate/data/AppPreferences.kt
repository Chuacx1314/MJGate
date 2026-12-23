package com.mjgate.data

import android.content.Context
import com.mjgate.model.TransportMode

class AppPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var confirmBeforeTrigger: Boolean
        get() = prefs.getBoolean("confirm_before_trigger", false)
        set(value) = prefs.edit().putBoolean("confirm_before_trigger", value).apply()

    var carModeEnabled: Boolean
        get() = prefs.getBoolean("car_mode_enabled", false)
        set(value) = prefs.edit().putBoolean("car_mode_enabled", value).apply()

    var autoStartOnBoot: Boolean
        get() = prefs.getBoolean("auto_start_on_boot", false)
        set(value) = prefs.edit().putBoolean("auto_start_on_boot", value).apply()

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
            prefs.edit()
                .putString("floating_overlay_mode", normalized)
                .putBoolean("proximity_enabled", normalized == OVERLAY_PROXIMITY)
                .apply()
        }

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
        set(value) = prefs.edit().putBoolean("floating_keep_expanded", value).apply()

    var proximityRssiThreshold: Int
        get() = prefs.getInt("proximity_rssi_threshold", -72)
        set(value) = prefs.edit().putInt("proximity_rssi_threshold", value.coerceIn(-95, -40)).apply()

    var intentBroadcastToken: String
        get() = prefs.getString("intent_broadcast_token", "") ?: ""
        set(value) = prefs.edit().putString("intent_broadcast_token", value.trim()).apply()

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

    companion object {
        private const val PREFS_NAME = "mjgate_prefs"

        const val OVERLAY_OFF = "OFF"
        const val OVERLAY_PROXIMITY = "PROXIMITY"
        const val OVERLAY_ALWAYS = "ALWAYS"

        const val TRIGGER_ALL = "ALL"
        const val TRIGGER_GPS = "GPS"
        const val TRIGGER_BLE_WIFI = "BLE_WIFI"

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
