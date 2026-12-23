#include "net_manager.h"
#include "audit_log.h"
#include "config_defaults.h"
#include "key_store.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "lwip/inet.h"
#include "mdns.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cstdio>
#include <cstring>

namespace NetManager {

namespace {

constexpr const char* TAG = "netmgr";

enum class ApOverride : uint8_t {
    AUTO = 0,
    FORCE_ON = 1,
    FORCE_OFF = 2,
};

SemaphoreHandle_t s_mutex = nullptr;
esp_netif_t* s_sta_netif = nullptr;
esp_netif_t* s_ap_netif = nullptr;
NetConfig s_cfg;

bool s_sta_connected = false;
bool s_ap_active = false;
bool s_mdns_started = false;
bool s_pairing_ap_hold = false;
ApOverride s_ap_override = ApOverride::AUTO;

uint8_t s_ap_clients = 0;
char s_sta_ip[16] = "0.0.0.0";
int64_t s_sta_offline_since_us = 0;
int64_t s_last_sta_retry_us = 0;
int64_t s_last_ap_traffic_us = 0;
int64_t s_ap_idle_since_us = 0;
bool s_sta_connecting = false;

StaEventCb s_sta_cb = nullptr;

int64_t now_us() { return esp_timer_get_time(); }

void configure_sta_ip() {
    if (!s_sta_netif) return;
    if (s_cfg.use_static_ip && s_cfg.static_ip[0] && s_cfg.static_gw[0]) {
        esp_netif_dhcpc_stop(s_sta_netif);
        esp_netif_ip_info_t info = {};
        info.ip.addr = inet_addr(s_cfg.static_ip);
        info.gw.addr = inet_addr(s_cfg.static_gw);
        info.netmask.addr = inet_addr(s_cfg.static_mask[0] ? s_cfg.static_mask : "255.255.255.0");
        esp_netif_set_ip_info(s_sta_netif, &info);
        if (s_cfg.static_dns[0]) {
            esp_netif_dns_info_t dns = {};
            dns.ip.u_addr.ip4.addr = inet_addr(s_cfg.static_dns);
            dns.ip.type = ESP_IPADDR_TYPE_V4;
            esp_netif_set_dns_info(s_sta_netif, ESP_NETIF_DNS_MAIN, &dns);
        }
    } else {
        esp_netif_dhcpc_start(s_sta_netif);
    }
}

void start_mdns_if_needed() {
    if (s_mdns_started) return;
    if (mdns_init() != ESP_OK) return;
    char host[24];
    strncpy(host, s_cfg.mdns_host[0] ? s_cfg.mdns_host : DEFAULT_MDNS_HOST, sizeof(host) - 1);
    host[sizeof(host) - 1] = '\0';
    mdns_hostname_set(host);
    mdns_instance_name_set("MJGate Controller");
    char dev_id[13];
    KeyStore::get_device_id(dev_id);
    mdns_txt_item_t txt[] = {
        {"id", dev_id},
        {"ver", MJGATE_FW_VERSION},
        {"proto", "1"},
    };
    mdns_service_add("MJGate", "_mjgate", "_tcp", HTTP_SERVER_PORT, txt, 3);
    s_mdns_started = true;
}

void apply_wifi_mode_and_configs(bool want_sta, bool want_ap) {
    wifi_mode_t target = WIFI_MODE_NULL;
    if (want_sta && want_ap) target = WIFI_MODE_APSTA;
    else if (want_sta)       target = WIFI_MODE_STA;
    else if (want_ap)        target = WIFI_MODE_AP;

    wifi_mode_t current = WIFI_MODE_NULL;
    esp_wifi_get_mode(&current);

    if (target == WIFI_MODE_NULL) {
        if (current != WIFI_MODE_NULL) esp_wifi_set_mode(WIFI_MODE_NULL);
        s_ap_active = false;
        s_sta_connected = false;
        s_sta_connecting = false;
        return;
    }

    if (current != target) {
        esp_wifi_set_mode(target);
    }

    if (want_ap && !s_ap_active) {
        wifi_config_t ap_cfg = {};
        strncpy(reinterpret_cast<char*>(ap_cfg.ap.ssid), s_cfg.ap_ssid, sizeof(ap_cfg.ap.ssid) - 1);
        ap_cfg.ap.ssid_len = static_cast<uint8_t>(strlen(s_cfg.ap_ssid));
        strncpy(reinterpret_cast<char*>(ap_cfg.ap.password), s_cfg.ap_pass, sizeof(ap_cfg.ap.password) - 1);
        ap_cfg.ap.channel = 6;
        ap_cfg.ap.max_connection = 4;
        ap_cfg.ap.authmode = (strlen(s_cfg.ap_pass) >= 8) ? WIFI_AUTH_WPA2_PSK : WIFI_AUTH_OPEN;
        esp_wifi_set_config(WIFI_IF_AP, &ap_cfg);
        s_ap_active = true;
        s_ap_idle_since_us = 0;
        AuditLog::add(SourceType::SYS, 0, 0xFF, "net", "AP_ON", s_cfg.ap_ssid);
    } else if (!want_ap && s_ap_active) {
        s_ap_active = false;
        s_ap_clients = 0;
        AuditLog::add(SourceType::SYS, 0, 0xFF, "net", "AP_OFF");
    }

    if (want_sta && s_cfg.sta_ssid[0]) {
        wifi_config_t sta_cfg = {};
        strncpy(reinterpret_cast<char*>(sta_cfg.sta.ssid), s_cfg.sta_ssid, sizeof(sta_cfg.sta.ssid) - 1);
        strncpy(reinterpret_cast<char*>(sta_cfg.sta.password), s_cfg.sta_pass, sizeof(sta_cfg.sta.password) - 1);
        sta_cfg.sta.threshold.authmode = strlen(s_cfg.sta_pass) > 0 ? WIFI_AUTH_WPA2_PSK : WIFI_AUTH_OPEN;
        sta_cfg.sta.pmf_cfg.capable = true;
        sta_cfg.sta.pmf_cfg.required = false;
        esp_wifi_set_config(WIFI_IF_STA, &sta_cfg);
        configure_sta_ip();
    }
}

void wifi_event_handler(void*, esp_event_base_t base, int32_t id, void* data) {
    if (base == WIFI_EVENT) {
        if (id == WIFI_EVENT_STA_START) {
            xSemaphoreTake(s_mutex, portMAX_DELAY);
            bool should_conn = (s_cfg.wifi_enabled && s_cfg.sta_ssid[0]);
            xSemaphoreGive(s_mutex);
            if (should_conn) {
                s_sta_connecting = true;
                esp_wifi_connect();
            }
        } else if (id == WIFI_EVENT_STA_DISCONNECTED) {
            bool was_connected = false;
            xSemaphoreTake(s_mutex, portMAX_DELAY);
            was_connected = s_sta_connected;
            s_sta_connected = false;
            s_sta_connecting = false;
            strcpy(s_sta_ip, "0.0.0.0");
            if (s_sta_offline_since_us == 0) {
                s_sta_offline_since_us = now_us();
            }
            xSemaphoreGive(s_mutex);
            if (was_connected) {
                AuditLog::add(SourceType::SYS, 0, 0xFF, "net", "STA_DOWN");
                if (s_sta_cb) s_sta_cb(false);
            }
        } else if (id == WIFI_EVENT_AP_STACONNECTED) {
            xSemaphoreTake(s_mutex, portMAX_DELAY);
            s_ap_clients++;
            s_ap_idle_since_us = 0;
            xSemaphoreGive(s_mutex);
        } else if (id == WIFI_EVENT_AP_STADISCONNECTED) {
            xSemaphoreTake(s_mutex, portMAX_DELAY);
            if (s_ap_clients > 0) s_ap_clients--;
            xSemaphoreGive(s_mutex);
        }
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        auto* ev = static_cast<ip_event_got_ip_t*>(data);
        xSemaphoreTake(s_mutex, portMAX_DELAY);
        s_sta_connected = true;
        s_sta_connecting = false;
        s_sta_offline_since_us = 0;
        snprintf(s_sta_ip, sizeof(s_sta_ip), IPSTR, IP2STR(&ev->ip_info.ip));
        xSemaphoreGive(s_mutex);
        start_mdns_if_needed();
        AuditLog::add(SourceType::SYS, 0, 0xFF, "net", "STA_UP", s_sta_ip);
        if (s_sta_cb) s_sta_cb(true);
    }
}

void failover_task(void*) {
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        if (!s_mutex) continue;
        xSemaphoreTake(s_mutex, portMAX_DELAY);
        int64_t now = now_us();

        bool want_sta = (s_cfg.wifi_enabled != 0) && (s_cfg.sta_ssid[0] != '\0');
        bool want_ap = false;

        if (s_ap_override == ApOverride::FORCE_ON || s_pairing_ap_hold || s_cfg.ap_always_on) {
            want_ap = true;
        } else if (s_ap_override == ApOverride::FORCE_OFF) {
            want_ap = false;
        } else {
            // AUTO failover mode
            if (!want_sta) {
                want_ap = true;
            } else if (!s_sta_connected) {
                if (s_sta_offline_since_us == 0) s_sta_offline_since_us = now;
                int64_t off_sec = (now - s_sta_offline_since_us) / 1000000LL;
                if (off_sec >= static_cast<int64_t>(s_cfg.ap_offline_delay_sec)) {
                    want_ap = true;
                } else {
                    want_ap = s_ap_active;
                }
            } else {
                // STA connected: keep AP up while clients connected or idle grace period not expired
                if (s_ap_active) {
                    if (s_ap_clients > 0) {
                        s_ap_idle_since_us = 0;
                        want_ap = true;
                    } else {
                        if (s_ap_idle_since_us == 0) s_ap_idle_since_us = now;
                        int64_t idle_sec = (now - s_ap_idle_since_us) / 1000000LL;
                        want_ap = (idle_sec < static_cast<int64_t>(s_cfg.ap_idle_off_sec));
                    }
                }
            }
        }

        // Apply mode transitions if needed
        wifi_mode_t cur_mode = WIFI_MODE_NULL;
        esp_wifi_get_mode(&cur_mode);
        bool cur_has_sta = (cur_mode == WIFI_MODE_STA || cur_mode == WIFI_MODE_APSTA);
        bool cur_has_ap  = (cur_mode == WIFI_MODE_AP  || cur_mode == WIFI_MODE_APSTA);
        if (want_sta != cur_has_sta || want_ap != cur_has_ap) {
            apply_wifi_mode_and_configs(want_sta, want_ap);
            if (want_sta && !cur_has_sta) {
                s_last_sta_retry_us = now;
                s_sta_connecting = true;
                esp_wifi_connect();
            }
        }

        // Background STA reconnect (skip if active SoftAP encrypted traffic within 15s)
        if (want_sta && !s_sta_connected && !s_sta_connecting) {
            int64_t retry_gap_s = (now - s_last_sta_retry_us) / 1000000LL;
            int64_t ap_busy_s = (s_last_ap_traffic_us > 0) ? ((now - s_last_ap_traffic_us) / 1000000LL) : 9999;
            if (retry_gap_s >= static_cast<int64_t>(s_cfg.sta_retry_sec) &&
                (!s_ap_active || ap_busy_s >= static_cast<int64_t>(DEFAULT_AP_ACTIVE_SKIP_SEC))) {
                s_last_sta_retry_us = now;
                s_sta_connecting = true;
                esp_wifi_connect();
            }
        }

        xSemaphoreGive(s_mutex);
    }
}

}  // namespace

void init() {
    if (!s_mutex) s_mutex = xSemaphoreCreateMutex();
    s_cfg = KeyStore::get_net_config();

    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    s_sta_netif = esp_netif_create_default_wifi_sta();
    s_ap_netif = esp_netif_create_default_wifi_ap();

    wifi_init_config_t init_cfg = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&init_cfg));
    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_RAM));

    ESP_ERROR_CHECK(esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, &wifi_event_handler, nullptr));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, &wifi_event_handler, nullptr));

    s_sta_offline_since_us = now_us();
    bool has_sta = (s_cfg.wifi_enabled != 0) && (s_cfg.sta_ssid[0] != '\0');
    bool start_ap = (!has_sta) || (s_cfg.ap_always_on != 0);
    apply_wifi_mode_and_configs(has_sta, start_ap);
    ESP_ERROR_CHECK(esp_wifi_start());
    if (s_ap_active) {
        start_mdns_if_needed();
    }

    xTaskCreate(failover_task, "net_failover", 4096, nullptr, 4, nullptr);
    ESP_LOGI(TAG, "Initialized (has_sta=%d, start_ap=%d)", has_sta, start_ap);
}

void apply_config_update(const NetConfig& cfg) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    bool sta_changed = (strcmp(s_cfg.sta_ssid, cfg.sta_ssid) != 0 ||
                        strcmp(s_cfg.sta_pass, cfg.sta_pass) != 0 ||
                        s_cfg.wifi_enabled != cfg.wifi_enabled ||
                        s_cfg.use_static_ip != cfg.use_static_ip ||
                        strcmp(s_cfg.static_ip, cfg.static_ip) != 0);
    bool ap_changed = (strcmp(s_cfg.ap_ssid, cfg.ap_ssid) != 0 ||
                       strcmp(s_cfg.ap_pass, cfg.ap_pass) != 0);
    s_cfg = cfg;
    if (sta_changed) {
        esp_wifi_disconnect();
        s_sta_connected = false;
        s_sta_connecting = false;
        s_sta_offline_since_us = now_us();
        s_last_sta_retry_us = 0;
        bool want_sta = (s_cfg.wifi_enabled && s_cfg.sta_ssid[0]);
        apply_wifi_mode_and_configs(want_sta, s_ap_active || !want_sta || s_cfg.ap_always_on);
        if (want_sta) {
            s_sta_connecting = true;
            esp_wifi_connect();
        }
    } else if (ap_changed && s_ap_active) {
        s_ap_active = false;  // force reconfigure
        apply_wifi_mode_and_configs(s_cfg.wifi_enabled && s_cfg.sta_ssid[0], true);
    }
    xSemaphoreGive(s_mutex);
}

bool is_sta_connected() { return s_sta_connected; }
bool is_ap_active() { return s_ap_active; }
uint8_t ap_client_count() { return s_ap_clients; }

int8_t sta_rssi() {
    if (!s_sta_connected) return 0;
    wifi_ap_record_t info = {};
    if (esp_wifi_sta_get_ap_info(&info) == ESP_OK) return info.rssi;
    return 0;
}

void get_sta_ip(char out[16]) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    strncpy(out, s_sta_ip, 15);
    out[15] = '\0';
    xSemaphoreGive(s_mutex);
}

void get_ap_ip(char out[16]) {
    strncpy(out, DEFAULT_AP_IP, 15);
    out[15] = '\0';
}

const char* link_mode_str() {
    if (s_sta_connected && s_ap_active) return "LAN+AP";
    if (s_sta_connected) return "LAN";
    if (s_ap_active) return "AP";
    return "OFFLINE";
}

void notify_ap_auth_traffic() {
    if (!s_mutex) return;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_last_ap_traffic_us = now_us();
    xSemaphoreGive(s_mutex);
}

void set_pairing_ap_hold(bool hold) {
    if (!s_mutex) return;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_pairing_ap_hold = hold;
    xSemaphoreGive(s_mutex);
}

void set_wifi_enabled(bool en) {
    NetConfig cfg = KeyStore::get_net_config();
    cfg.wifi_enabled = en ? 1 : 0;
    KeyStore::save_net_config(cfg);
    apply_config_update(cfg);
}

void set_ap_manual(bool on) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_ap_override = on ? ApOverride::FORCE_ON : ApOverride::FORCE_OFF;
    xSemaphoreGive(s_mutex);
}

void set_ap_auto() {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_ap_override = ApOverride::AUTO;
    s_ap_idle_since_us = 0;
    xSemaphoreGive(s_mutex);
}

void set_ap_always_on(bool on) {
    NetConfig cfg = KeyStore::get_net_config();
    cfg.ap_always_on = on ? 1 : 0;
    KeyStore::save_net_config(cfg);
    apply_config_update(cfg);
}

bool set_sta_credentials(const char* ssid, const char* pass) {
    if (!ssid || strlen(ssid) > 32 || (pass && strlen(pass) > 64)) return false;
    NetConfig cfg = KeyStore::get_net_config();
    memset(cfg.sta_ssid, 0, sizeof(cfg.sta_ssid));
    memset(cfg.sta_pass, 0, sizeof(cfg.sta_pass));
    strncpy(cfg.sta_ssid, ssid, 32);
    if (pass) strncpy(cfg.sta_pass, pass, 64);
    cfg.wifi_enabled = 1;
    KeyStore::save_net_config(cfg);
    apply_config_update(cfg);
    return true;
}

bool set_ap_credentials(const char* ssid, const char* pass) {
    if (!ssid || strlen(ssid) < 1 || strlen(ssid) > 32) return false;
    if (pass && strlen(pass) > 0 && strlen(pass) < 8) return false;
    NetConfig cfg = KeyStore::get_net_config();
    memset(cfg.ap_ssid, 0, sizeof(cfg.ap_ssid));
    memset(cfg.ap_pass, 0, sizeof(cfg.ap_pass));
    strncpy(cfg.ap_ssid, ssid, 32);
    if (pass) strncpy(cfg.ap_pass, pass, 64);
    KeyStore::save_net_config(cfg);
    apply_config_update(cfg);
    return true;
}

bool set_static_ip(const char* ip, const char* gw, const char* mask, const char* dns) {
    if (!ip || !gw || !mask) return false;
    NetConfig cfg = KeyStore::get_net_config();
    cfg.use_static_ip = 1;
    strncpy(cfg.static_ip, ip, sizeof(cfg.static_ip) - 1);
    strncpy(cfg.static_gw, gw, sizeof(cfg.static_gw) - 1);
    strncpy(cfg.static_mask, mask, sizeof(cfg.static_mask) - 1);
    strncpy(cfg.static_dns, (dns && dns[0]) ? dns : gw, sizeof(cfg.static_dns) - 1);
    KeyStore::save_net_config(cfg);
    apply_config_update(cfg);
    return true;
}

void set_dhcp() {
    NetConfig cfg = KeyStore::get_net_config();
    cfg.use_static_ip = 0;
    KeyStore::save_net_config(cfg);
    apply_config_update(cfg);
}

void set_sta_event_callback(StaEventCb cb) { s_sta_cb = cb; }

void print_status() {
    char ip[16];
    get_sta_ip(ip);
    const char* ov = (s_ap_override == ApOverride::FORCE_ON) ? "FORCE_ON" :
                     (s_ap_override == ApOverride::FORCE_OFF) ? "FORCE_OFF" : "AUTO";
    printf("Network Status:\r\n");
    printf("  Link Mode   : %s\r\n", link_mode_str());
    printf("  Wi-Fi STA   : enabled=%s ssid='%s' connected=%s ip=%s rssi=%d dBm\r\n",
           s_cfg.wifi_enabled ? "YES" : "NO",
           s_cfg.sta_ssid,
           s_sta_connected ? "YES" : "NO",
           ip,
           static_cast<int>(sta_rssi()));
    printf("  IP Mode     : %s (static=%s gw=%s mask=%s dns=%s)\r\n",
           s_cfg.use_static_ip ? "STATIC" : "DHCP",
           s_cfg.static_ip, s_cfg.static_gw, s_cfg.static_mask, s_cfg.static_dns);
    printf("  SoftAP      : active=%s override=%s always_on=%s ssid='%s' ip=%s clients=%u\r\n",
           s_ap_active ? "YES" : "NO", ov,
           s_cfg.ap_always_on ? "YES" : "NO",
           s_cfg.ap_ssid, DEFAULT_AP_IP, s_ap_clients);
    char ble_name[BLE_NAME_MAX_BYTES + 1];
    KeyStore::get_ble_name(ble_name);
    printf("  BLE Name    : '%s'\r\n", ble_name);
    printf("  Failover    : ap_delay=%lus sta_retry=%lus ap_idle_off=%lus mDNS=%s.local\r\n",
           static_cast<unsigned long>(s_cfg.ap_offline_delay_sec),
           static_cast<unsigned long>(s_cfg.sta_retry_sec),
           static_cast<unsigned long>(s_cfg.ap_idle_off_sec),
           s_cfg.mdns_host);
}

}  // namespace NetManager
