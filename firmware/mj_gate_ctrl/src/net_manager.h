#pragma once

#include "app_types.h"

namespace NetManager {

void init();
void apply_config_update(const NetConfig& cfg);

// Status queries
bool is_sta_connected();
bool is_ap_active();
int8_t sta_rssi();
uint8_t ap_client_count();
void get_sta_ip(char out[16]);
void get_ap_ip(char out[16]);
const char* link_mode_str();  // "LAN" / "AP" / "LAN+AP" / "OFFLINE"

// Called when an authenticated SoftAP HTTP request occurs (prevents STA retry disruption)
void notify_ap_auth_traffic();

// Force SoftAP ON (e.g. pairing window opened by K1 long press or TTL)
void set_pairing_ap_hold(bool hold);

// TTL / manual lab controls
void set_wifi_enabled(bool en);
void set_ap_manual(bool on);      // Manual override ON or OFF (until reboot or ap auto)
void set_ap_auto();               // Return to automatic failover mode
void set_ap_always_on(bool on);
bool set_sta_credentials(const char* ssid, const char* pass);
bool set_ap_credentials(const char* ssid, const char* pass);
bool set_static_ip(const char* ip, const char* gw, const char* mask, const char* dns);
void set_dhcp();
void print_status();

// Callback when STA connects/disconnects (for MQTT reconnect etc.)
using StaEventCb = void (*)(bool connected);
void set_sta_event_callback(StaEventCb cb);

}  // namespace NetManager
