#include "mqtt_ha.h"
#include "audit_log.h"
#include "config_defaults.h"
#include "key_store.h"
#include "net_manager.h"
#include "relay_engine.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "mqtt_client.h"
#include <cctype>
#include <cstdio>
#include <cstring>

namespace MqttHa {

namespace {

constexpr const char* TAG = "mqtt";
constexpr const char* kHaStatusTopic = "homeassistant/status";

MqttConfig s_cfg;
esp_mqtt_client_handle_t s_client = nullptr;
SemaphoreHandle_t s_pub_mutex = nullptr;
esp_timer_handle_t s_telemetry_timer = nullptr;
esp_timer_handle_t s_debounce_timer = nullptr;
volatile bool s_connected = false;
char s_dev_id[13] = {0};
char s_dev_id_low[13] = {0};
char s_avail_topic[64] = {0};
char s_state_topic[64] = {0};
char s_alert_topic[64] = {0};
char s_ch1_cmd_topic[64] = {0};
char s_ch2_cmd_topic[64] = {0};

void build_topics() {
    const char* p = s_cfg.topic_prefix[0] ? s_cfg.topic_prefix : "mjgate";
    snprintf(s_avail_topic, sizeof(s_avail_topic), "%s/availability", p);
    snprintf(s_state_topic, sizeof(s_state_topic), "%s/state", p);
    snprintf(s_alert_topic, sizeof(s_alert_topic), "%s/alert", p);
    snprintf(s_ch1_cmd_topic, sizeof(s_ch1_cmd_topic), "%s/ch1/cmd", p);
    snprintf(s_ch2_cmd_topic, sizeof(s_ch2_cmd_topic), "%s/ch2/cmd", p);
}

void stop_timers() {
    if (s_telemetry_timer && esp_timer_is_active(s_telemetry_timer)) {
        esp_timer_stop(s_telemetry_timer);
    }
    if (s_debounce_timer && esp_timer_is_active(s_debounce_timer)) {
        esp_timer_stop(s_debounce_timer);
    }
}

void start_heartbeat_timer() {
    if (!s_telemetry_timer) return;
    if (esp_timer_is_active(s_telemetry_timer)) {
        esp_timer_stop(s_telemetry_timer);
    }
    esp_timer_start_periodic(s_telemetry_timer,
                             static_cast<uint64_t>(MQTT_TELEMETRY_INTERVAL_MS) * 1000ULL);
}

void schedule_telemetry_soon() {
    if (!s_connected || !s_debounce_timer) return;
    if (esp_timer_is_active(s_debounce_timer)) {
        esp_timer_stop(s_debounce_timer);
    }
    // 30ms coalescing delay breaks RelayEngine::s_mutex re-entrancy
    // and lets AuditLog::add() finish before Last Actor is sampled.
    esp_timer_start_once(s_debounce_timer, 30000ULL);
}

void telemetry_timer_cb(void*) {
    if (s_connected) {
        publish_telemetry();
    }
}

void publish_availability_online() {
    if (!s_pub_mutex) return;
    if (xSemaphoreTake(s_pub_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
        if (s_client && s_connected) {
            esp_mqtt_client_publish(s_client, s_avail_topic, "online", 0, 1, 1);
        }
        xSemaphoreGive(s_pub_mutex);
    }
}

void pub_disc(const char* component, const char* obj_id, const char* payload) {
    if (!s_pub_mutex || !s_connected) return;
    char topic[128];
    snprintf(topic, sizeof(topic), "homeassistant/%s/mjgate_%s/%s/config", component, s_dev_id, obj_id);
    if (xSemaphoreTake(s_pub_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
        if (s_client && s_connected) {
            esp_mqtt_client_publish(s_client, topic, payload, 0, 1, 1);
        }
        xSemaphoreGive(s_pub_mutex);
    }
}

void publish_discovery() {
    char buf[640];
    char dev[192];
    snprintf(dev, sizeof(dev),
             "\"dev\":{\"ids\":[\"mjgate_%s\"],\"name\":\"MJGate %s\",\"mdl\":\"%s\",\"mf\":\"MJGate\",\"sw\":\"%s\"}",
             s_dev_id, s_dev_id + 8, MJGATE_MODEL_NAME, MJGATE_FW_VERSION);

    // Buttons & switches: CH1 / CH2 (def_ent_id verified for HA 2026.10.1)
    for (int ch = 1; ch <= 2; ++ch) {
        const char* cmd_t = (ch == 1) ? s_ch1_cmd_topic : s_ch2_cmd_topic;
        snprintf(buf, sizeof(buf),
                 "{\"name\":\"CH%d Trigger\",\"uniq_id\":\"mjgate_%s_btn%d\","
                 "\"def_ent_id\":\"button.mjgate_%s_ch%d_trigger\","
                 "\"cmd_t\":\"%s\",\"pl_prs\":\"PRESS\",\"avty_t\":\"%s\",%s}",
                 ch, s_dev_id, ch, s_dev_id_low, ch, cmd_t, s_avail_topic, dev);
        char oid[16];
        snprintf(oid, sizeof(oid), "ch%d_trigger", ch);
        pub_disc("button", oid, buf);

        snprintf(buf, sizeof(buf),
                 "{\"name\":\"CH%d Relay\",\"uniq_id\":\"mjgate_%s_sw%d\","
                 "\"def_ent_id\":\"switch.mjgate_%s_ch%d_relay\","
                 "\"cmd_t\":\"%s\",\"stat_t\":\"%s\",\"val_tpl\":\"{{ value_json.ch%d }}\","
                 "\"pl_on\":\"ON\",\"pl_off\":\"OFF\",\"avty_t\":\"%s\",%s}",
                 ch, s_dev_id, ch, s_dev_id_low, ch, cmd_t, s_state_topic, ch, s_avail_topic, dev);
        snprintf(oid, sizeof(oid), "ch%d_relay", ch);
        pub_disc("switch", oid, buf);
    }

    // Sensors
    snprintf(buf, sizeof(buf),
             "{\"name\":\"WiFi RSSI\",\"uniq_id\":\"mjgate_%s_rssi\","
             "\"def_ent_id\":\"sensor.mjgate_%s_rssi\","
             "\"dev_cla\":\"signal_strength\",\"stat_cla\":\"measurement\","
             "\"unit_of_meas\":\"dBm\",\"stat_t\":\"%s\",\"val_tpl\":\"{{ value_json.rssi }}\",\"avty_t\":\"%s\",%s}",
             s_dev_id, s_dev_id_low, s_state_topic, s_avail_topic, dev);
    pub_disc("sensor", "rssi", buf);

    snprintf(buf, sizeof(buf),
             "{\"name\":\"Link Mode\",\"uniq_id\":\"mjgate_%s_link\","
             "\"def_ent_id\":\"sensor.mjgate_%s_link\","
             "\"stat_t\":\"%s\",\"val_tpl\":\"{{ value_json.link }}\",\"avty_t\":\"%s\",%s}",
             s_dev_id, s_dev_id_low, s_state_topic, s_avail_topic, dev);
    pub_disc("sensor", "link", buf);

    snprintf(buf, sizeof(buf),
             "{\"name\":\"Last Actor\",\"uniq_id\":\"mjgate_%s_actor\","
             "\"def_ent_id\":\"sensor.mjgate_%s_last_actor\","
             "\"stat_t\":\"%s\",\"val_tpl\":\"{{ value_json.last_actor }}\",\"avty_t\":\"%s\",%s}",
             s_dev_id, s_dev_id_low, s_state_topic, s_avail_topic, dev);
    pub_disc("sensor", "last_actor", buf);

    snprintf(buf, sizeof(buf),
             "{\"name\":\"Last Channel\",\"uniq_id\":\"mjgate_%s_lastch\","
             "\"def_ent_id\":\"sensor.mjgate_%s_last_ch\","
             "\"stat_t\":\"%s\",\"val_tpl\":\"{{ value_json.last_ch }}\",\"avty_t\":\"%s\",%s}",
             s_dev_id, s_dev_id_low, s_state_topic, s_avail_topic, dev);
    pub_disc("sensor", "last_ch", buf);

    snprintf(buf, sizeof(buf),
             "{\"name\":\"Firmware\",\"uniq_id\":\"mjgate_%s_fw\","
             "\"def_ent_id\":\"sensor.mjgate_%s_fw\","
             "\"stat_t\":\"%s\",\"val_tpl\":\"{{ value_json.fw }}\",\"avty_t\":\"%s\",%s}",
             s_dev_id, s_dev_id_low, s_state_topic, s_avail_topic, dev);
    pub_disc("sensor", "fw", buf);

    snprintf(buf, sizeof(buf),
             "{\"name\":\"Uptime\",\"uniq_id\":\"mjgate_%s_up\","
             "\"def_ent_id\":\"sensor.mjgate_%s_uptime\","
             "\"unit_of_meas\":\"s\",\"stat_t\":\"%s\",\"val_tpl\":\"{{ value_json.uptime_s }}\",\"avty_t\":\"%s\",%s}",
             s_dev_id, s_dev_id_low, s_state_topic, s_avail_topic, dev);
    pub_disc("sensor", "uptime", buf);
}

void handle_incoming_cmd(const char* topic, size_t topic_len, const char* data, size_t data_len) {
    uint8_t ch = 0;
    if (topic_len == strlen(s_ch1_cmd_topic) && strncmp(topic, s_ch1_cmd_topic, topic_len) == 0) ch = 1;
    else if (topic_len == strlen(s_ch2_cmd_topic) && strncmp(topic, s_ch2_cmd_topic, topic_len) == 0) ch = 2;
    if (ch == 0) return;

    char cmd[16] = {0};
    size_t copy = (data_len < sizeof(cmd) - 1) ? data_len : (sizeof(cmd) - 1);
    memcpy(cmd, data, copy);

    const char* err = nullptr;
    if (strcasecmp(cmd, "PRESS") == 0 || strcasecmp(cmd, "TOGGLE") == 0 || strcasecmp(cmd, "TRIGGER") == 0) {
        RelayEngine::trigger(ch, SourceType::MQTT, 0xFF, "ha_mqtt", &err);
    } else if (strcasecmp(cmd, "ON") == 0 || strcmp(cmd, "1") == 0) {
        RelayEngine::set_state(ch, true, SourceType::MQTT, 0xFF, "ha_mqtt", &err);
    } else if (strcasecmp(cmd, "OFF") == 0 || strcmp(cmd, "0") == 0) {
        RelayEngine::set_state(ch, false, SourceType::MQTT, 0xFF, "ha_mqtt", &err);
    }
    schedule_telemetry_soon();
}

void mqtt_event_handler(void*, esp_event_base_t, int32_t event_id, void* event_data) {
    auto* ev = static_cast<esp_mqtt_event_handle_t>(event_data);
    switch (event_id) {
        case MQTT_EVENT_CONNECTED:
            s_connected = true;
            publish_availability_online();
            if (s_pub_mutex && xSemaphoreTake(s_pub_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
                if (s_client && s_connected) {
                    esp_mqtt_client_subscribe(s_client, s_ch1_cmd_topic, 1);
                    esp_mqtt_client_subscribe(s_client, s_ch2_cmd_topic, 1);
                    esp_mqtt_client_subscribe(s_client, kHaStatusTopic, 1);
                }
                xSemaphoreGive(s_pub_mutex);
            }
            publish_discovery();
            publish_telemetry();
            start_heartbeat_timer();
            break;
        case MQTT_EVENT_DISCONNECTED:
            s_connected = false;
            stop_timers();
            break;
        case MQTT_EVENT_DATA:
            if (ev->topic && ev->data) {
                if (static_cast<size_t>(ev->topic_len) == strlen(kHaStatusTopic) &&
                    strncmp(ev->topic, kHaStatusTopic, ev->topic_len) == 0) {
                    char st[16] = {0};
                    size_t copy = (static_cast<size_t>(ev->data_len) < sizeof(st) - 1)
                                      ? static_cast<size_t>(ev->data_len)
                                      : (sizeof(st) - 1);
                    memcpy(st, ev->data, copy);
                    if (strcasecmp(st, "online") == 0) {
                        publish_availability_online();
                        publish_discovery();
                        publish_telemetry();
                    }
                } else {
                    handle_incoming_cmd(ev->topic, ev->topic_len, ev->data, ev->data_len);
                }
            }
            break;
        default:
            break;
    }
}

void stop_client() {
    s_connected = false;
    stop_timers();
    esp_mqtt_client_handle_t old = nullptr;
    if (s_pub_mutex) {
        xSemaphoreTake(s_pub_mutex, portMAX_DELAY);
        old = s_client;
        s_client = nullptr;
        xSemaphoreGive(s_pub_mutex);
    } else {
        old = s_client;
        s_client = nullptr;
    }
    if (old) {
        // Release s_pub_mutex BEFORE stop/destroy so callbacks cannot deadlock.
        esp_mqtt_client_stop(old);
        esp_mqtt_client_destroy(old);
    }
}

void start_client_if_ready() {
    stop_client();
    if (!s_cfg.enabled || !s_cfg.host[0] || !NetManager::is_sta_connected()) return;
    build_topics();

    esp_mqtt_client_config_t cfg = {};
    cfg.broker.address.hostname = s_cfg.host;
    cfg.broker.address.port = s_cfg.port ? s_cfg.port : 1883;
    cfg.broker.address.transport = MQTT_TRANSPORT_OVER_TCP;
    if (s_cfg.user[0]) {
        cfg.credentials.username = s_cfg.user;
        cfg.credentials.authentication.password = s_cfg.pass;
    }
    cfg.session.last_will.topic = s_avail_topic;
    cfg.session.last_will.msg = "offline";
    cfg.session.last_will.qos = 1;
    cfg.session.last_will.retain = 1;

    esp_mqtt_client_handle_t cli = esp_mqtt_client_init(&cfg);
    if (!cli) {
        ESP_LOGE(TAG, "esp_mqtt_client_init failed");
        return;
    }
    if (s_pub_mutex) {
        xSemaphoreTake(s_pub_mutex, portMAX_DELAY);
        s_client = cli;
        xSemaphoreGive(s_pub_mutex);
    } else {
        s_client = cli;
    }
    esp_mqtt_client_register_event(cli, MQTT_EVENT_ANY, mqtt_event_handler, nullptr);
    esp_mqtt_client_start(cli);
}

}  // namespace

void init() {
    if (!s_pub_mutex) {
        s_pub_mutex = xSemaphoreCreateMutex();
    }
    if (!s_telemetry_timer) {
        esp_timer_create_args_t targs = {};
        targs.callback = &telemetry_timer_cb;
        targs.name = "mqtt_hb";
        esp_timer_create(&targs, &s_telemetry_timer);
    }
    if (!s_debounce_timer) {
        esp_timer_create_args_t dargs = {};
        dargs.callback = &telemetry_timer_cb;
        dargs.name = "mqtt_deb";
        esp_timer_create(&dargs, &s_debounce_timer);
    }

    KeyStore::get_device_id(s_dev_id);
    for (size_t i = 0; i < sizeof(s_dev_id); ++i) {
        s_dev_id_low[i] = static_cast<char>(tolower(static_cast<unsigned char>(s_dev_id[i])));
    }
    s_dev_id_low[sizeof(s_dev_id_low) - 1] = '\0';

    s_cfg = KeyStore::get_mqtt_config();
    build_topics();
    start_client_if_ready();
}

void apply_config_update(const MqttConfig& cfg) {
    s_cfg = cfg;
    build_topics();
    start_client_if_ready();
}

void on_sta_state_changed(bool connected) {
    if (connected) {
        start_client_if_ready();
    } else {
        stop_client();
    }
}

void on_relay_state_changed(uint8_t, bool) {
    // Must NEVER call publish_telemetry() synchronously:
    // RelayEngine invokes this callback while holding non-recursive RelayEngine::s_mutex!
    schedule_telemetry_soon();
}

void publish_telemetry() {
    if (!s_connected || !s_pub_mutex) return;

    // Sample external subsystems BEFORE locking s_pub_mutex (avoid lock nesting).
    char actor[24] = "-";
    char action[24] = "-";
    uint8_t last_ch = 0;
    AuditLog::get_last_summary(actor, sizeof(actor), &last_ch, action, sizeof(action));
    bool ch1_on = RelayEngine::is_on(1);
    bool ch2_on = RelayEngine::is_on(2);
    int rssi = static_cast<int>(NetManager::sta_rssi());
    const char* link = NetManager::link_mode_str();

    char payload[256];
    snprintf(payload, sizeof(payload),
             "{\"ch1\":\"%s\",\"ch2\":\"%s\",\"rssi\":%d,\"link\":\"%s\","
             "\"last_actor\":\"%s\",\"last_ch\":%u,\"last_action\":\"%s\","
             "\"fw\":\"%s\",\"uptime_s\":%lu}",
             ch1_on ? "ON" : "OFF",
             ch2_on ? "ON" : "OFF",
             rssi,
             link,
             actor, last_ch, action,
             MJGATE_FW_VERSION,
             static_cast<unsigned long>(esp_timer_get_time() / 1000000ULL));

    if (xSemaphoreTake(s_pub_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
        if (s_client && s_connected) {
            esp_mqtt_client_publish(s_client, s_state_topic, payload, 0, 0, 1);
        }
        xSemaphoreGive(s_pub_mutex);
    }
}

void publish_alert(const char* alert_msg) {
    if (!s_connected || !s_pub_mutex || !alert_msg) return;
    if (xSemaphoreTake(s_pub_mutex, pdMS_TO_TICKS(100)) == pdTRUE) {
        if (s_client && s_connected) {
            esp_mqtt_client_publish(s_client, s_alert_topic, alert_msg, 0, 1, 0);
        }
        xSemaphoreGive(s_pub_mutex);
    }
}

bool is_connected() { return s_connected; }

void print_status() {
    printf("MQTT Status:\r\n");
    printf("  Enabled   : %s\r\n", s_cfg.enabled ? "YES" : "NO");
    printf("  Connected : %s\r\n", s_connected ? "YES" : "NO");
    printf("  Broker    : %s:%u\r\n", s_cfg.host[0] ? s_cfg.host : "(unset)", s_cfg.port);
    printf("  User      : %s\r\n", s_cfg.user[0] ? s_cfg.user : "(anon)");
    printf("  Prefix    : %s\r\n", s_cfg.topic_prefix);
}

}  // namespace MqttHa
