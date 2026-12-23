#pragma once

#include "app_types.h"
#include "cJSON.h"

namespace AuditLog {

void init();
void add(SourceType src, uint8_t ch, uint8_t slot_id,
         const char* actor, const char* action, const char* detail = "");
void clear();
size_t count();
void append_json(cJSON* arr, size_t max_items = 64);
void append_json_paged(cJSON* arr, size_t max_items, uint32_t before_seq, size_t max_json_bytes,
                       bool* has_more_out, uint32_t* next_before_seq_out);
void print_all();
bool get_last_summary(char* actor_out, size_t actor_len,
                      uint8_t* ch_out, char* action_out, size_t action_len);

}  // namespace AuditLog
