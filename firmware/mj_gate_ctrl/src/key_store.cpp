#include "key_store.h"
#include "esp_mac.h"
#include "esp_log.h"
#include "nvs.h"
#include "nvs_flash.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include <cstdio>
#include <cstring>

namespace KeyStore {

namespace {

constexpr const char* TAG = "keystore";
constexpr const char* NVS_NS = "mjgate";
constexpr uint32_t CFG_MAGIC = 0x4D4A4731u;  // "MJG1"
constexpr uint16_t CFG_VER = 1;

SemaphoreHandle_t s_mutex = nullptr;
uint8_t s_mac[6] = {0};
char s_device_id[13] = {0};
char s_suffix[5] = {0};

KeySlot s_slots[MAX_KEY_SLOTS];
RelayAllConfig s_rcfg;
NetConfig s_ncfg;
MqttConfig s_mcfg;
PeriphConfig s_pcfg;
char s_ble_name[BLE_NAME_MAX_BYTES + 1] = {0};

bool is_valid_ble_name_str(const char* name) {
    if (!name) return false;
    size_t len = strlen(name);
    if (len > BLE_NAME_MAX_BYTES) return false;
    for (size_t i = 0; i < len; ++i) {
        auto c = static_cast<unsigned char>(name[i]);
        if (c < 0x20 || c == 0x7F) return false;
    }
    return true;
}

void set_default_ble_name() {
    snprintf(s_ble_name, sizeof(s_ble_name), "%s%s", DEFAULT_BLE_NAME_PREFIX, s_suffix);
}

void set_default_relay_cfg(RelayAllConfig& cfg) {
    memset(&cfg, 0, sizeof(cfg));
    cfg.magic = CFG_MAGIC;
    cfg.version = CFG_VER;
    for (int i = 0; i < 2; ++i) {
        cfg.ch[i].mode = static_cast<uint8_t>(RelayMode::INCHING);
        cfg.ch[i].power_on_policy = static_cast<uint8_t>(PowerOnPolicy::FORCE_OFF);
        cfg.ch[i].last_latch_state = 0;
        cfg.ch[i].inching_ms = DEFAULT_INCHING_MS;
        cfg.ch[i].cooldown_ms = DEFAULT_COOLDOWN_MS;
        cfg.ch[i].max_on_sec = DEFAULT_MAX_ON_SEC;
        cfg.ch[i].interlock_dead_ms = DEFAULT_INTERLOCK_DEAD_MS;
        cfg.ch[i].countdown_sec = 10;
        snprintf(cfg.ch[i].label, sizeof(cfg.ch[i].label), "CH%d", i + 1);
    }
    cfg.linkage.enabled = 0;
    cfg.linkage.trigger_ch = 1;
    cfg.linkage.target_ch = 2;
    cfg.linkage.delay_ms = 1000;
    cfg.linkage.target_off_sec = 0;
}

void set_default_net_cfg(NetConfig& cfg) {
    memset(&cfg, 0, sizeof(cfg));
    cfg.magic = CFG_MAGIC;
    cfg.version = CFG_VER;
    cfg.wifi_enabled = 1;
    cfg.use_static_ip = 0;
    cfg.ap_always_on = 0;
    strncpy(cfg.static_mask, "255.255.255.0", sizeof(cfg.static_mask) - 1);
    snprintf(cfg.ap_ssid, sizeof(cfg.ap_ssid), "%s%s", DEFAULT_AP_SSID_PREFIX, s_suffix);
    strncpy(cfg.ap_pass, DEFAULT_AP_PASS, sizeof(cfg.ap_pass) - 1);
    cfg.ap_offline_delay_sec = DEFAULT_STA_OFFLINE_AP_ON_SEC;
    cfg.sta_retry_sec = DEFAULT_STA_RETRY_INTERVAL_SEC;
    cfg.ap_idle_off_sec = DEFAULT_AP_IDLE_OFF_SEC;
    strncpy(cfg.mdns_host, DEFAULT_MDNS_HOST, sizeof(cfg.mdns_host) - 1);
}

void set_default_mqtt_cfg(MqttConfig& cfg) {
    memset(&cfg, 0, sizeof(cfg));
    cfg.magic = CFG_MAGIC;
    cfg.version = CFG_VER;
    cfg.enabled = 0;
    cfg.port = 1883;
    snprintf(cfg.topic_prefix, sizeof(cfg.topic_prefix), "mjgate/%s", s_suffix);
}

void set_default_periph_cfg(PeriphConfig& cfg) {
    memset(&cfg, 0, sizeof(cfg));
    cfg.magic = CFG_MAGIC;
    cfg.version = CFG_VER;
    cfg.button_lock = 0;
    cfg.ttl_locked = 0;
    cfg.rf433_enabled = 0;
    strncpy(cfg.setup_pin, DEFAULT_SETUP_PIN, sizeof(cfg.setup_pin) - 1);
}

bool nvs_save_blob(const char* key, const void* data, size_t len) {
    nvs_handle_t h = 0;
    esp_err_t err = nvs_open(NVS_NS, NVS_READWRITE, &h);
    if (err != ESP_OK) return false;
    err = nvs_set_blob(h, key, data, len);
    if (err == ESP_OK) err = nvs_commit(h);
    nvs_close(h);
    return (err == ESP_OK);
}

bool nvs_load_blob(const char* key, void* data, size_t expected_len) {
    nvs_handle_t h = 0;
    if (nvs_open(NVS_NS, NVS_READONLY, &h) != ESP_OK) return false;
    size_t sz = expected_len;
    esp_err_t err = nvs_get_blob(h, key, data, &sz);
    nvs_close(h);
    return (err == ESP_OK && sz == expected_len);
}

}  // namespace

bool init() {
    if (!s_mutex) {
        s_mutex = xSemaphoreCreateMutex();
    }

    if (esp_read_mac(s_mac, ESP_MAC_WIFI_STA) != ESP_OK) {
        ESP_LOGE(TAG, "esp_read_mac failed");
    }
    snprintf(s_device_id, sizeof(s_device_id), "%02X%02X%02X%02X%02X%02X",
             s_mac[0], s_mac[1], s_mac[2], s_mac[3], s_mac[4], s_mac[5]);
    snprintf(s_suffix, sizeof(s_suffix), "%02X%02X", s_mac[4], s_mac[5]);

    memset(s_slots, 0, sizeof(s_slots));
    set_default_relay_cfg(s_rcfg);
    set_default_net_cfg(s_ncfg);
    set_default_mqtt_cfg(s_mcfg);
    set_default_periph_cfg(s_pcfg);

    if (!nvs_load_blob("slots", s_slots, sizeof(s_slots))) {
        memset(s_slots, 0, sizeof(s_slots));
    }

    RelayAllConfig rtmp;
    if (nvs_load_blob("rcfg", &rtmp, sizeof(rtmp)) && rtmp.magic == CFG_MAGIC && rtmp.version == CFG_VER) {
        s_rcfg = rtmp;
    }

    NetConfig ntmp;
    if (nvs_load_blob("ncfg", &ntmp, sizeof(ntmp)) && ntmp.magic == CFG_MAGIC && ntmp.version == CFG_VER) {
        s_ncfg = ntmp;
    }

    MqttConfig mtmp;
    if (nvs_load_blob("mcfg", &mtmp, sizeof(mtmp)) && mtmp.magic == CFG_MAGIC && mtmp.version == CFG_VER) {
        s_mcfg = mtmp;
    }

    PeriphConfig ptmp;
    if (nvs_load_blob("pcfg", &ptmp, sizeof(ptmp)) && ptmp.magic == CFG_MAGIC && ptmp.version == CFG_VER) {
        s_pcfg = ptmp;
    }

    set_default_ble_name();
    nvs_handle_t h = 0;
    if (nvs_open(NVS_NS, NVS_READONLY, &h) == ESP_OK) {
        char btmp[BLE_NAME_MAX_BYTES + 1] = {0};
        size_t bsz = sizeof(btmp);
        if (nvs_get_str(h, "bname", btmp, &bsz) == ESP_OK && btmp[0] != '\0' && is_valid_ble_name_str(btmp)) {
            strncpy(s_ble_name, btmp, BLE_NAME_MAX_BYTES);
            s_ble_name[BLE_NAME_MAX_BYTES] = '\0';
        }
        nvs_close(h);
    }
    return true;
}

void get_device_mac(uint8_t mac_out[6]) { memcpy(mac_out, s_mac, 6); }
void get_device_id(char out[13]) { strncpy(out, s_device_id, 13); out[12] = '\0'; }
void get_device_suffix(char out[5]) { strncpy(out, s_suffix, 5); out[4] = '\0'; }

bool is_slot_used(uint8_t slot_id) {
    if (slot_id >= MAX_KEY_SLOTS || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    bool used = (s_slots[slot_id].used != 0);
    xSemaphoreGive(s_mutex);
    return used;
}

bool is_slot0_bound() { return is_slot_used(0); }

bool get_slot(uint8_t slot_id, KeySlot* out) {
    if (slot_id >= MAX_KEY_SLOTS || !out || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    *out = s_slots[slot_id];
    xSemaphoreGive(s_mutex);
    return (out->used != 0);
}

bool set_slot(uint8_t slot_id, const KeySlot& slot) {
    if (slot_id >= MAX_KEY_SLOTS || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_slots[slot_id] = slot;
    bool ok = nvs_save_blob("slots", s_slots, sizeof(s_slots));
    xSemaphoreGive(s_mutex);
    return ok;
}

bool update_slot_counter(uint8_t slot_id, uint32_t new_counter) {
    if (slot_id >= MAX_KEY_SLOTS || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    bool ok = false;
    if (s_slots[slot_id].used) {
        s_slots[slot_id].last_counter = new_counter;
        s_slots[slot_id].use_count++;
        ok = nvs_save_blob("slots", s_slots, sizeof(s_slots));
    }
    xSemaphoreGive(s_mutex);
    return ok;
}

bool delete_slot(uint8_t slot_id) {
    if (slot_id >= MAX_KEY_SLOTS || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    memset(&s_slots[slot_id], 0, sizeof(KeySlot));
    bool ok = nvs_save_blob("slots", s_slots, sizeof(s_slots));
    xSemaphoreGive(s_mutex);
    return ok;
}

bool rename_slot(uint8_t slot_id, const char* name) {
    if (slot_id >= MAX_KEY_SLOTS || !name || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    bool ok = false;
    if (s_slots[slot_id].used) {
        memset(s_slots[slot_id].name, 0, sizeof(s_slots[slot_id].name));
        strncpy(s_slots[slot_id].name, name, sizeof(s_slots[slot_id].name) - 1);
        ok = nvs_save_blob("slots", s_slots, sizeof(s_slots));
    }
    xSemaphoreGive(s_mutex);
    return ok;
}

int find_free_slot(uint8_t start_slot) {
    if (!s_mutex) return -1;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    int found = -1;
    for (uint8_t i = start_slot; i < MAX_KEY_SLOTS; ++i) {
        if (!s_slots[i].used) { found = i; break; }
    }
    xSemaphoreGive(s_mutex);
    return found;
}

uint8_t used_slot_count() {
    if (!s_mutex) return 0;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    uint8_t c = 0;
    for (uint8_t i = 0; i < MAX_KEY_SLOTS; ++i) {
        if (s_slots[i].used) c++;
    }
    xSemaphoreGive(s_mutex);
    return c;
}

bool wipe_all_keys() {
    if (!s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    memset(s_slots, 0, sizeof(s_slots));
    bool ok = nvs_save_blob("slots", s_slots, sizeof(s_slots));
    xSemaphoreGive(s_mutex);
    return ok;
}

RelayAllConfig get_relay_config() {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    RelayAllConfig c = s_rcfg;
    xSemaphoreGive(s_mutex);
    return c;
}

bool save_relay_config(const RelayAllConfig& cfg) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_rcfg = cfg;
    s_rcfg.magic = CFG_MAGIC;
    s_rcfg.version = CFG_VER;
    bool ok = nvs_save_blob("rcfg", &s_rcfg, sizeof(s_rcfg));
    xSemaphoreGive(s_mutex);
    return ok;
}

NetConfig get_net_config() {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    NetConfig c = s_ncfg;
    xSemaphoreGive(s_mutex);
    return c;
}

bool save_net_config(const NetConfig& cfg) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_ncfg = cfg;
    s_ncfg.magic = CFG_MAGIC;
    s_ncfg.version = CFG_VER;
    bool ok = nvs_save_blob("ncfg", &s_ncfg, sizeof(s_ncfg));
    xSemaphoreGive(s_mutex);
    return ok;
}

void get_ble_name(char out[BLE_NAME_MAX_BYTES + 1]) {
    if (!out) return;
    if (!s_mutex) {
        strncpy(out, s_ble_name, BLE_NAME_MAX_BYTES);
        out[BLE_NAME_MAX_BYTES] = '\0';
        return;
    }
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    strncpy(out, s_ble_name, BLE_NAME_MAX_BYTES);
    out[BLE_NAME_MAX_BYTES] = '\0';
    xSemaphoreGive(s_mutex);
}

bool save_ble_name(const char* name) {
    if (!is_valid_ble_name_str(name) || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    nvs_handle_t h = 0;
    esp_err_t err = nvs_open(NVS_NS, NVS_READWRITE, &h);
    bool ok = false;
    if (err == ESP_OK) {
        if (name[0] == '\0') {
            err = nvs_erase_key(h, "bname");
            if (err == ESP_OK || err == ESP_ERR_NVS_NOT_FOUND) {
                err = nvs_commit(h);
                if (err == ESP_OK) {
                    set_default_ble_name();
                    ok = true;
                }
            }
        } else {
            err = nvs_set_str(h, "bname", name);
            if (err == ESP_OK) err = nvs_commit(h);
            if (err == ESP_OK) {
                memset(s_ble_name, 0, sizeof(s_ble_name));
                strncpy(s_ble_name, name, BLE_NAME_MAX_BYTES);
                ok = true;
            }
        }
        nvs_close(h);
    }
    xSemaphoreGive(s_mutex);
    return ok;
}

MqttConfig get_mqtt_config() {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    MqttConfig c = s_mcfg;
    xSemaphoreGive(s_mutex);
    return c;
}

bool save_mqtt_config(const MqttConfig& cfg) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_mcfg = cfg;
    s_mcfg.magic = CFG_MAGIC;
    s_mcfg.version = CFG_VER;
    bool ok = nvs_save_blob("mcfg", &s_mcfg, sizeof(s_mcfg));
    xSemaphoreGive(s_mutex);
    return ok;
}

PeriphConfig get_periph_config() {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    PeriphConfig c = s_pcfg;
    xSemaphoreGive(s_mutex);
    return c;
}

bool save_periph_config(const PeriphConfig& cfg) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_pcfg = cfg;
    s_pcfg.magic = CFG_MAGIC;
    s_pcfg.version = CFG_VER;
    bool ok = nvs_save_blob("pcfg", &s_pcfg, sizeof(s_pcfg));
    xSemaphoreGive(s_mutex);
    return ok;
}

bool factory_reset() {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    memset(s_slots, 0, sizeof(s_slots));
    set_default_relay_cfg(s_rcfg);
    set_default_net_cfg(s_ncfg);
    set_default_mqtt_cfg(s_mcfg);
    set_default_periph_cfg(s_pcfg);
    set_default_ble_name();
    nvs_handle_t h = 0;
    bool ok = false;
    if (nvs_open(NVS_NS, NVS_READWRITE, &h) == ESP_OK) {
        nvs_erase_all(h);
        ok = (nvs_commit(h) == ESP_OK);
        nvs_close(h);
    }
    xSemaphoreGive(s_mutex);
    return ok;
}

}  // namespace KeyStore
