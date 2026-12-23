#pragma once

#include "app_types.h"

namespace MqttHa {

void init();
void apply_config_update(const MqttConfig& cfg);
void on_sta_state_changed(bool connected);
void on_relay_state_changed(uint8_t ch, bool on);
void publish_telemetry();
void publish_alert(const char* alert_msg);
bool is_connected();
void print_status();

}  // namespace MqttHa
