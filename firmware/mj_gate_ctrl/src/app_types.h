#pragma once

#include <cstdint>
#include <cstddef>
#include <strings.h>

enum class KeyRole : uint8_t {
    USER = 0,
    ADMIN = 1,
};

enum class RelayMode : uint8_t {
    INCHING = 0,         // Timed pulse + cooldown
    LATCH = 1,           // Toggle ON/OFF + optional max_on_sec
    MOMENTARY_HOLD = 2,  // Deadman hold (300ms ping, 800ms release)
    INTERLOCK = 3,       // Turning one ON turns other OFF after deadtime
    LINKAGE = 4,         // Triggering CH1 triggers CH2 after delay
    COUNTDOWN = 5,       // ON for countdown_sec then OFF
};

enum class PowerOnPolicy : uint8_t {
    FORCE_OFF = 0,
    RESTORE = 1,
    FORCE_ON = 2,
};

enum class SourceType : uint8_t {
    LAN = 0,
    BLE = 1,
    AP = 2,
    MQTT = 3,
    BTN = 4,
    TTL = 5,
    SYS = 6,
    LINK = 7,
    REMOTE = 8,
};

inline const char* role_to_str(KeyRole r) {
    return (r == KeyRole::ADMIN) ? "ADMIN" : "USER";
}

inline const char* relay_mode_to_str(RelayMode m) {
    switch (m) {
        case RelayMode::INCHING:        return "INCHING";
        case RelayMode::LATCH:          return "LATCH";
        case RelayMode::MOMENTARY_HOLD: return "MOMENTARY_HOLD";
        case RelayMode::INTERLOCK:      return "INTERLOCK";
        case RelayMode::LINKAGE:        return "LINKAGE";
        case RelayMode::COUNTDOWN:      return "COUNTDOWN";
        default:                        return "INCHING";
    }
}

inline bool parse_relay_mode(const char* s, RelayMode* out) {
    if (!s || !out) return false;
    if (strcasecmp(s, "INCHING") == 0)        { *out = RelayMode::INCHING; return true; }
    if (strcasecmp(s, "LATCH") == 0)          { *out = RelayMode::LATCH; return true; }
    if (strcasecmp(s, "MOMENTARY_HOLD") == 0 || strcasecmp(s, "HOLD") == 0) {
        *out = RelayMode::MOMENTARY_HOLD; return true;
    }
    if (strcasecmp(s, "INTERLOCK") == 0)      { *out = RelayMode::INTERLOCK; return true; }
    if (strcasecmp(s, "LINKAGE") == 0)        { *out = RelayMode::LINKAGE; return true; }
    if (strcasecmp(s, "COUNTDOWN") == 0)      { *out = RelayMode::COUNTDOWN; return true; }
    return false;
}

inline const char* power_policy_to_str(PowerOnPolicy p) {
    switch (p) {
        case PowerOnPolicy::RESTORE:  return "RESTORE";
        case PowerOnPolicy::FORCE_ON: return "ON";
        default:                      return "FORCE_OFF";
    }
}

inline const char* source_to_str(SourceType s) {
    switch (s) {
        case SourceType::LAN:  return "LAN";
        case SourceType::BLE:  return "BLE";
        case SourceType::AP:   return "AP";
        case SourceType::MQTT: return "MQTT";
        case SourceType::BTN:  return "BTN";
        case SourceType::TTL:  return "TTL";
        case SourceType::LINK:   return "LINK";
        case SourceType::REMOTE: return "REM";
        default:                 return "SYS";
    }
}

struct KeySlot {
    uint8_t used;            // 0 or 1
    uint8_t role;            // KeyRole
    uint8_t reserved[2];
    uint8_t key[16];         // AES-128 key
    uint32_t last_counter;   // Strict monotonic replay protection
    uint32_t use_count;      // Total authenticated calls
    char name[24];           // UTF-8 readable label
};

struct RelayChannelConfig {
    uint8_t mode;                 // RelayMode
    uint8_t power_on_policy;      // PowerOnPolicy (LATCH only)
    uint8_t last_latch_state;     // Saved for RESTORE
    uint8_t reserved;
    uint32_t inching_ms;          // 100..60000
    uint32_t cooldown_ms;         // 0..10000
    uint32_t max_on_sec;          // 0 = unlimited
    uint32_t interlock_dead_ms;   // 50..5000
    uint32_t countdown_sec;       // 1..86400
    char label[24];               // e.g. "大门", "单扇门"
};

struct LinkageConfig {
    uint8_t enabled;              // 0 or 1
    uint8_t trigger_ch;           // 1 or 2
    uint8_t target_ch;            // 1 or 2
    uint8_t reserved;
    uint32_t delay_ms;            // 0..60000
    uint32_t target_off_sec;      // 0 = use target channel mode
};

struct RelayAllConfig {
    uint32_t magic;
    uint16_t version;
    uint16_t reserved;
    RelayChannelConfig ch[2];
    LinkageConfig linkage;
};

struct NetConfig {
    uint32_t magic;
    uint16_t version;
    uint8_t wifi_enabled;
    uint8_t use_static_ip;
    uint8_t ap_always_on;
    uint8_t reserved[3];
    char sta_ssid[33];
    char sta_pass[65];
    char static_ip[16];
    char static_gw[16];
    char static_mask[16];
    char static_dns[16];
    char ap_ssid[33];
    char ap_pass[65];
    uint32_t ap_offline_delay_sec;
    uint32_t sta_retry_sec;
    uint32_t ap_idle_off_sec;
    char mdns_host[24];
};

struct MqttConfig {
    uint32_t magic;
    uint16_t version;
    uint8_t enabled;
    uint8_t reserved;
    char host[64];
    uint16_t port;
    uint16_t reserved2;
    char user[32];
    char pass[64];
    char topic_prefix[32];
};

struct PeriphConfig {
    uint32_t magic;
    uint16_t version;
    uint8_t button_lock;
    uint8_t ttl_locked;
    uint8_t rf433_enabled;
    uint8_t reserved[3];
    char setup_pin[12];
};

struct AuditEntry {
    uint32_t seq;
    uint32_t uptime_s;
    uint8_t source;    // SourceType
    uint8_t ch;        // 0=sys, 1=CH1, 2=CH2
    uint8_t slot_id;   // 0..15 or 0xFF for non-key
    uint8_t reserved;
    char actor[24];
    char action[24];
    char detail[32];
};

// Frame direction flags (header[1])
constexpr uint8_t DIR_CLIENT_CMD  = 0x01;
constexpr uint8_t DIR_ESP_RESP    = 0x02;
constexpr uint8_t DIR_PAIR_BIND   = 0x03;
constexpr uint8_t DIR_PAIR_RESP   = 0x04;

// BLE status flags byte (in INFO_CHALLENGE[1] and Scan Response service data)
constexpr uint8_t BLE_FLAG_WIFI_STA     = (1u << 0);
constexpr uint8_t BLE_FLAG_AP_ON        = (1u << 1);
constexpr uint8_t BLE_FLAG_PAIR_OPEN    = (1u << 2);
constexpr uint8_t BLE_FLAG_CH1_ON       = (1u << 3);
constexpr uint8_t BLE_FLAG_CH2_ON       = (1u << 4);
constexpr uint8_t BLE_FLAG_LOCKED_OUT   = (1u << 5);
constexpr uint8_t BLE_FLAG_SLOT0_BOUND  = (1u << 6);

// Error codes (for JSON responses)
constexpr const char* ERR_LOCKED_OUT     = "ERR_LOCKED_OUT";
constexpr const char* ERR_AUTH_FAILED    = "ERR_AUTH_FAILED";
constexpr const char* ERR_REPLAY         = "ERR_REPLAY";
constexpr const char* ERR_NONCE_INVALID  = "ERR_NONCE_INVALID";
constexpr const char* ERR_FORBIDDEN      = "ERR_FORBIDDEN";
constexpr const char* ERR_PAIR_CLOSED    = "ERR_PAIR_CLOSED";
constexpr const char* ERR_SLOT_FULL      = "ERR_SLOT_FULL";
constexpr const char* ERR_BAD_PARAM      = "ERR_BAD_PARAM";
constexpr const char* ERR_COOLDOWN       = "ERR_COOLDOWN";
constexpr const char* ERR_BUSY           = "ERR_BUSY";
constexpr const char* ERR_OTA_FAILED     = "ERR_OTA_FAILED";
constexpr const char* ERR_INTERNAL       = "ERR_INTERNAL";
