#pragma once

#include "app_types.h"
#include "config_defaults.h"

namespace KeyStore {

bool init();
void get_device_mac(uint8_t mac_out[6]);
void get_device_id(char out[13]);     // Uppercase 12-hex MAC e.g. "844693E6F7E0"
void get_device_suffix(char out[5]);  // Last 4 uppercase hex e.g. "F7E0"

// Key slot operations (0..15)
bool is_slot_used(uint8_t slot_id);
bool is_slot0_bound();
bool get_slot(uint8_t slot_id, KeySlot* out);
bool set_slot(uint8_t slot_id, const KeySlot& slot);
bool update_slot_counter(uint8_t slot_id, uint32_t new_counter);
bool delete_slot(uint8_t slot_id);
bool rename_slot(uint8_t slot_id, const char* name);
int find_free_slot(uint8_t start_slot = 1);
uint8_t used_slot_count();
bool wipe_all_keys();

// Config accessors & persistence
RelayAllConfig get_relay_config();
bool save_relay_config(const RelayAllConfig& cfg);

NetConfig get_net_config();
bool save_net_config(const NetConfig& cfg);

// Independent BLE GAP / Scan Response name (stored separately in NVS so NetConfig stays OTA-compatible)
void get_ble_name(char out[BLE_NAME_MAX_BYTES + 1]);
bool save_ble_name(const char* name);  // "" resets to default MJGate-<suffix>

MqttConfig get_mqtt_config();
bool save_mqtt_config(const MqttConfig& cfg);

PeriphConfig get_periph_config();
bool save_periph_config(const PeriphConfig& cfg);

// Reset all keys + settings to factory defaults
bool factory_reset();

}  // namespace KeyStore
