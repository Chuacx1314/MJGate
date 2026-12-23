#include "ble_service.h"
#include "app_types.h"
#include "cmd_dispatcher.h"
#include "config_defaults.h"
#include "crypto_auth.h"
#include "key_store.h"
#include "net_manager.h"
#include "relay_engine.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"
#include <algorithm>
#include <cstdio>
#include <cstring>

namespace BleService {

namespace {

constexpr const char* TAG = "ble";
constexpr uint8_t CHUNK_START = 0x01;
constexpr uint8_t CHUNK_END   = 0x02;

// Little-endian 128-bit UUIDs matching:
// 7b9a000X-4d4a-4741-9445-503247415445
const ble_uuid128_t kSvcUuid = BLE_UUID128_INIT(
    0x45, 0x54, 0x41, 0x47, 0x32, 0x50, 0x45, 0x94,
    0x41, 0x47, 0x4a, 0x4d, 0x01, 0x00, 0x9a, 0x7b);
const ble_uuid128_t kChrInfoUuid = BLE_UUID128_INIT(
    0x45, 0x54, 0x41, 0x47, 0x32, 0x50, 0x45, 0x94,
    0x41, 0x47, 0x4a, 0x4d, 0x02, 0x00, 0x9a, 0x7b);
const ble_uuid128_t kChrTxUuid = BLE_UUID128_INIT(
    0x45, 0x54, 0x41, 0x47, 0x32, 0x50, 0x45, 0x94,
    0x41, 0x47, 0x4a, 0x4d, 0x03, 0x00, 0x9a, 0x7b);
const ble_uuid128_t kChrRxUuid = BLE_UUID128_INIT(
    0x45, 0x54, 0x41, 0x47, 0x32, 0x50, 0x45, 0x94,
    0x41, 0x47, 0x4a, 0x4d, 0x04, 0x00, 0x9a, 0x7b);

uint8_t s_own_addr_type = 0;
uint16_t s_conn_handle = BLE_HS_CONN_HANDLE_NONE;
uint16_t s_rx_val_handle = 0;
uint16_t s_mtu = 23;
bool s_rx_subscribed = false;
bool s_synced = false;
bool s_advertising = false;

portMUX_TYPE s_name_mux = portMUX_INITIALIZER_UNLOCKED;
char s_local_name[BLE_NAME_MAX_BYTES + 1] = "MJGate-0000";

// Chunk reassembly buffer (single active BLE command channel)
uint8_t s_rx_buf[MAX_FRAME_LEN];
size_t s_rx_len = 0;
uint8_t s_expected_seq = 0;
bool s_in_frame = false;

struct BleWorkItem {
    uint16_t conn_handle;
    size_t len;
    uint8_t data[MAX_FRAME_LEN];
};
QueueHandle_t s_work_q = nullptr;

uint8_t build_status_flags() {
    uint8_t f = 0;
    if (NetManager::is_sta_connected())    f |= BLE_FLAG_WIFI_STA;
    if (NetManager::is_ap_active())        f |= BLE_FLAG_AP_ON;
    if (CmdDispatcher::is_pair_open())     f |= BLE_FLAG_PAIR_OPEN;
    if (RelayEngine::is_on(1))             f |= BLE_FLAG_CH1_ON;
    if (RelayEngine::is_on(2))             f |= BLE_FLAG_CH2_ON;
    if (CryptoAuth::is_locked_out())       f |= BLE_FLAG_LOCKED_OUT;
    if (KeyStore::is_slot0_bound())        f |= BLE_FLAG_SLOT0_BOUND;
    return f;
}

void send_chunked_notify(uint16_t conn_handle, const uint8_t* payload, size_t len) {
    if (!s_rx_subscribed || conn_handle == BLE_HS_CONN_HANDLE_NONE || len == 0) return;
    size_t att_max = std::min<size_t>(s_mtu > 3 ? (s_mtu - 3) : 20, 240);
    size_t max_chunk = (att_max > 3) ? (att_max - 3) : 17;

    uint8_t pkt[244];
    size_t off = 0;
    uint8_t seq = 0;
    while (off < len) {
        size_t part = std::min<size_t>(max_chunk, len - off);
        bool is_last = (off + part >= len);
        uint8_t flags = 0;
        if (off == 0) flags |= CHUNK_START;
        if (is_last) flags |= CHUNK_END;
        pkt[0] = flags;
        pkt[1] = seq++;
        pkt[2] = static_cast<uint8_t>(part);
        memcpy(pkt + 3, payload + off, part);
        off += part;

        int rc = 0;
        for (int attempt = 0; attempt < 3; ++attempt) {
            struct os_mbuf* om = ble_hs_mbuf_from_flat(pkt, 3 + part);
            if (!om) {
                rc = BLE_HS_ENOMEM;
            } else {
                // NimBLE consumes/frees om even on error
                rc = ble_gatts_notify_custom(conn_handle, s_rx_val_handle, om);
            }
            if (rc == 0) break;
            if (rc == BLE_HS_ENOMEM) {
                vTaskDelay(pdMS_TO_TICKS(10));
                continue;
            }
            break;
        }
        if (rc != 0) {
            ESP_LOGW(TAG, "notify failed rc=%d", rc);
            break;
        }
        if (!is_last) {
            // Keep 10ms inter-chunk pacing for Android 6.0.1 MTU=23; larger MTU bursts smoothly
            if (s_mtu <= 23) {
                vTaskDelay(pdMS_TO_TICKS(10));
            } else {
                taskYIELD();
            }
        }
    }
}

void ble_worker_task(void*) {
    auto* item = static_cast<BleWorkItem*>(malloc(sizeof(BleWorkItem)));
    uint8_t* resp = static_cast<uint8_t*>(malloc(MAX_RESP_FRAME_LEN));
    if (!item || !resp) {
        free(item);
        free(resp);
        vTaskDelete(nullptr);
        return;
    }

    for (;;) {
        if (xQueueReceive(s_work_q, item, portMAX_DELAY) == pdTRUE) {
            size_t resp_len = 0;
            bool ok = CmdDispatcher::handle_encrypted_frame(
                item->data, item->len, SourceType::BLE,
                resp, MAX_RESP_FRAME_LEN, &resp_len);
            if (ok && resp_len > 0) {
                send_chunked_notify(item->conn_handle, resp, resp_len);
            }
        }
    }
}

void set_adv_payloads() {
    uint8_t mac[6];
    KeyStore::get_device_mac(mac);

    // Primary Adv: exact 31 bytes (Flags 3B + 128-bit UUID 18B + MfrData 10B)
    uint8_t adv[31];
    size_t pos = 0;
    adv[pos++] = 0x02; adv[pos++] = 0x01; adv[pos++] = 0x06;       // Flags: LE General Discoverable + BR/EDR Not Supported
    adv[pos++] = 0x11; adv[pos++] = 0x07;                           // Complete 128-bit Service UUIDs
    memcpy(adv + pos, kSvcUuid.value, 16); pos += 16;
    adv[pos++] = 0x09; adv[pos++] = 0xFF;                           // Manufacturer Specific Data
    adv[pos++] = static_cast<uint8_t>(BLE_COMPANY_ID & 0xFF);
    adv[pos++] = static_cast<uint8_t>((BLE_COMPANY_ID >> 8) & 0xFF);
    memcpy(adv + pos, mac, 6); pos += 6;
    ble_gap_adv_set_data(adv, static_cast<int>(pos));

    // Scan Response: Complete Local Name (<=23B) + 16-bit Service Data (0x4D4A, 6B)
    char name_copy[BLE_NAME_MAX_BYTES + 1];
    portENTER_CRITICAL(&s_name_mux);
    strncpy(name_copy, s_local_name, BLE_NAME_MAX_BYTES);
    name_copy[BLE_NAME_MAX_BYTES] = '\0';
    portEXIT_CRITICAL(&s_name_mux);

    uint8_t rsp[31];
    size_t rpos = 0;
    size_t nlen = strlen(name_copy);
    if (nlen > BLE_NAME_MAX_BYTES) nlen = BLE_NAME_MAX_BYTES;
    rsp[rpos++] = static_cast<uint8_t>(nlen + 1);
    rsp[rpos++] = 0x09;
    memcpy(rsp + rpos, name_copy, nlen); rpos += nlen;
    rsp[rpos++] = 0x05;
    rsp[rpos++] = 0x16;
    rsp[rpos++] = static_cast<uint8_t>(BLE_SERVICE_DATA_UUID16 & 0xFF);
    rsp[rpos++] = static_cast<uint8_t>((BLE_SERVICE_DATA_UUID16 >> 8) & 0xFF);
    rsp[rpos++] = MJGATE_PROTO_VERSION;
    rsp[rpos++] = build_status_flags();
    ble_gap_adv_rsp_set_data(rsp, static_cast<int>(rpos));
}

int gap_event_cb(struct ble_gap_event* ev, void*);

void start_advertising() {
    if (!s_synced) return;
    set_adv_payloads();
    struct ble_gap_adv_params adv_params = {};
    adv_params.conn_mode = BLE_GAP_CONN_MODE_UND;
    adv_params.disc_mode = BLE_GAP_DISC_MODE_GEN;
    adv_params.itvl_min = BLE_GAP_ADV_ITVL_MS(40);
    adv_params.itvl_max = BLE_GAP_ADV_ITVL_MS(60);
    int rc = ble_gap_adv_start(s_own_addr_type, nullptr, BLE_HS_FOREVER,
                               &adv_params, gap_event_cb, nullptr);
    s_advertising = (rc == 0);
}

int chr_info_access(uint16_t, uint16_t, struct ble_gatt_access_ctxt* ctxt, void*) {
    if (ctxt->op != BLE_GATT_ACCESS_OP_READ_CHR) return BLE_ATT_ERR_REQ_NOT_SUPPORTED;
    uint8_t info[20];
    info[0] = MJGATE_PROTO_VERSION;
    info[1] = build_status_flags();
    KeyStore::get_device_mac(info + 2);
    CryptoAuth::issue_challenge(info + 8);
    int rc = os_mbuf_append(ctxt->om, info, sizeof(info));
    return (rc == 0) ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

int chr_tx_access(uint16_t conn_handle, uint16_t, struct ble_gatt_access_ctxt* ctxt, void*) {
    if (ctxt->op != BLE_GATT_ACCESS_OP_WRITE_CHR) return BLE_ATT_ERR_REQ_NOT_SUPPORTED;

    uint16_t om_len = OS_MBUF_PKTLEN(ctxt->om);
    if (om_len < 3 || om_len > 250) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;

    uint8_t tmp[250];
    uint16_t copied = 0;
    if (ble_hs_mbuf_to_flat(ctxt->om, tmp, om_len, &copied) != 0 || copied < 3) {
        return BLE_ATT_ERR_UNLIKELY;
    }

    uint8_t flags = tmp[0];
    uint8_t seq = tmp[1];
    uint8_t chunk_len = tmp[2];
    if (chunk_len > copied - 3) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;

    if (flags & CHUNK_START) {
        s_rx_len = 0;
        s_expected_seq = 0;
        s_in_frame = true;
    }
    if (!s_in_frame || seq != s_expected_seq) {
        s_in_frame = false;
        s_rx_len = 0;
        return 0;  // Drop malformed sequence cleanly
    }
    if (s_rx_len + chunk_len > MAX_FRAME_LEN) {
        s_in_frame = false;
        s_rx_len = 0;
        return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    }
    memcpy(s_rx_buf + s_rx_len, tmp + 3, chunk_len);
    s_rx_len += chunk_len;
    s_expected_seq++;

    if (flags & CHUNK_END) {
        s_in_frame = false;
        if (s_work_q && s_rx_len > 0) {
            auto* item = static_cast<BleWorkItem*>(malloc(sizeof(BleWorkItem)));
            if (item) {
                item->conn_handle = conn_handle;
                item->len = s_rx_len;
                memcpy(item->data, s_rx_buf, s_rx_len);
                if (xQueueSend(s_work_q, item, 0) != pdTRUE) {
                    ESP_LOGW(TAG, "BLE work queue full");
                }
                free(item);
            }
        }
        s_rx_len = 0;
    }
    return 0;
}

int chr_rx_access(uint16_t, uint16_t, struct ble_gatt_access_ctxt*, void*) {
    return BLE_ATT_ERR_REQ_NOT_SUPPORTED;
}

// Strict C++17 valid initialization (no out-of-order C99 designated initializers)
struct ble_gatt_chr_def s_chrs[4];
struct ble_gatt_svc_def s_svcs[2];

void build_gatt_defs() {
    memset(s_chrs, 0, sizeof(s_chrs));
    s_chrs[0].uuid = &kChrInfoUuid.u;
    s_chrs[0].access_cb = chr_info_access;
    s_chrs[0].flags = BLE_GATT_CHR_F_READ;

    s_chrs[1].uuid = &kChrTxUuid.u;
    s_chrs[1].access_cb = chr_tx_access;
    s_chrs[1].flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_NO_RSP;

    s_chrs[2].uuid = &kChrRxUuid.u;
    s_chrs[2].access_cb = chr_rx_access;
    s_chrs[2].val_handle = &s_rx_val_handle;
    s_chrs[2].flags = BLE_GATT_CHR_F_NOTIFY;

    memset(s_svcs, 0, sizeof(s_svcs));
    s_svcs[0].type = BLE_GATT_SVC_TYPE_PRIMARY;
    s_svcs[0].uuid = &kSvcUuid.u;
    s_svcs[0].characteristics = s_chrs;
}

int gap_event_cb(struct ble_gap_event* ev, void*) {
    switch (ev->type) {
        case BLE_GAP_EVENT_CONNECT:
            if (ev->connect.status == 0) {
                s_conn_handle = ev->connect.conn_handle;
                s_mtu = 23;
                s_rx_subscribed = false;
                s_in_frame = false;
                s_rx_len = 0;
                s_advertising = false;

                // Balanced fast connection interval (15~30ms, zero slave latency) for lower GATT latency
                struct ble_gap_upd_params params = {};
                params.itvl_min = 12;              // 15ms
                params.itvl_max = 24;              // 30ms
                params.latency = 0;
                params.supervision_timeout = 200;  // 2000ms
                params.min_ce_len = 0;
                params.max_ce_len = 0;
                int urc = ble_gap_update_params(ev->connect.conn_handle, &params);
                if (urc != 0) {
                    ESP_LOGW(TAG, "conn params update rc=%d", urc);
                }
            } else {
                start_advertising();
            }
            break;
        case BLE_GAP_EVENT_DISCONNECT:
            s_conn_handle = BLE_HS_CONN_HANDLE_NONE;
            s_rx_subscribed = false;
            s_in_frame = false;
            s_rx_len = 0;
            start_advertising();
            break;
        case BLE_GAP_EVENT_MTU:
            s_mtu = ev->mtu.value;
            break;
        case BLE_GAP_EVENT_SUBSCRIBE:
            if (ev->subscribe.attr_handle == s_rx_val_handle) {
                s_rx_subscribed = (ev->subscribe.cur_notify != 0);
            }
            break;
        case BLE_GAP_EVENT_ADV_COMPLETE:
            s_advertising = false;
            start_advertising();
            break;
        default:
            break;
    }
    return 0;
}

void on_sync() {
    ble_hs_util_ensure_addr(0);
    ble_hs_id_infer_auto(0, &s_own_addr_type);
    s_synced = true;
    start_advertising();
}

void host_task(void*) {
    nimble_port_run();
    nimble_port_freertos_deinit();
}

}  // namespace

void init() {
    KeyStore::get_ble_name(s_local_name);

    s_work_q = xQueueCreate(2, sizeof(BleWorkItem));
    xTaskCreate(ble_worker_task, "ble_work", 6144, nullptr, 5, nullptr);

    esp_err_t rc = nimble_port_init();
    if (rc != ESP_OK) {
        ESP_LOGE(TAG, "nimble_port_init failed: %d", rc);
        return;
    }

    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.reset_cb = [](int reason) { ESP_LOGW(TAG, "BLE reset reason=%d", reason); };

    ble_svc_gap_init();
    ble_svc_gatt_init();
    ble_svc_gap_device_name_set(s_local_name);

    build_gatt_defs();
    ble_gatts_count_cfg(s_svcs);
    ble_gatts_add_svcs(s_svcs);

    nimble_port_freertos_init(host_task);
}

void refresh_adv_flags() {
    if (!s_synced || !s_advertising) return;
    set_adv_payloads();
}

void apply_name(const char* name) {
    char buf[BLE_NAME_MAX_BYTES + 1];
    if (name && name[0] != '\0') {
        strncpy(buf, name, BLE_NAME_MAX_BYTES);
        buf[BLE_NAME_MAX_BYTES] = '\0';
    } else {
        KeyStore::get_ble_name(buf);
    }

    portENTER_CRITICAL(&s_name_mux);
    strncpy(s_local_name, buf, BLE_NAME_MAX_BYTES);
    s_local_name[BLE_NAME_MAX_BYTES] = '\0';
    portEXIT_CRITICAL(&s_name_mux);

    if (!s_synced) return;
    ble_svc_gap_device_name_set(buf);
    if (s_advertising) {
        ble_gap_adv_stop();
        s_advertising = false;
        start_advertising();
    }
}

bool is_connected() {
    return (s_conn_handle != BLE_HS_CONN_HANDLE_NONE);
}

}  // namespace BleService
