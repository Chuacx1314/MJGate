#include "ota_manager.h"
#include "audit_log.h"
#include "config_defaults.h"
#include "crypto_auth.h"
#include "esp_crt_bundle.h"
#include "esp_http_client.h"
#include "esp_log.h"
#include "esp_ota_ops.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "mbedtls/sha256.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace OtaManager {

namespace {

constexpr const char* TAG = "ota";

bool s_pending_verify = false;
bool s_busy = false;
esp_ota_handle_t s_handle = 0;
const esp_partition_t* s_update_part = nullptr;
mbedtls_sha256_context s_sha;
bool s_sha_active = false;
size_t s_expected_size = 0;
size_t s_written = 0;
char s_expected_sha[65] = {0};
char s_state[24] = "IDLE";
char s_last_err[64] = "";

void confirm_timer_cb(void*) {
    if (s_pending_verify) {
        if (esp_ota_mark_app_valid_cancel_rollback() == ESP_OK) {
            s_pending_verify = false;
            AuditLog::add(SourceType::SYS, 0, 0xFF, "ota", "CONFIRMED_VALID");
            ESP_LOGI(TAG, "OTA image confirmed valid");
        }
    }
}

void reboot_task(void* arg) {
    uint32_t delay_ms = static_cast<uint32_t>(reinterpret_cast<uintptr_t>(arg));
    vTaskDelay(pdMS_TO_TICKS(delay_ms));
    esp_restart();
}

struct UrlOtaArgs {
    char url[256];
    char sha256[65];
};

void url_ota_task(void* arg) {
    auto* a = static_cast<UrlOtaArgs*>(arg);
    const char* err = nullptr;

    esp_http_client_config_t cfg = {};
    cfg.url = a->url;
    cfg.timeout_ms = 15000;
    cfg.crt_bundle_attach = esp_crt_bundle_attach;
    cfg.keep_alive_enable = false;

    esp_http_client_handle_t client = esp_http_client_init(&cfg);
    if (!client) {
        strncpy(s_last_err, "http_client_init failed", sizeof(s_last_err) - 1);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        s_busy = false;
        free(a);
        vTaskDelete(nullptr);
        return;
    }

    if (esp_http_client_open(client, 0) != ESP_OK) {
        strncpy(s_last_err, "http open failed", sizeof(s_last_err) - 1);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        esp_http_client_cleanup(client);
        s_busy = false;
        free(a);
        vTaskDelete(nullptr);
        return;
    }

    int64_t content_len = esp_http_client_fetch_headers(client);
    int status = esp_http_client_get_status_code(client);
    if (status != 200 || content_len <= 0) {
        snprintf(s_last_err, sizeof(s_last_err), "HTTP status=%d len=%lld", status, static_cast<long long>(content_len));
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        esp_http_client_close(client);
        esp_http_client_cleanup(client);
        s_busy = false;
        free(a);
        vTaskDelete(nullptr);
        return;
    }

    if (!begin_upload(static_cast<size_t>(content_len), a->sha256, &err)) {
        esp_http_client_close(client);
        esp_http_client_cleanup(client);
        free(a);
        vTaskDelete(nullptr);
        return;
    }

    uint8_t buf[2048];
    bool read_ok = true;
    while (true) {
        int n = esp_http_client_read(client, reinterpret_cast<char*>(buf), sizeof(buf));
        if (n < 0) { read_ok = false; break; }
        if (n == 0) break;
        if (!write_upload(buf, static_cast<size_t>(n))) { read_ok = false; break; }
    }

    esp_http_client_close(client);
    esp_http_client_cleanup(client);

    if (!read_ok) {
        abort_upload();
        strncpy(s_last_err, "stream read/write failed", sizeof(s_last_err) - 1);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
    } else if (finish_upload(&err)) {
        schedule_reboot(1500);
    }

    free(a);
    vTaskDelete(nullptr);
}

}  // namespace

void init() {
    const esp_partition_t* running = esp_ota_get_running_partition();
    esp_ota_img_states_t st = ESP_OTA_IMG_UNDEFINED;
    if (running && esp_ota_get_state_partition(running, &st) == ESP_OK && st == ESP_OTA_IMG_PENDING_VERIFY) {
        s_pending_verify = true;
        esp_timer_create_args_t args = {};
        args.callback = confirm_timer_cb;
        args.name = "ota_confirm";
        esp_timer_handle_t t = nullptr;
        if (esp_timer_create(&args, &t) == ESP_OK) {
            esp_timer_start_once(t, static_cast<uint64_t>(OTA_CONFIRM_DELAY_MS) * 1000ULL);
        }
    }
}

bool is_pending_verify() { return s_pending_verify; }
bool is_busy() { return s_busy; }

bool confirm_valid() {
    if (!s_pending_verify) return true;
    if (esp_ota_mark_app_valid_cancel_rollback() == ESP_OK) {
        s_pending_verify = false;
        AuditLog::add(SourceType::SYS, 0, 0xFF, "ota", "CONFIRMED_VALID");
        return true;
    }
    return false;
}

bool begin_upload(size_t expected_size, const char* expected_sha256_hex, const char** err_out) {
    if (s_busy) {
        if (err_out) *err_out = ERR_BUSY;
        return false;
    }
    if (expected_size == 0 || !expected_sha256_hex || strlen(expected_sha256_hex) != 64) {
        if (err_out) *err_out = ERR_BAD_PARAM;
        return false;
    }
    s_update_part = esp_ota_get_next_update_partition(nullptr);
    if (!s_update_part || expected_size > s_update_part->size) {
        strncpy(s_last_err, "image exceeds OTA partition", sizeof(s_last_err) - 1);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        if (err_out) *err_out = ERR_OTA_FAILED;
        return false;
    }
    esp_err_t rc = esp_ota_begin(s_update_part, expected_size, &s_handle);
    if (rc != ESP_OK) {
        snprintf(s_last_err, sizeof(s_last_err), "esp_ota_begin=%d", rc);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        if (err_out) *err_out = ERR_OTA_FAILED;
        return false;
    }
    mbedtls_sha256_init(&s_sha);
    mbedtls_sha256_starts(&s_sha, 0);
    s_sha_active = true;
    s_expected_size = expected_size;
    s_written = 0;
    strncpy(s_expected_sha, expected_sha256_hex, 64);
    s_expected_sha[64] = '\0';
    s_last_err[0] = '\0';
    strncpy(s_state, "DOWNLOADING", sizeof(s_state) - 1);
    s_busy = true;
    return true;
}

bool write_upload(const uint8_t* data, size_t len) {
    if (!s_busy || !data || len == 0) return false;
    if (s_written + len > s_expected_size) return false;
    if (esp_ota_write(s_handle, data, len) != ESP_OK) return false;
    mbedtls_sha256_update(&s_sha, data, len);
    s_written += len;
    return true;
}

bool finish_upload(const char** err_out) {
    if (!s_busy) {
        if (err_out) *err_out = ERR_BAD_PARAM;
        return false;
    }
    uint8_t digest[32];
    if (s_sha_active) {
        mbedtls_sha256_finish(&s_sha, digest);
        mbedtls_sha256_free(&s_sha);
        s_sha_active = false;
    }

    if (s_written != s_expected_size) {
        esp_ota_abort(s_handle);
        s_busy = false;
        strncpy(s_last_err, "size mismatch", sizeof(s_last_err) - 1);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        if (err_out) *err_out = ERR_OTA_FAILED;
        return false;
    }
    if (!CryptoAuth::sha256_verify_hex(digest, s_expected_sha)) {
        esp_ota_abort(s_handle);
        s_busy = false;
        strncpy(s_last_err, "SHA-256 mismatch", sizeof(s_last_err) - 1);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        AuditLog::add(SourceType::SYS, 0, 0xFF, "ota", "SHA256_FAIL");
        if (err_out) *err_out = ERR_OTA_FAILED;
        return false;
    }
    esp_err_t rc = esp_ota_end(s_handle);
    if (rc != ESP_OK) {
        s_busy = false;
        snprintf(s_last_err, sizeof(s_last_err), "esp_ota_end=%d", rc);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        if (err_out) *err_out = ERR_OTA_FAILED;
        return false;
    }
    rc = esp_ota_set_boot_partition(s_update_part);
    s_busy = false;
    if (rc != ESP_OK) {
        snprintf(s_last_err, sizeof(s_last_err), "set_boot=%d", rc);
        strncpy(s_state, "FAILED", sizeof(s_state) - 1);
        if (err_out) *err_out = ERR_OTA_FAILED;
        return false;
    }
    strncpy(s_state, "SUCCESS", sizeof(s_state) - 1);
    AuditLog::add(SourceType::SYS, 0, 0xFF, "ota", "OTA_READY", s_update_part->label);
    return true;
}

void abort_upload() {
    if (!s_busy) return;
    if (s_sha_active) {
        mbedtls_sha256_free(&s_sha);
        s_sha_active = false;
    }
    esp_ota_abort(s_handle);
    s_busy = false;
    strncpy(s_state, "ABORTED", sizeof(s_state) - 1);
}

bool start_url_ota(const char* url, const char* expected_sha256_hex, const char** err_out) {
    if (s_busy) { if (err_out) *err_out = ERR_BUSY; return false; }
    if (!url || !expected_sha256_hex || strlen(expected_sha256_hex) != 64 || strlen(url) >= 256) {
        if (err_out) *err_out = ERR_BAD_PARAM;
        return false;
    }
    auto* a = static_cast<UrlOtaArgs*>(calloc(1, sizeof(UrlOtaArgs)));
    if (!a) { if (err_out) *err_out = ERR_INTERNAL; return false; }
    strncpy(a->url, url, sizeof(a->url) - 1);
    strncpy(a->sha256, expected_sha256_hex, 64);
    strncpy(s_state, "STARTING", sizeof(s_state) - 1);
    if (xTaskCreate(url_ota_task, "ota_url", 8192, a, 5, nullptr) != pdPASS) {
        free(a);
        if (err_out) *err_out = ERR_INTERNAL;
        return false;
    }
    return true;
}

const char* state_str() { return s_state; }
const char* last_error() { return s_last_err; }
uint32_t progress_pct() {
    if (s_expected_size == 0) return 0;
    return static_cast<uint32_t>((s_written * 100ULL) / s_expected_size);
}
const char* running_partition_label() {
    const esp_partition_t* p = esp_ota_get_running_partition();
    return p ? p->label : "?";
}

void schedule_reboot(uint32_t delay_ms) {
    xTaskCreate(reboot_task, "reboot_tmr", 2048, reinterpret_cast<void*>(static_cast<uintptr_t>(delay_ms)), 3, nullptr);
}

void print_status() {
    printf("OTA Status:\r\n");
    printf("  Version   : %s (proto v%u)\r\n", MJGATE_FW_VERSION, MJGATE_PROTO_VERSION);
    printf("  Partition : %s (pending_verify=%s)\r\n",
           running_partition_label(), s_pending_verify ? "YES" : "NO");
    printf("  State     : %s (%lu%%) err='%s'\r\n",
           s_state, static_cast<unsigned long>(progress_pct()), s_last_err);
}

}  // namespace OtaManager
