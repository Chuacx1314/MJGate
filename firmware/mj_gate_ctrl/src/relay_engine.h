#pragma once

#include "app_types.h"

namespace RelayEngine {

// MUST be called as the very first line of app_main() before any delay/init!
void early_safe_init();

void init();
void apply_power_on_policy();
void apply_config_update(const RelayAllConfig& cfg);

// Commands (ch is 1 or 2)
bool trigger(uint8_t ch, SourceType src, uint8_t slot_id, const char* actor, const char** err_out = nullptr);
bool set_state(uint8_t ch, bool on, SourceType src, uint8_t slot_id, const char* actor, const char** err_out = nullptr);
bool hold_start(uint8_t ch, SourceType src, uint8_t slot_id, const char* actor, const char** err_out = nullptr);
bool hold_ping(uint8_t ch, uint8_t slot_id, const char** err_out = nullptr);
bool hold_stop(uint8_t ch, SourceType src, uint8_t slot_id, const char* actor);
bool start_countdown(uint8_t ch, uint32_t seconds, SourceType src, uint8_t slot_id, const char* actor, const char** err_out = nullptr);
void force_all_off(SourceType src, const char* actor);

// State queries
bool is_on(uint8_t ch);
bool is_holding(uint8_t ch);
uint32_t remaining_ms(uint8_t ch);
void print_status();

// Callback when relay state changes (for MQTT / LED updates)
using StateChangeCb = void (*)(uint8_t ch, bool on);
void set_state_change_callback(StateChangeCb cb);

}  // namespace RelayEngine
