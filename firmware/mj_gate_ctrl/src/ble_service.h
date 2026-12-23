#pragma once

#include <cstdint>

namespace BleService {

void init();
void refresh_adv_flags();  // Updates scan response status byte (Wi-Fi/AP/Pair/Relay/Lockout)
void apply_name(const char* name);  // Updates GAP device name & restarts advertising if active
bool is_connected();

}  // namespace BleService
