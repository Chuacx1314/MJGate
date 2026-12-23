#include "audit_log.h"
#include "ble_service.h"
#include "captive_dns.h"
#include "cmd_dispatcher.h"
#include "config_defaults.h"
#include "crypto_auth.h"
#include "http_server.h"
#include "key_store.h"
#include "mqtt_ha.h"
#include "net_manager.h"
#include "ota_manager.h"
#include "peripherals.h"
#include "relay_engine.h"
#include "ttl_cli.h"
#include "esp_task_wdt.h"
#include "nvs_flash.h"
#include <cstdio>

extern "C" void app_main(void) {
    // 1. ABSOLUTE FIRST: force both relays OFF before any other initialization
    RelayEngine::early_safe_init();

    // 2. Ensure task watchdog is armed (10s timeout)
    esp_task_wdt_config_t wdt = {};
    wdt.timeout_ms = 10000;
    wdt.idle_core_mask = 1;  // Single-core CPU0
    wdt.trigger_panic = true;
    esp_task_wdt_reconfigure(&wdt);

    // 3. Initialize NVS
    esp_err_t ret = nvs_flash_init();
    if (ret == ESP_ERR_NVS_NO_FREE_PAGES || ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        ret = nvs_flash_init();
    }
    ESP_ERROR_CHECK(ret);

    // 4. Core subsystems
    AuditLog::init();
    KeyStore::init();
    CryptoAuth::init();
    RelayEngine::init();
    RelayEngine::apply_power_on_policy();
    RelayEngine::set_state_change_callback(MqttHa::on_relay_state_changed);

    OtaManager::init();
    CmdDispatcher::init();
    NetManager::set_sta_event_callback(MqttHa::on_sta_state_changed);
    NetManager::init();
    HttpServer::init();
    CaptiveDns::init();
    BleService::init();
    MqttHa::init();
    Peripherals::init();
    TtlCli::init();

    char dev_id[13];
    KeyStore::get_device_id(dev_id);
    NetConfig ncfg = KeyStore::get_net_config();
    PeriphConfig pcfg = KeyStore::get_periph_config();

    AuditLog::add(SourceType::SYS, 0, 0xFF, "boot", "START", MJGATE_FW_VERSION);

    printf("\r\n========================================================\r\n");
    printf("  MJGate v%s (Single-Core ESP32-SOLO-1) READY\r\n", MJGATE_FW_VERSION);
    printf("  Device ID : %s | Part: %s (pending=%s)\r\n",
           dev_id, OtaManager::running_partition_label(),
           OtaManager::is_pending_verify() ? "YES" : "NO");
    printf("  SoftAP    : %s (ip=%s)\r\n", ncfg.ap_ssid, DEFAULT_AP_IP);
    char ble_name[BLE_NAME_MAX_BYTES + 1];
    KeyStore::get_ble_name(ble_name);
    printf("  BLE Name  : %s\r\n", ble_name);
    if (!KeyStore::is_slot0_bound()) {
        printf("  Slot 0    : UNBOUND | Setup PIN: %s\r\n", pcfg.setup_pin);
    } else {
        printf("  Slot 0    : BOUND (ADMIN active)\r\n");
    }
    printf("  Type 'help' for TTL test commands.\r\n");
    printf("========================================================\r\n");
}
