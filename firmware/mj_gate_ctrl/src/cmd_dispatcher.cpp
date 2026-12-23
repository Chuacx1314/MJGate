#include "cmd_dispatcher.h"
#include "audit_log.h"
#include "ble_service.h"
#include "config_defaults.h"
#include "key_store.h"
#include "mqtt_ha.h"
#include "net_manager.h"
#include "ota_manager.h"
#include "peripherals.h"
#include "relay_engine.h"
#include "cJSON.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace CmdDispatcher {

namespace {

int64_t s_pair_until_us = 0;

int64_t now_us() { return esp_timer_get_time(); }

void pair_timer_task(void*) {
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(500));
        if (s_pair_until_us > 0 && now_us() >= s_pair_until_us) {
            s_pair_until_us = 0;
            NetManager::set_pairing_ap_hold(false);
            AuditLog::add(SourceType::SYS, 0, 0xFF, "pair", "PAIR_EXPIRED");
        }
    }
}

void add_err(cJSON* r, const char* code, const char* msg) {
    cJSON_AddBoolToObject(r, "ok", false);
    cJSON_AddStringToObject(r, "err", code);
    if (msg) cJSON_AddStringToObject(r, "msg", msg);
}

void append_status_json(cJSON* r) {
    char ip[16], ap_ip[16];
    NetManager::get_sta_ip(ip);
    NetManager::get_ap_ip(ap_ip);
    cJSON_AddStringToObject(r, "fw", MJGATE_FW_VERSION);
    cJSON_AddNumberToObject(r, "proto", MJGATE_PROTO_VERSION);
    cJSON_AddNumberToObject(r, "uptime_s", static_cast<double>(now_us() / 1000000LL));
    cJSON_AddBoolToObject(r, "ch1", RelayEngine::is_on(1));
    cJSON_AddBoolToObject(r, "ch2", RelayEngine::is_on(2));
    cJSON_AddNumberToObject(r, "ch1_rem_ms", RelayEngine::remaining_ms(1));
    cJSON_AddNumberToObject(r, "ch2_rem_ms", RelayEngine::remaining_ms(2));
    cJSON_AddStringToObject(r, "link", NetManager::link_mode_str());
    cJSON_AddBoolToObject(r, "sta_ok", NetManager::is_sta_connected());
    cJSON_AddStringToObject(r, "sta_ip", ip);
    cJSON_AddNumberToObject(r, "rssi", NetManager::sta_rssi());
    cJSON_AddBoolToObject(r, "ap_on", NetManager::is_ap_active());
    cJSON_AddStringToObject(r, "ap_ip", ap_ip);
    cJSON_AddBoolToObject(r, "pair_open", is_pair_open());
    cJSON_AddBoolToObject(r, "mqtt_ok", MqttHa::is_connected());
    cJSON_AddStringToObject(r, "ota_part", OtaManager::running_partition_label());
    cJSON_AddBoolToObject(r, "ota_pending", OtaManager::is_pending_verify());
}

void append_relay_config_json(cJSON* r) {
    RelayAllConfig cfg = KeyStore::get_relay_config();
    cJSON* arr = cJSON_CreateArray();
    for (int i = 0; i < 2; ++i) {
        cJSON* o = cJSON_CreateObject();
        cJSON_AddNumberToObject(o, "ch", i + 1);
        cJSON_AddStringToObject(o, "label", cfg.ch[i].label);
        cJSON_AddStringToObject(o, "mode", relay_mode_to_str(static_cast<RelayMode>(cfg.ch[i].mode)));
        cJSON_AddNumberToObject(o, "inching_ms", cfg.ch[i].inching_ms);
        cJSON_AddNumberToObject(o, "cooldown_ms", cfg.ch[i].cooldown_ms);
        cJSON_AddNumberToObject(o, "max_on_sec", cfg.ch[i].max_on_sec);
        cJSON_AddNumberToObject(o, "interlock_dead_ms", cfg.ch[i].interlock_dead_ms);
        cJSON_AddNumberToObject(o, "countdown_sec", cfg.ch[i].countdown_sec);
        cJSON_AddStringToObject(o, "power_policy",
                                power_policy_to_str(static_cast<PowerOnPolicy>(cfg.ch[i].power_on_policy)));
        cJSON_AddItemToArray(arr, o);
    }
    cJSON_AddItemToObject(r, "channels", arr);
    cJSON* lk = cJSON_CreateObject();
    cJSON_AddBoolToObject(lk, "enabled", cfg.linkage.enabled != 0);
    cJSON_AddNumberToObject(lk, "trigger_ch", cfg.linkage.trigger_ch);
    cJSON_AddNumberToObject(lk, "target_ch", cfg.linkage.target_ch);
    cJSON_AddNumberToObject(lk, "delay_ms", cfg.linkage.delay_ms);
    cJSON_AddNumberToObject(lk, "target_off_sec", cfg.linkage.target_off_sec);
    cJSON_AddItemToObject(r, "linkage", lk);
}

void dispatch_auth_failure(SourceType src, uint8_t slot_id, const char* reason) {
    uint32_t lock_sec = CryptoAuth::record_auth_failure();
    char det[32];
    snprintf(det, sizeof(det), "%s(f=%lu)", reason, static_cast<unsigned long>(CryptoAuth::fail_count()));
    AuditLog::add(src, 0, slot_id, "unauth", "AUTH_FAIL", det);
    if (lock_sec > 0) {
        char alert[96];
        snprintf(alert, sizeof(alert), "SECURITY_LOCKOUT %lus src=%s reason=%s",
                 static_cast<unsigned long>(lock_sec), source_to_str(src), reason);
        MqttHa::publish_alert(alert);
        AuditLog::add(SourceType::SYS, 0, slot_id, "security", "LOCKOUT", alert);
    }
}

bool handle_pair_bind(const uint8_t* frame, size_t frame_len, SourceType src,
                      uint8_t* resp_out, size_t resp_cap, size_t* resp_len_out) {
    if (CryptoAuth::is_locked_out()) {
        AuditLog::add(src, 0, 0, "pair", "LOCKED_OUT");
        return false;
    }
    if (src == SourceType::REMOTE) {
        AuditLog::add(src, 0, 0, "pair", "PAIR_REM_DENY");
        return false;
    }
    if (!is_pair_open() || KeyStore::is_slot0_bound()) {
        AuditLog::add(src, 0, 0, "pair", "PAIR_REJECTED");
        return false;
    }

    CryptoAuth::EnvelopeHeader hdr;
    if (!CryptoAuth::parse_header(frame, frame_len, &hdr) || hdr.slot_id != 0) {
        dispatch_auth_failure(src, 0, "bad_pair_hdr");
        return false;
    }
    if (!CryptoAuth::consume_challenge(hdr.nonce)) {
        dispatch_auth_failure(src, 0, "bad_pair_nonce");
        return false;
    }

    PeriphConfig pcfg = KeyStore::get_periph_config();
    uint8_t pair_key[16];
    CryptoAuth::derive_pair_key(pcfg.setup_pin, hdr.nonce, pair_key);

    uint8_t pt[256];
    size_t pt_len = 0;
    bool dec_ok = CryptoAuth::open_frame(pair_key, frame, frame_len, &hdr, pt, sizeof(pt), &pt_len);
    if (!dec_ok) {
        memset(pair_key, 0, sizeof(pair_key));
        dispatch_auth_failure(src, 0, "bad_pair_pin");
        return false;
    }

    cJSON* req = cJSON_Parse(reinterpret_cast<const char*>(pt));
    cJSON* resp = cJSON_CreateObject();
    if (!req || !resp) {
        cJSON_Delete(req);
        cJSON_Delete(resp);
        memset(pair_key, 0, sizeof(pair_key));
        return false;
    }

    const cJSON* jcmd = cJSON_GetObjectItemCaseSensitive(req, "cmd");
    if (!cJSON_IsString(jcmd) || strcmp(jcmd->valuestring, "pair_bind") != 0) {
        add_err(resp, ERR_BAD_PARAM, "expected pair_bind");
    } else {
        const cJSON* jargs = cJSON_GetObjectItemCaseSensitive(req, "args");
        const cJSON* jname = jargs ? cJSON_GetObjectItemCaseSensitive(jargs, "name") : nullptr;
        const char* name = (cJSON_IsString(jname) && jname->valuestring[0]) ? jname->valuestring : "Owner";

        KeySlot slot0 = {};
        slot0.used = 1;
        slot0.role = static_cast<uint8_t>(KeyRole::ADMIN);
        esp_fill_random(slot0.key, 16);
        slot0.last_counter = hdr.counter > 0 ? hdr.counter : 1;
        slot0.use_count = 1;
        strncpy(slot0.name, name, sizeof(slot0.name) - 1);

        if (KeyStore::set_slot(0, slot0)) {
            CryptoAuth::record_auth_success();
            close_pair_window();
            char key_b64[32] = {0};
            char dev_id[13] = {0};
            CryptoAuth::base64_encode(slot0.key, 16, key_b64, sizeof(key_b64));
            KeyStore::get_device_id(dev_id);
            NetConfig ncfg = KeyStore::get_net_config();

            cJSON_AddBoolToObject(resp, "ok", true);
            cJSON_AddNumberToObject(resp, "slot_id", 0);
            cJSON_AddStringToObject(resp, "role", "ADMIN");
            cJSON_AddStringToObject(resp, "name", slot0.name);
            cJSON_AddStringToObject(resp, "key_b64", key_b64);
            cJSON_AddStringToObject(resp, "device_id", dev_id);
            cJSON_AddStringToObject(resp, "ap_ssid", ncfg.ap_ssid);
            cJSON_AddStringToObject(resp, "ap_pass", ncfg.ap_pass);
            char ble_name[BLE_NAME_MAX_BYTES + 1];
            KeyStore::get_ble_name(ble_name);
            cJSON_AddStringToObject(resp, "ble_name", ble_name);
            cJSON_AddNumberToObject(resp, "next_counter", slot0.last_counter + 1);
            AuditLog::add(src, 0, 0, slot0.name, "PAIR_BOUND");
        } else {
            add_err(resp, ERR_INTERNAL, "nvs write failed");
        }
    }

    char* resp_str = cJSON_PrintUnformatted(resp);
    bool sealed = false;
    if (resp_str) {
        sealed = seal_error_or_json(pair_key, DIR_PAIR_RESP, 0, hdr.counter, hdr.nonce,
                                    resp_str, resp_out, resp_cap, resp_len_out);
        cJSON_free(resp_str);
    }
    memset(pair_key, 0, sizeof(pair_key));
    cJSON_Delete(req);
    cJSON_Delete(resp);
    return sealed;
}

void execute_json_command(const char* cmd, const cJSON* args, const KeySlot& slot,
                          uint8_t slot_id, SourceType src, size_t resp_cap, cJSON* resp) {
    bool is_admin = (static_cast<KeyRole>(slot.role) == KeyRole::ADMIN);
    const char* err = nullptr;

    // --- USER commands ---
    if (strcmp(cmd, "ping") == 0) {
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddNumberToObject(resp, "uptime_s", static_cast<double>(now_us() / 1000000LL));
        return;
    }
    if (strcmp(cmd, "status") == 0) {
        cJSON_AddBoolToObject(resp, "ok", true);
        append_status_json(resp);
        return;
    }
    if (strcmp(cmd, "relay_trigger") == 0) {
        const cJSON* jch = args ? cJSON_GetObjectItemCaseSensitive(args, "ch") : nullptr;
        uint8_t ch = cJSON_IsNumber(jch) ? static_cast<uint8_t>(jch->valueint) : 0;
        if (RelayEngine::trigger(ch, src, slot_id, slot.name, &err)) {
            cJSON_AddBoolToObject(resp, "ok", true);
            cJSON_AddNumberToObject(resp, "ch", ch);
            cJSON_AddBoolToObject(resp, "on", RelayEngine::is_on(ch));
        } else {
            add_err(resp, err ? err : ERR_BAD_PARAM, "trigger rejected");
        }
        return;
    }
    if (strcmp(cmd, "relay_set") == 0) {
        const cJSON* jch = args ? cJSON_GetObjectItemCaseSensitive(args, "ch") : nullptr;
        const cJSON* jon = args ? cJSON_GetObjectItemCaseSensitive(args, "on") : nullptr;
        if (!cJSON_IsNumber(jch) || !cJSON_IsBool(jon)) { add_err(resp, ERR_BAD_PARAM, "ch/on required"); return; }
        uint8_t ch = static_cast<uint8_t>(jch->valueint);
        if (RelayEngine::set_state(ch, cJSON_IsTrue(jon), src, slot_id, slot.name, &err)) {
            cJSON_AddBoolToObject(resp, "ok", true);
            cJSON_AddNumberToObject(resp, "ch", ch);
            cJSON_AddBoolToObject(resp, "on", RelayEngine::is_on(ch));
        } else {
            add_err(resp, err ? err : ERR_BAD_PARAM, "set rejected");
        }
        return;
    }
    if (strcmp(cmd, "relay_hold_start") == 0) {
        const cJSON* jch = args ? cJSON_GetObjectItemCaseSensitive(args, "ch") : nullptr;
        uint8_t ch = cJSON_IsNumber(jch) ? static_cast<uint8_t>(jch->valueint) : 0;
        if (RelayEngine::hold_start(ch, src, slot_id, slot.name, &err)) {
            cJSON_AddBoolToObject(resp, "ok", true);
            cJSON_AddNumberToObject(resp, "ch", ch);
        } else {
            add_err(resp, err ? err : ERR_BAD_PARAM, "hold_start failed");
        }
        return;
    }
    if (strcmp(cmd, "relay_hold_ping") == 0) {
        const cJSON* jch = args ? cJSON_GetObjectItemCaseSensitive(args, "ch") : nullptr;
        uint8_t ch = cJSON_IsNumber(jch) ? static_cast<uint8_t>(jch->valueint) : 0;
        if (RelayEngine::hold_ping(ch, slot_id, &err)) {
            cJSON_AddBoolToObject(resp, "ok", true);
        } else {
            add_err(resp, err ? err : ERR_BUSY, "not holding");
        }
        return;
    }
    if (strcmp(cmd, "relay_hold_stop") == 0) {
        const cJSON* jch = args ? cJSON_GetObjectItemCaseSensitive(args, "ch") : nullptr;
        uint8_t ch = cJSON_IsNumber(jch) ? static_cast<uint8_t>(jch->valueint) : 0;
        RelayEngine::hold_stop(ch, src, slot_id, slot.name);
        cJSON_AddBoolToObject(resp, "ok", true);
        return;
    }
    if (strcmp(cmd, "relay_countdown") == 0) {
        const cJSON* jch = args ? cJSON_GetObjectItemCaseSensitive(args, "ch") : nullptr;
        const cJSON* jsec = args ? cJSON_GetObjectItemCaseSensitive(args, "sec") : nullptr;
        if (!cJSON_IsNumber(jch) || !cJSON_IsNumber(jsec)) { add_err(resp, ERR_BAD_PARAM, "ch/sec required"); return; }
        if (RelayEngine::start_countdown(static_cast<uint8_t>(jch->valueint),
                                         static_cast<uint32_t>(jsec->valueint),
                                         src, slot_id, slot.name, &err)) {
            cJSON_AddBoolToObject(resp, "ok", true);
        } else {
            add_err(resp, err ? err : ERR_BAD_PARAM, "countdown failed");
        }
        return;
    }

    // --- ADMIN RBAC gate ---
    if (!is_admin) {
        AuditLog::add(src, 0, slot_id, slot.name, "RBAC_DENY", cmd);
        add_err(resp, ERR_FORBIDDEN, "admin role required");
        return;
    }

    if (strcmp(cmd, "relay_config_get") == 0) {
        cJSON_AddBoolToObject(resp, "ok", true);
        append_relay_config_json(resp);
        return;
    }
    if (strcmp(cmd, "relay_config_set") == 0) {
        RelayAllConfig cfg = KeyStore::get_relay_config();
        const cJSON* jch = args ? cJSON_GetObjectItemCaseSensitive(args, "ch") : nullptr;
        if (cJSON_IsNumber(jch) && jch->valueint >= 1 && jch->valueint <= 2) {
            auto& c = cfg.ch[jch->valueint - 1];
            const cJSON* v;
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "mode")) && cJSON_IsString(v)) {
                RelayMode m;
                if (parse_relay_mode(v->valuestring, &m)) c.mode = static_cast<uint8_t>(m);
            }
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "inching_ms")) && cJSON_IsNumber(v)) {
                if (v->valueint >= 100 && v->valueint <= 60000) c.inching_ms = static_cast<uint32_t>(v->valueint);
            }
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "cooldown_ms")) && cJSON_IsNumber(v)) {
                if (v->valueint >= 0 && v->valueint <= 10000) c.cooldown_ms = static_cast<uint32_t>(v->valueint);
            }
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "max_on_sec")) && cJSON_IsNumber(v)) {
                if (v->valueint >= 0) c.max_on_sec = static_cast<uint32_t>(v->valueint);
            }
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "interlock_dead_ms")) && cJSON_IsNumber(v)) {
                if (v->valueint >= 50 && v->valueint <= 5000) c.interlock_dead_ms = static_cast<uint32_t>(v->valueint);
            }
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "countdown_sec")) && cJSON_IsNumber(v)) {
                if (v->valueint >= 1 && v->valueint <= 86400) c.countdown_sec = static_cast<uint32_t>(v->valueint);
            }
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "label")) && cJSON_IsString(v)) {
                memset(c.label, 0, sizeof(c.label));
                strncpy(c.label, v->valuestring, sizeof(c.label) - 1);
            }
            if ((v = cJSON_GetObjectItemCaseSensitive(args, "power_policy")) && cJSON_IsString(v)) {
                if (strcasecmp(v->valuestring, "RESTORE") == 0) c.power_on_policy = static_cast<uint8_t>(PowerOnPolicy::RESTORE);
                else if (strcasecmp(v->valuestring, "ON") == 0) c.power_on_policy = static_cast<uint8_t>(PowerOnPolicy::FORCE_ON);
                else c.power_on_policy = static_cast<uint8_t>(PowerOnPolicy::FORCE_OFF);
            }
        }
        const cJSON* jlk = args ? cJSON_GetObjectItemCaseSensitive(args, "linkage") : nullptr;
        if (cJSON_IsObject(jlk)) {
            const cJSON* v;
            if ((v = cJSON_GetObjectItemCaseSensitive(jlk, "enabled")) && cJSON_IsBool(v)) cfg.linkage.enabled = cJSON_IsTrue(v) ? 1 : 0;
            if ((v = cJSON_GetObjectItemCaseSensitive(jlk, "trigger_ch")) && cJSON_IsNumber(v)) cfg.linkage.trigger_ch = static_cast<uint8_t>(v->valueint);
            if ((v = cJSON_GetObjectItemCaseSensitive(jlk, "target_ch")) && cJSON_IsNumber(v)) cfg.linkage.target_ch = static_cast<uint8_t>(v->valueint);
            if ((v = cJSON_GetObjectItemCaseSensitive(jlk, "delay_ms")) && cJSON_IsNumber(v)) cfg.linkage.delay_ms = static_cast<uint32_t>(v->valueint);
            if ((v = cJSON_GetObjectItemCaseSensitive(jlk, "target_off_sec")) && cJSON_IsNumber(v)) cfg.linkage.target_off_sec = static_cast<uint32_t>(v->valueint);
        }
        KeyStore::save_relay_config(cfg);
        RelayEngine::apply_config_update(cfg);
        AuditLog::add(src, 0, slot_id, slot.name, "RELAY_CFG");
        cJSON_AddBoolToObject(resp, "ok", true);
        append_relay_config_json(resp);
        return;
    }
    if (strcmp(cmd, "net_get") == 0) {
        NetConfig cfg = KeyStore::get_net_config();
        char ip[16];
        NetManager::get_sta_ip(ip);
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddBoolToObject(resp, "wifi_enabled", cfg.wifi_enabled != 0);
        cJSON_AddStringToObject(resp, "sta_ssid", cfg.sta_ssid);
        cJSON_AddStringToObject(resp, "sta_ip", ip);
        cJSON_AddBoolToObject(resp, "use_static_ip", cfg.use_static_ip != 0);
        cJSON_AddStringToObject(resp, "static_ip", cfg.static_ip);
        cJSON_AddStringToObject(resp, "static_gw", cfg.static_gw);
        cJSON_AddStringToObject(resp, "static_mask", cfg.static_mask);
        cJSON_AddStringToObject(resp, "static_dns", cfg.static_dns);
        cJSON_AddStringToObject(resp, "ap_ssid", cfg.ap_ssid);
        cJSON_AddBoolToObject(resp, "ap_always_on", cfg.ap_always_on != 0);
        cJSON_AddNumberToObject(resp, "ap_offline_delay_sec", cfg.ap_offline_delay_sec);
        cJSON_AddStringToObject(resp, "mdns_host", cfg.mdns_host);
        char ble_name[BLE_NAME_MAX_BYTES + 1];
        KeyStore::get_ble_name(ble_name);
        cJSON_AddStringToObject(resp, "ble_name", ble_name);
        return;
    }
    if (strcmp(cmd, "net_set") == 0 && args) {
        NetConfig cfg = KeyStore::get_net_config();
        const cJSON* v;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "wifi_enabled")) && cJSON_IsBool(v)) cfg.wifi_enabled = cJSON_IsTrue(v) ? 1 : 0;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "sta_ssid")) && cJSON_IsString(v)) strncpy(cfg.sta_ssid, v->valuestring, 32);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "sta_pass")) && cJSON_IsString(v)) strncpy(cfg.sta_pass, v->valuestring, 64);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "ap_ssid")) && cJSON_IsString(v) && v->valuestring[0]) strncpy(cfg.ap_ssid, v->valuestring, 32);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "ap_pass")) && cJSON_IsString(v)) {
            if (strlen(v->valuestring) > 0 && strlen(v->valuestring) < 8) {
                add_err(resp, ERR_BAD_PARAM, "ap_pass min 8 chars");
                return;
            }
            strncpy(cfg.ap_pass, v->valuestring, 64);
        }
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "ap_always_on")) && cJSON_IsBool(v)) cfg.ap_always_on = cJSON_IsTrue(v) ? 1 : 0;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "ap_offline_delay_sec")) && cJSON_IsNumber(v) && v->valueint >= 5) {
            cfg.ap_offline_delay_sec = static_cast<uint32_t>(v->valueint);
        }
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "use_static_ip")) && cJSON_IsBool(v)) cfg.use_static_ip = cJSON_IsTrue(v) ? 1 : 0;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "static_ip")) && cJSON_IsString(v)) strncpy(cfg.static_ip, v->valuestring, 15);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "static_gw")) && cJSON_IsString(v)) strncpy(cfg.static_gw, v->valuestring, 15);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "static_mask")) && cJSON_IsString(v)) strncpy(cfg.static_mask, v->valuestring, 15);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "static_dns")) && cJSON_IsString(v)) strncpy(cfg.static_dns, v->valuestring, 15);
        // Validate optional ble_name BEFORE mutating NVS/Wi-Fi state
        const cJSON* jble = cJSON_GetObjectItemCaseSensitive(args, "ble_name");
        bool ble_name_present = (jble != nullptr);
        if (ble_name_present) {
            if (!cJSON_IsString(jble) || strlen(jble->valuestring) > BLE_NAME_MAX_BYTES) {
                add_err(resp, ERR_BAD_PARAM, "ble_name must be string <= 23 UTF-8 bytes");
                return;
            }
            for (const char* p = jble->valuestring; *p; ++p) {
                auto c = static_cast<unsigned char>(*p);
                if (c < 0x20 || c == 0x7F) {
                    add_err(resp, ERR_BAD_PARAM, "ble_name contains control chars");
                    return;
                }
            }
        }
        KeyStore::save_net_config(cfg);
        NetManager::apply_config_update(cfg);
        if (ble_name_present) {
            if (!KeyStore::save_ble_name(jble->valuestring)) {
                add_err(resp, ERR_INTERNAL, "ble_name save failed");
                return;
            }
            BleService::apply_name(jble->valuestring);
        }
        char cur_ble_name[BLE_NAME_MAX_BYTES + 1];
        KeyStore::get_ble_name(cur_ble_name);
        AuditLog::add(src, 0, slot_id, slot.name, "NET_CFG", ble_name_present ? cur_ble_name : nullptr);
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddStringToObject(resp, "ble_name", cur_ble_name);
        return;
    }
    if (strcmp(cmd, "mqtt_get") == 0) {
        MqttConfig cfg = KeyStore::get_mqtt_config();
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddBoolToObject(resp, "enabled", cfg.enabled != 0);
        cJSON_AddBoolToObject(resp, "connected", MqttHa::is_connected());
        cJSON_AddStringToObject(resp, "host", cfg.host);
        cJSON_AddNumberToObject(resp, "port", cfg.port);
        cJSON_AddStringToObject(resp, "user", cfg.user);
        cJSON_AddStringToObject(resp, "topic_prefix", cfg.topic_prefix);
        return;
    }
    if (strcmp(cmd, "mqtt_set") == 0 && args) {
        MqttConfig cfg = KeyStore::get_mqtt_config();
        const cJSON* v;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "enabled")) && cJSON_IsBool(v)) cfg.enabled = cJSON_IsTrue(v) ? 1 : 0;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "host")) && cJSON_IsString(v)) strncpy(cfg.host, v->valuestring, sizeof(cfg.host) - 1);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "port")) && cJSON_IsNumber(v)) cfg.port = static_cast<uint16_t>(v->valueint);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "user")) && cJSON_IsString(v)) strncpy(cfg.user, v->valuestring, sizeof(cfg.user) - 1);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "pass")) && cJSON_IsString(v)) strncpy(cfg.pass, v->valuestring, sizeof(cfg.pass) - 1);
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "topic_prefix")) && cJSON_IsString(v)) strncpy(cfg.topic_prefix, v->valuestring, sizeof(cfg.topic_prefix) - 1);
        KeyStore::save_mqtt_config(cfg);
        MqttHa::apply_config_update(cfg);
        AuditLog::add(src, 0, slot_id, slot.name, "MQTT_CFG");
        cJSON_AddBoolToObject(resp, "ok", true);
        return;
    }
    if (strcmp(cmd, "periph_get") == 0) {
        PeriphConfig cfg = KeyStore::get_periph_config();
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddBoolToObject(resp, "button_lock", cfg.button_lock != 0);
        cJSON_AddBoolToObject(resp, "ttl_locked", cfg.ttl_locked != 0);
        cJSON_AddBoolToObject(resp, "rf433_enabled", cfg.rf433_enabled != 0);
        return;
    }
    if (strcmp(cmd, "periph_set") == 0 && args) {
        PeriphConfig cfg = KeyStore::get_periph_config();
        const cJSON* v;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "button_lock")) && cJSON_IsBool(v)) cfg.button_lock = cJSON_IsTrue(v) ? 1 : 0;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "ttl_locked")) && cJSON_IsBool(v)) cfg.ttl_locked = cJSON_IsTrue(v) ? 1 : 0;
        if ((v = cJSON_GetObjectItemCaseSensitive(args, "setup_pin")) && cJSON_IsString(v) && strlen(v->valuestring) >= 6 && strlen(v->valuestring) <= 11) {
            strncpy(cfg.setup_pin, v->valuestring, sizeof(cfg.setup_pin) - 1);
        }
        KeyStore::save_periph_config(cfg);
        AuditLog::add(src, 0, slot_id, slot.name, "PERIPH_CFG");
        cJSON_AddBoolToObject(resp, "ok", true);
        return;
    }
    if (strcmp(cmd, "led_demo") == 0) {
        Peripherals::start_led_demo();
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddNumberToObject(resp, "demo_ms", Peripherals::LED_DEMO_DURATION_MS);
        return;
    }
    if (strcmp(cmd, "key_list") == 0) {
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON* arr = cJSON_CreateArray();
        for (uint8_t i = 0; i < MAX_KEY_SLOTS; ++i) {
            KeySlot s;
            if (!KeyStore::get_slot(i, &s)) continue;
            cJSON* o = cJSON_CreateObject();
            cJSON_AddNumberToObject(o, "slot_id", i);
            cJSON_AddStringToObject(o, "role", role_to_str(static_cast<KeyRole>(s.role)));
            cJSON_AddStringToObject(o, "name", s.name);
            cJSON_AddNumberToObject(o, "last_counter", s.last_counter);
            cJSON_AddNumberToObject(o, "use_count", s.use_count);
            cJSON_AddItemToArray(arr, o);
        }
        cJSON_AddItemToObject(resp, "keys", arr);
        return;
    }
    if (strcmp(cmd, "key_add") == 0) {
        int free_id = KeyStore::find_free_slot(1);
        if (free_id < 0) { add_err(resp, ERR_SLOT_FULL, "all 16 slots used"); return; }
        KeySlot ns = {};
        ns.used = 1;
        ns.role = static_cast<uint8_t>(KeyRole::USER);
        const cJSON* jrole = args ? cJSON_GetObjectItemCaseSensitive(args, "role") : nullptr;
        if (cJSON_IsString(jrole) && strcasecmp(jrole->valuestring, "ADMIN") == 0) {
            ns.role = static_cast<uint8_t>(KeyRole::ADMIN);
        }
        const cJSON* jname = args ? cJSON_GetObjectItemCaseSensitive(args, "name") : nullptr;
        snprintf(ns.name, sizeof(ns.name), "%s",
                 (cJSON_IsString(jname) && jname->valuestring[0]) ? jname->valuestring : "User");
        esp_fill_random(ns.key, 16);
        ns.last_counter = 0;
        if (!KeyStore::set_slot(static_cast<uint8_t>(free_id), ns)) {
            add_err(resp, ERR_INTERNAL, "nvs write failed");
            return;
        }
        char key_b64[32] = {0};
        CryptoAuth::base64_encode(ns.key, 16, key_b64, sizeof(key_b64));
        AuditLog::add(src, 0, static_cast<uint8_t>(free_id), slot.name, "KEY_ADD", ns.name);
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddNumberToObject(resp, "slot_id", free_id);
        cJSON_AddStringToObject(resp, "role", role_to_str(static_cast<KeyRole>(ns.role)));
        cJSON_AddStringToObject(resp, "name", ns.name);
        cJSON_AddStringToObject(resp, "key_b64", key_b64);
        return;
    }
    if (strcmp(cmd, "key_del") == 0) {
        const cJSON* jid = args ? cJSON_GetObjectItemCaseSensitive(args, "slot_id") : nullptr;
        if (!cJSON_IsNumber(jid) || jid->valueint < 0 || jid->valueint >= MAX_KEY_SLOTS) {
            add_err(resp, ERR_BAD_PARAM, "invalid slot_id");
            return;
        }
        uint8_t target = static_cast<uint8_t>(jid->valueint);
        KeyStore::delete_slot(target);
        AuditLog::add(src, 0, target, slot.name, "KEY_DEL");
        cJSON_AddBoolToObject(resp, "ok", true);
        return;
    }
    if (strcmp(cmd, "key_rename") == 0) {
        const cJSON* jid = args ? cJSON_GetObjectItemCaseSensitive(args, "slot_id") : nullptr;
        const cJSON* jname = args ? cJSON_GetObjectItemCaseSensitive(args, "name") : nullptr;
        if (!cJSON_IsNumber(jid) || !cJSON_IsString(jname)) {
            add_err(resp, ERR_BAD_PARAM, "slot_id/name required");
            return;
        }
        if (KeyStore::rename_slot(static_cast<uint8_t>(jid->valueint), jname->valuestring)) {
            cJSON_AddBoolToObject(resp, "ok", true);
        } else {
            add_err(resp, ERR_BAD_PARAM, "slot unused");
        }
        return;
    }
    if (strcmp(cmd, "logs_get") == 0) {
        size_t max_n = 20;
        uint32_t before_seq = 0;
        const cJSON* jlim = args ? cJSON_GetObjectItemCaseSensitive(args, "limit") : nullptr;
        if (cJSON_IsNumber(jlim) && jlim->valueint > 0 && jlim->valueint <= 64) {
            max_n = static_cast<size_t>(jlim->valueint);
        }
        const cJSON* jbef = args ? cJSON_GetObjectItemCaseSensitive(args, "before_seq") : nullptr;
        if (cJSON_IsNumber(jbef) && jbef->valuedouble > 0) {
            before_seq = static_cast<uint32_t>(jbef->valuedouble);
        }
        size_t budget = (resp_cap > 160) ? (resp_cap - 160) : 512;
        bool has_more = false;
        uint32_t next_before_seq = 0;
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON* arr = cJSON_CreateArray();
        AuditLog::append_json_paged(arr, max_n, before_seq, budget, &has_more, &next_before_seq);
        cJSON_AddItemToObject(resp, "logs", arr);
        cJSON_AddBoolToObject(resp, "has_more", has_more);
        if (has_more) {
            cJSON_AddNumberToObject(resp, "next_before_seq", next_before_seq);
        }
        return;
    }
    if (strcmp(cmd, "ota_status") == 0) {
        cJSON_AddBoolToObject(resp, "ok", true);
        cJSON_AddStringToObject(resp, "fw", MJGATE_FW_VERSION);
        cJSON_AddStringToObject(resp, "part", OtaManager::running_partition_label());
        cJSON_AddBoolToObject(resp, "pending_verify", OtaManager::is_pending_verify());
        cJSON_AddStringToObject(resp, "state", OtaManager::state_str());
        cJSON_AddNumberToObject(resp, "progress", OtaManager::progress_pct());
        cJSON_AddStringToObject(resp, "err", OtaManager::last_error());
        return;
    }
    if (strcmp(cmd, "ota_confirm") == 0) {
        cJSON_AddBoolToObject(resp, "ok", OtaManager::confirm_valid());
        return;
    }
    if (strcmp(cmd, "ota_url") == 0) {
        const cJSON* jurl = args ? cJSON_GetObjectItemCaseSensitive(args, "url") : nullptr;
        const cJSON* jsha = args ? cJSON_GetObjectItemCaseSensitive(args, "sha256") : nullptr;
        if (!cJSON_IsString(jurl) || !cJSON_IsString(jsha)) {
            add_err(resp, ERR_BAD_PARAM, "url/sha256 required");
            return;
        }
        if (OtaManager::start_url_ota(jurl->valuestring, jsha->valuestring, &err)) {
            AuditLog::add(src, 0, slot_id, slot.name, "OTA_URL_START");
            cJSON_AddBoolToObject(resp, "ok", true);
        } else {
            add_err(resp, err ? err : ERR_OTA_FAILED, "ota_url start failed");
        }
        return;
    }
    if (strcmp(cmd, "reboot") == 0) {
        AuditLog::add(src, 0, slot_id, slot.name, "REBOOT");
        cJSON_AddBoolToObject(resp, "ok", true);
        OtaManager::schedule_reboot(800);
        return;
    }
    if (strcmp(cmd, "factory_reset") == 0) {
        AuditLog::add(src, 0, slot_id, slot.name, "FACTORY_RESET");
        KeyStore::factory_reset();
        cJSON_AddBoolToObject(resp, "ok", true);
        OtaManager::schedule_reboot(800);
        return;
    }

    add_err(resp, ERR_BAD_PARAM, "unknown cmd");
}

}  // namespace

void init() {
    xTaskCreate(pair_timer_task, "pair_tmr", 2048, nullptr, 3, nullptr);
}

void open_pair_window(uint32_t seconds) {
    if (seconds < 10) seconds = 10;
    if (seconds > 300) seconds = 300;
    s_pair_until_us = now_us() + static_cast<int64_t>(seconds) * 1000000LL;
    NetManager::set_pairing_ap_hold(true);
    AuditLog::add(SourceType::SYS, 0, 0xFF, "pair", "PAIR_OPEN");
}

void close_pair_window() {
    s_pair_until_us = 0;
    NetManager::set_pairing_ap_hold(false);
}

bool is_pair_open() {
    if (s_pair_until_us == 0) return false;
    return now_us() < s_pair_until_us;
}

uint32_t pair_remaining_sec() {
    if (!is_pair_open()) return 0;
    int64_t d = s_pair_until_us - now_us();
    return d > 0 ? static_cast<uint32_t>(d / 1000000LL) : 0;
}

bool seal_error_or_json(const uint8_t key[16], uint8_t dir_flags, uint8_t slot_id,
                        uint32_t counter, const uint8_t req_nonce[12],
                        const char* json_str,
                        uint8_t* resp_out, size_t resp_cap, size_t* resp_len_out) {
    uint8_t resp_nonce[12];
    CryptoAuth::make_response_nonce(req_nonce, resp_nonce);
    return CryptoAuth::seal_frame(key, dir_flags, slot_id, counter, resp_nonce,
                                  reinterpret_cast<const uint8_t*>(json_str), strlen(json_str),
                                  resp_out, resp_cap, resp_len_out);
}

bool handle_encrypted_frame(const uint8_t* frame, size_t frame_len, SourceType src,
                            uint8_t* resp_out, size_t resp_cap, size_t* resp_len_out) {
    if (!frame || frame_len < ENVELOPE_MIN_LEN || frame_len > MAX_FRAME_LEN) return false;

    CryptoAuth::EnvelopeHeader hdr;
    if (!CryptoAuth::parse_header(frame, frame_len, &hdr)) return false;

    if (hdr.dir_flags == DIR_PAIR_BIND) {
        return handle_pair_bind(frame, frame_len, src, resp_out, resp_cap, resp_len_out);
    }
    if (hdr.dir_flags != DIR_CLIENT_CMD) return false;

    if (CryptoAuth::is_locked_out()) return false;

    if (hdr.slot_id >= MAX_KEY_SLOTS) {
        dispatch_auth_failure(src, hdr.slot_id, "bad_slot");
        return false;
    }
    KeySlot slot;
    if (!KeyStore::get_slot(hdr.slot_id, &slot)) {
        dispatch_auth_failure(src, hdr.slot_id, "unused_slot");
        return false;
    }
    if (!CryptoAuth::consume_challenge(hdr.nonce)) {
        dispatch_auth_failure(src, hdr.slot_id, "bad_nonce");
        return false;
    }

    auto* pt = static_cast<uint8_t*>(malloc(MAX_FRAME_LEN));
    if (!pt) return false;
    size_t pt_len = 0;
    if (!CryptoAuth::open_frame(slot.key, frame, frame_len, &hdr, pt, MAX_FRAME_LEN, &pt_len)) {
        free(pt);
        dispatch_auth_failure(src, hdr.slot_id, "gcm_fail");
        return false;
    }

    if (hdr.counter <= slot.last_counter) {
        free(pt);
        dispatch_auth_failure(src, hdr.slot_id, "replay_ctr");
        return false;
    }

    CryptoAuth::record_auth_success();
    KeyStore::update_slot_counter(hdr.slot_id, hdr.counter);
    if (src == SourceType::AP) {
        NetManager::notify_ap_auth_traffic();
    }

    cJSON* req = cJSON_Parse(reinterpret_cast<const char*>(pt));
    free(pt);
    cJSON* resp = cJSON_CreateObject();
    if (!req || !resp) {
        cJSON_Delete(req);
        cJSON_Delete(resp);
        return false;
    }

    const cJSON* jcmd = cJSON_GetObjectItemCaseSensitive(req, "cmd");
    const cJSON* jargs = cJSON_GetObjectItemCaseSensitive(req, "args");
    if (!cJSON_IsString(jcmd)) {
        add_err(resp, ERR_BAD_PARAM, "missing cmd");
    } else {
        execute_json_command(jcmd->valuestring, jargs, slot, hdr.slot_id, src, resp_cap, resp);
    }

    char* resp_str = cJSON_PrintUnformatted(resp);
    bool sealed = false;
    if (resp_str) {
        sealed = seal_error_or_json(slot.key, DIR_ESP_RESP, hdr.slot_id, hdr.counter, hdr.nonce,
                                    resp_str, resp_out, resp_cap, resp_len_out);
        cJSON_free(resp_str);
    }
    if (!sealed) {
        sealed = seal_error_or_json(slot.key, DIR_ESP_RESP, hdr.slot_id, hdr.counter, hdr.nonce,
                                    "{\"ok\":false,\"err\":\"ERR_INTERNAL\",\"msg\":\"resp too large\"}",
                                    resp_out, resp_cap, resp_len_out);
    }
    cJSON_Delete(req);
    cJSON_Delete(resp);
    return sealed;
}

bool authorize_ota_upload(const uint8_t* frame, size_t frame_len, SourceType src,
                          OtaAuthCtx* out_ctx, const char** err_code_out) {
    if (!frame || !out_ctx || frame_len < ENVELOPE_MIN_LEN || frame_len > MAX_FRAME_LEN) {
        if (err_code_out) *err_code_out = ERR_BAD_PARAM;
        return false;
    }
    if (CryptoAuth::is_locked_out()) {
        if (err_code_out) *err_code_out = ERR_LOCKED_OUT;
        return false;
    }

    CryptoAuth::EnvelopeHeader hdr;
    if (!CryptoAuth::parse_header(frame, frame_len, &hdr) || hdr.dir_flags != DIR_CLIENT_CMD) {
        dispatch_auth_failure(src, 0xFF, "ota_hdr");
        if (err_code_out) *err_code_out = ERR_AUTH_FAILED;
        return false;
    }
    KeySlot slot;
    if (!KeyStore::get_slot(hdr.slot_id, &slot)) {
        dispatch_auth_failure(src, hdr.slot_id, "ota_slot");
        if (err_code_out) *err_code_out = ERR_AUTH_FAILED;
        return false;
    }
    if (!CryptoAuth::consume_challenge(hdr.nonce)) {
        dispatch_auth_failure(src, hdr.slot_id, "ota_nonce");
        if (err_code_out) *err_code_out = ERR_NONCE_INVALID;
        return false;
    }
    uint8_t pt[512];
    size_t pt_len = 0;
    if (!CryptoAuth::open_frame(slot.key, frame, frame_len, &hdr, pt, sizeof(pt), &pt_len)) {
        dispatch_auth_failure(src, hdr.slot_id, "ota_gcm");
        if (err_code_out) *err_code_out = ERR_AUTH_FAILED;
        return false;
    }
    if (hdr.counter <= slot.last_counter) {
        dispatch_auth_failure(src, hdr.slot_id, "ota_ctr");
        if (err_code_out) *err_code_out = ERR_REPLAY;
        return false;
    }
    if (static_cast<KeyRole>(slot.role) != KeyRole::ADMIN) {
        AuditLog::add(src, 0, hdr.slot_id, slot.name, "OTA_DENY");
        if (err_code_out) *err_code_out = ERR_FORBIDDEN;
        return false;
    }

    CryptoAuth::record_auth_success();
    KeyStore::update_slot_counter(hdr.slot_id, hdr.counter);
    if (src == SourceType::AP) NetManager::notify_ap_auth_traffic();

    cJSON* req = cJSON_Parse(reinterpret_cast<const char*>(pt));
    if (!req) {
        if (err_code_out) *err_code_out = ERR_BAD_PARAM;
        return false;
    }
    const cJSON* jcmd = cJSON_GetObjectItemCaseSensitive(req, "cmd");
    const cJSON* jargs = cJSON_GetObjectItemCaseSensitive(req, "args");
    const cJSON* jsize = jargs ? cJSON_GetObjectItemCaseSensitive(jargs, "size") : cJSON_GetObjectItemCaseSensitive(req, "size");
    const cJSON* jsha  = jargs ? cJSON_GetObjectItemCaseSensitive(jargs, "sha256") : cJSON_GetObjectItemCaseSensitive(req, "sha256");
    bool ok = cJSON_IsString(jcmd) && strcmp(jcmd->valuestring, "ota_upload") == 0 &&
              cJSON_IsNumber(jsize) && jsize->valueint > 0 &&
              cJSON_IsString(jsha) && strlen(jsha->valuestring) == 64;
    if (!ok) {
        cJSON_Delete(req);
        if (err_code_out) *err_code_out = ERR_BAD_PARAM;
        return false;
    }

    memset(out_ctx, 0, sizeof(*out_ctx));
    out_ctx->slot_id = hdr.slot_id;
    memcpy(out_ctx->key, slot.key, 16);
    out_ctx->counter = hdr.counter;
    memcpy(out_ctx->req_nonce, hdr.nonce, 12);
    out_ctx->size = static_cast<size_t>(jsize->valueint);
    strncpy(out_ctx->sha256, jsha->valuestring, 64);
    strncpy(out_ctx->actor, slot.name, sizeof(out_ctx->actor) - 1);
    cJSON_Delete(req);
    return true;
}

}  // namespace CmdDispatcher
