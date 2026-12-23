#pragma once

#include <cstdint>

constexpr const char* MJGATE_FW_VERSION = "1.0.9";
constexpr const char* MJGATE_MODEL_NAME = "MJ-WIFI-2CH";
constexpr uint8_t MJGATE_PROTO_VERSION = 1;

// Initial 8-digit Setup PIN for Slot 0 (Owner ADMIN) binding over encrypted pair_bind
constexpr const char* DEFAULT_SETUP_PIN = "48291736";

// Default encrypted SoftAP settings (admin can change via App or TTL CLI)
constexpr const char* DEFAULT_AP_SSID_PREFIX = "MJGate-";
constexpr const char* DEFAULT_BLE_NAME_PREFIX = "MJGate-";
constexpr size_t BLE_NAME_MAX_BYTES = 23;  // 31B Scan Response - 6B Service Data - 2B AD header
constexpr const char* DEFAULT_AP_PASS = "MjGate#84F7E0!";
constexpr const char* DEFAULT_MDNS_HOST = "mjgate";
constexpr const char* DEFAULT_DEVICE_NAME = "MJGate";
constexpr const char* DEFAULT_AP_IP = "192.168.4.1";

// Failover & timing defaults
constexpr uint32_t DEFAULT_STA_OFFLINE_AP_ON_SEC = 20;
constexpr uint32_t DEFAULT_STA_RETRY_INTERVAL_SEC = 30;
constexpr uint32_t DEFAULT_AP_ACTIVE_SKIP_SEC = 15;
constexpr uint32_t DEFAULT_AP_IDLE_OFF_SEC = 60;

// Relay safety defaults (Autogate dry contact pulse)
constexpr uint32_t DEFAULT_INCHING_MS = 500;
constexpr uint32_t DEFAULT_COOLDOWN_MS = 800;
constexpr uint32_t DEFAULT_MAX_ON_SEC = 0;         // 0 = unlimited for LATCH
constexpr uint32_t DEFAULT_INTERLOCK_DEAD_MS = 250;
constexpr uint32_t DEADMAN_TIMEOUT_MS = 800;       // Hold-mode keepalive watchdog

// Security & protocol limits
constexpr uint8_t MAX_KEY_SLOTS = 16;
constexpr uint8_t CHALLENGE_POOL_SIZE = 8;
constexpr uint32_t CHALLENGE_TTL_MS = 15000;
constexpr uint32_t PAIR_WINDOW_DEFAULT_SEC = 60;
constexpr size_t ENVELOPE_HDR_LEN = 20;
constexpr size_t ENVELOPE_TAG_LEN = 16;
constexpr size_t ENVELOPE_MIN_LEN = ENVELOPE_HDR_LEN + ENVELOPE_TAG_LEN;
constexpr size_t MAX_FRAME_LEN = 1088;
constexpr size_t MAX_RESP_FRAME_LEN = 4096;
constexpr size_t MAX_AUDIT_ENTRIES = 64;

// OTA safety confirmation delay (after healthy boot)
constexpr uint32_t OTA_CONFIRM_DELAY_MS = 10000;

// Periodic MQTT telemetry heartbeat interval (ms)
constexpr uint32_t MQTT_TELEMETRY_INTERVAL_MS = 60000;

// HTTP & BLE identifiers
constexpr uint16_t HTTP_SERVER_PORT = 80;
constexpr uint16_t BLE_SERVICE_DATA_UUID16 = 0x4D4A;  // 'MJ'
constexpr uint16_t BLE_COMPANY_ID = 0xFFFF;
// 128-bit UUIDs (standard string form):
// Service:        7b9a0001-4d4a-4741-9445-503247415445
// INFO_CHALLENGE: 7b9a0002-4d4a-4741-9445-503247415445
// CMD_TX:         7b9a0003-4d4a-4741-9445-503247415445
// CMD_RX:         7b9a0004-4d4a-4741-9445-503247415445
constexpr const char* BLE_SVC_UUID_STR = "7b9a0001-4d4a-4741-9445-503247415445";
constexpr const char* BLE_CHR_INFO_UUID_STR = "7b9a0002-4d4a-4741-9445-503247415445";
constexpr const char* BLE_CHR_TX_UUID_STR = "7b9a0003-4d4a-4741-9445-503247415445";
constexpr const char* BLE_CHR_RX_UUID_STR = "7b9a0004-4d4a-4741-9445-503247415445";
