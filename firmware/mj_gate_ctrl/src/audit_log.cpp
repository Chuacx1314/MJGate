#include "audit_log.h"
#include "config_defaults.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include <cstdio>
#include <cstring>

namespace AuditLog {

namespace {
SemaphoreHandle_t s_mutex = nullptr;
AuditEntry s_ring[MAX_AUDIT_ENTRIES];
size_t s_head = 0;
size_t s_count = 0;
uint32_t s_next_seq = 1;

cJSON* create_entry_json(const AuditEntry& e) {
    cJSON* obj = cJSON_CreateObject();
    if (!obj) return nullptr;
    cJSON_AddNumberToObject(obj, "seq", e.seq);
    cJSON_AddNumberToObject(obj, "uptime_s", e.uptime_s);
    cJSON_AddStringToObject(obj, "src", source_to_str(static_cast<SourceType>(e.source)));
    cJSON_AddNumberToObject(obj, "ch", e.ch);
    if (e.slot_id != 0xFF) {
        cJSON_AddNumberToObject(obj, "slot_id", e.slot_id);
    }
    cJSON_AddStringToObject(obj, "actor", e.actor);
    cJSON_AddStringToObject(obj, "action", e.action);
    if (e.detail[0]) {
        cJSON_AddStringToObject(obj, "detail", e.detail);
    }
    return obj;
}
}

void init() {
    if (!s_mutex) {
        s_mutex = xSemaphoreCreateMutex();
    }
    memset(s_ring, 0, sizeof(s_ring));
    s_head = 0;
    s_count = 0;
    s_next_seq = 1;
}

void add(SourceType src, uint8_t ch, uint8_t slot_id,
         const char* actor, const char* action, const char* detail) {
    if (!s_mutex) return;
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return;

    AuditEntry& e = s_ring[s_head];
    memset(&e, 0, sizeof(e));
    e.seq = s_next_seq++;
    e.uptime_s = static_cast<uint32_t>(esp_timer_get_time() / 1000000ULL);
    e.source = static_cast<uint8_t>(src);
    e.ch = ch;
    e.slot_id = slot_id;
    strncpy(e.actor, actor ? actor : "-", sizeof(e.actor) - 1);
    strncpy(e.action, action ? action : "-", sizeof(e.action) - 1);
    strncpy(e.detail, detail ? detail : "", sizeof(e.detail) - 1);

    s_head = (s_head + 1) % MAX_AUDIT_ENTRIES;
    if (s_count < MAX_AUDIT_ENTRIES) s_count++;

    xSemaphoreGive(s_mutex);
}

void clear() {
    if (!s_mutex) return;
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return;
    s_head = 0;
    s_count = 0;
    xSemaphoreGive(s_mutex);
}

size_t count() {
    if (!s_mutex) return 0;
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return 0;
    size_t c = s_count;
    xSemaphoreGive(s_mutex);
    return c;
}

void append_json(cJSON* arr, size_t max_items) {
    append_json_paged(arr, max_items, 0, SIZE_MAX, nullptr, nullptr);
}

void append_json_paged(cJSON* arr, size_t max_items, uint32_t before_seq, size_t max_json_bytes,
                       bool* has_more_out, uint32_t* next_before_seq_out) {
    if (has_more_out) *has_more_out = false;
    if (next_before_seq_out) *next_before_seq_out = 0;
    if (!arr || !s_mutex) return;
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(200)) != pdTRUE) return;

    size_t emitted = 0;
    size_t used = 0;
    bool has_more = false;
    uint32_t last_seq = 0;

    // Emit newest first
    for (size_t i = 0; i < s_count; ++i) {
        size_t idx = (s_head + MAX_AUDIT_ENTRIES - 1 - i) % MAX_AUDIT_ENTRIES;
        const AuditEntry& e = s_ring[idx];
        if (before_seq > 0 && e.seq >= before_seq) continue;
        if (emitted >= max_items) {
            has_more = true;
            break;
        }
        cJSON* obj = create_entry_json(e);
        if (!obj) break;
        if (max_json_bytes != SIZE_MAX) {
            char* tmp = cJSON_PrintUnformatted(obj);
            if (!tmp) {
                cJSON_Delete(obj);
                break;
            }
            size_t item_len = strlen(tmp);
            cJSON_free(tmp);
            size_t add_bytes = item_len + (emitted > 0 ? 1 : 0);
            if (emitted > 0 && used + add_bytes > max_json_bytes) {
                cJSON_Delete(obj);
                has_more = true;
                break;
            }
            used += add_bytes;
        }
        cJSON_AddItemToArray(arr, obj);
        emitted++;
        last_seq = e.seq;
    }

    if (has_more_out) *has_more_out = has_more;
    if (next_before_seq_out) *next_before_seq_out = has_more ? last_seq : 0;

    xSemaphoreGive(s_mutex);
}

void print_all() {
    if (!s_mutex) return;
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(200)) != pdTRUE) return;

    printf("Audit logs (%u/%u, newest first):\r\n",
           static_cast<unsigned>(s_count), static_cast<unsigned>(MAX_AUDIT_ENTRIES));
    for (size_t i = 0; i < s_count; ++i) {
        size_t idx = (s_head + MAX_AUDIT_ENTRIES - 1 - i) % MAX_AUDIT_ENTRIES;
        const AuditEntry& e = s_ring[idx];
        printf("  #%lu [%lus] %-4s ch=%u actor=%-12s action=%-14s %s\r\n",
               static_cast<unsigned long>(e.seq),
               static_cast<unsigned long>(e.uptime_s),
               source_to_str(static_cast<SourceType>(e.source)),
               e.ch, e.actor, e.action, e.detail);
    }

    xSemaphoreGive(s_mutex);
}

bool get_last_summary(char* actor_out, size_t actor_len,
                      uint8_t* ch_out, char* action_out, size_t action_len) {
    if (!s_mutex) return false;
    if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(100)) != pdTRUE) return false;
    bool ok = (s_count > 0);
    if (ok) {
        size_t idx = (s_head + MAX_AUDIT_ENTRIES - 1) % MAX_AUDIT_ENTRIES;
        const AuditEntry& e = s_ring[idx];
        if (actor_out && actor_len > 0) strncpy(actor_out, e.actor, actor_len - 1), actor_out[actor_len - 1] = '\0';
        if (ch_out) *ch_out = e.ch;
        if (action_out && action_len > 0) strncpy(action_out, e.action, action_len - 1), action_out[action_len - 1] = '\0';
    }
    xSemaphoreGive(s_mutex);
    return ok;
}

}  // namespace AuditLog
