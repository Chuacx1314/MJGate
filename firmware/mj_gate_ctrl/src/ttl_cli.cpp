#include "ttl_cli.h"
#include "audit_log.h"
#include "ble_service.h"
#include "cmd_dispatcher.h"
#include "config_defaults.h"
#include "crypto_auth.h"
#include "key_store.h"
#include "mqtt_ha.h"
#include "net_manager.h"
#include "ota_manager.h"
#include "peripherals.h"
#include "relay_engine.h"
#include "driver/uart.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <cctype>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace TtlCli {

namespace {

constexpr uart_port_t kUart = UART_NUM_0;
constexpr size_t kLineCap = 192;

void print_prompt() {
    printf("\r\nmjgate> ");
    fflush(stdout);
}

bool is_ttl_locked() {
    return KeyStore::get_periph_config().ttl_locked != 0;
}

bool guard_unlocked() {
    if (is_ttl_locked()) {
        printf("ERROR: TTL CLI is locked. Unlock via Admin App (periph_set ttl_locked=false) or hold K2 10s.\r\n");
        return false;
    }
    return true;
}

void cmd_help() {
    printf("MJGate v%s TTL Lab Control Commands:\r\n", MJGATE_FW_VERSION);
    printf("  help\r\n");
    printf("  net status | wifi <ssid> [pass] | wifi on|off\r\n");
    printf("  net ap on|off|auto | ap always on|off | ap set <ssid> <pass>\r\n");
    printf("  net ble set <name> | ble reset\r\n");
    printf("  net static <ip> <gw> <mask> [dns] | dhcp\r\n");
    printf("  relay status | trigger <1|2> | set <1|2> <on|off> | off\r\n");
    printf("  relay mode <1|2> <INCHING|LATCH|HOLD|INTERLOCK|LINKAGE|COUNTDOWN> [ms_or_sec]\r\n");
    printf("  pair open [sec] | close | status | pin\r\n");
    printf("  keys list | del <id> | wipe\r\n");
    printf("  mqtt status | set <host> <port> [user] [pass] | on | off | pub\r\n");
    printf("  ota status | confirm\r\n");
    printf("  logs | btn lock on|off | led demo\r\n");
    printf("  ttl status | ttl lock on | selftest | factory reset | reboot\r\n");
}

void handle_line(char* line) {
    char* argv[12];
    int argc = 0;
    char* tok = strtok(line, " \t");
    while (tok && argc < 12) {
        argv[argc++] = tok;
        tok = strtok(nullptr, " \t");
    }
    if (argc == 0) return;

    if (strcasecmp(argv[0], "help") == 0 || strcmp(argv[0], "?") == 0) {
        cmd_help();
    } else if (strcasecmp(argv[0], "selftest") == 0) {
        CryptoAuth::run_selftest(true);
    } else if (strcasecmp(argv[0], "logs") == 0) {
        AuditLog::print_all();
    } else if (strcasecmp(argv[0], "net") == 0) {
        if (argc < 2 || strcasecmp(argv[1], "status") == 0) {
            NetManager::print_status();
            return;
        }
        if (!guard_unlocked()) return;
        if (strcasecmp(argv[1], "wifi") == 0 && argc >= 3) {
            if (argc == 3 && strcasecmp(argv[2], "on") == 0) {
                NetManager::set_wifi_enabled(true);
                printf("Wi-Fi STA enabled.\r\n");
            } else if (argc == 3 && strcasecmp(argv[2], "off") == 0) {
                NetManager::set_wifi_enabled(false);
                printf("Wi-Fi STA disabled (failover to SoftAP).\r\n");
            } else {
                const char* pass = (argc >= 4) ? argv[3] : "";
                if (NetManager::set_sta_credentials(argv[2], pass)) {
                    printf("Wi-Fi STA updated: ssid='%s' (connecting...)\r\n", argv[2]);
                } else {
                    printf("Invalid SSID/password.\r\n");
                }
            }
        } else if (strcasecmp(argv[1], "ap") == 0 && argc >= 3) {
            if (strcasecmp(argv[2], "on") == 0) {
                NetManager::set_ap_manual(true);
                printf("SoftAP forced ON.\r\n");
            } else if (strcasecmp(argv[2], "off") == 0) {
                NetManager::set_ap_manual(false);
                printf("SoftAP forced OFF.\r\n");
            } else if (strcasecmp(argv[2], "auto") == 0) {
                NetManager::set_ap_auto();
                printf("SoftAP returned to AUTO failover.\r\n");
            } else if (strcasecmp(argv[2], "always") == 0 && argc >= 4) {
                bool on = (strcasecmp(argv[3], "on") == 0 || strcmp(argv[3], "1") == 0);
                NetManager::set_ap_always_on(on);
                printf("SoftAP always_on=%s.\r\n", on ? "ON" : "OFF");
            } else if (strcasecmp(argv[2], "set") == 0 && argc >= 5) {
                if (NetManager::set_ap_credentials(argv[3], argv[4])) {
                    printf("SoftAP updated: ssid='%s'.\r\n", argv[3]);
                } else {
                    printf("Invalid SoftAP credentials (WPA2 pass min 8 chars).\r\n");
                }
            } else {
                printf("Usage: net ap on|off|auto | ap always on|off | ap set <ssid> <pass>\r\n");
            }
        } else if (strcasecmp(argv[1], "ble") == 0 && argc >= 3) {
            if (strcasecmp(argv[2], "reset") == 0) {
                if (KeyStore::save_ble_name("")) {
                    char bn[BLE_NAME_MAX_BYTES + 1];
                    KeyStore::get_ble_name(bn);
                    BleService::apply_name(bn);
                    printf("BLE name reset to default: '%s'.\r\n", bn);
                } else {
                    printf("Failed to reset BLE name.\r\n");
                }
            } else if (strcasecmp(argv[2], "set") == 0 && argc >= 4) {
                if (KeyStore::save_ble_name(argv[3])) {
                    BleService::apply_name(argv[3]);
                    printf("BLE name updated: '%s' (applied immediately).\r\n", argv[3]);
                } else {
                    printf("Invalid BLE name (max %u UTF-8 bytes, no control chars).\r\n",
                           static_cast<unsigned>(BLE_NAME_MAX_BYTES));
                }
            } else {
                printf("Usage: net ble set <name> | net ble reset\r\n");
            }
        } else if (strcasecmp(argv[1], "static") == 0 && argc >= 5) {
            const char* dns = (argc >= 6) ? argv[5] : argv[3];
            NetManager::set_static_ip(argv[2], argv[3], argv[4], dns);
            printf("Static IP set: %s gw=%s mask=%s dns=%s\r\n", argv[2], argv[3], argv[4], dns);
        } else if (strcasecmp(argv[1], "dhcp") == 0) {
            NetManager::set_dhcp();
            printf("Switched to DHCP.\r\n");
        } else {
            printf("Unknown net subcommand.\r\n");
        }
    } else if (strcasecmp(argv[0], "relay") == 0) {
        if (argc < 2 || strcasecmp(argv[1], "status") == 0) {
            RelayEngine::print_status();
            return;
        }
        if (!guard_unlocked()) return;
        const char* err = nullptr;
        if (strcasecmp(argv[1], "off") == 0) {
            RelayEngine::force_all_off(SourceType::TTL, "ttl");
            printf("All relays OFF.\r\n");
        } else if (strcasecmp(argv[1], "trigger") == 0 && argc >= 3) {
            uint8_t ch = static_cast<uint8_t>(atoi(argv[2]));
            printf("trigger CH%u -> %s (%s)\r\n", ch,
                   RelayEngine::trigger(ch, SourceType::TTL, 0xFF, "ttl", &err) ? "OK" : "FAIL",
                   err ? err : "done");
        } else if (strcasecmp(argv[1], "set") == 0 && argc >= 4) {
            uint8_t ch = static_cast<uint8_t>(atoi(argv[2]));
            bool on = (strcasecmp(argv[3], "on") == 0 || strcmp(argv[3], "1") == 0);
            printf("set CH%u %s -> %s\r\n", ch, on ? "ON" : "OFF",
                   RelayEngine::set_state(ch, on, SourceType::TTL, 0xFF, "ttl", &err) ? "OK" : "FAIL");
        } else if (strcasecmp(argv[1], "mode") == 0 && argc >= 4) {
            int ch = atoi(argv[2]);
            RelayMode m;
            if (ch < 1 || ch > 2 || !parse_relay_mode(argv[3], &m)) {
                printf("Usage: relay mode <1|2> <INCHING|LATCH|HOLD|INTERLOCK|LINKAGE|COUNTDOWN> [ms_or_sec]\r\n");
                return;
            }
            RelayAllConfig cfg = KeyStore::get_relay_config();
            cfg.ch[ch - 1].mode = static_cast<uint8_t>(m);
            if (argc >= 5) {
                uint32_t val = static_cast<uint32_t>(strtoul(argv[4], nullptr, 10));
                if (m == RelayMode::INCHING) cfg.ch[ch - 1].inching_ms = val;
                else if (m == RelayMode::COUNTDOWN) cfg.ch[ch - 1].countdown_sec = val;
                else if (m == RelayMode::INTERLOCK) cfg.ch[ch - 1].interlock_dead_ms = val;
                else if (m == RelayMode::LATCH) cfg.ch[ch - 1].max_on_sec = val;
            }
            KeyStore::save_relay_config(cfg);
            RelayEngine::apply_config_update(cfg);
            printf("CH%d mode set to %s.\r\n", ch, relay_mode_to_str(m));
        } else {
            printf("Unknown relay subcommand.\r\n");
        }
    } else if (strcasecmp(argv[0], "pair") == 0) {
        if (argc < 2 || strcasecmp(argv[1], "status") == 0) {
            printf("Pair window: %s (%lus remain) | Slot 0 bound: %s\r\n",
                   CmdDispatcher::is_pair_open() ? "OPEN" : "CLOSED",
                   static_cast<unsigned long>(CmdDispatcher::pair_remaining_sec()),
                   KeyStore::is_slot0_bound() ? "YES" : "NO");
            return;
        }
        if (!guard_unlocked()) return;
        if (strcasecmp(argv[1], "open") == 0) {
            uint32_t sec = (argc >= 3) ? static_cast<uint32_t>(atoi(argv[2])) : PAIR_WINDOW_DEFAULT_SEC;
            CmdDispatcher::open_pair_window(sec);
            BleService::refresh_adv_flags();
            printf("Pair window OPEN for %lu s (SoftAP held ON).\r\n", static_cast<unsigned long>(sec));
        } else if (strcasecmp(argv[1], "close") == 0) {
            CmdDispatcher::close_pair_window();
            BleService::refresh_adv_flags();
            printf("Pair window CLOSED.\r\n");
        } else if (strcasecmp(argv[1], "pin") == 0) {
            PeriphConfig p = KeyStore::get_periph_config();
            printf("Setup PIN: %s\r\n", p.setup_pin);
        }
    } else if (strcasecmp(argv[0], "keys") == 0) {
        if (argc < 2 || strcasecmp(argv[1], "list") == 0) {
            printf("Key slots used: %u/%u\r\n", KeyStore::used_slot_count(), MAX_KEY_SLOTS);
            for (uint8_t i = 0; i < MAX_KEY_SLOTS; ++i) {
                KeySlot s;
                if (!KeyStore::get_slot(i, &s)) continue;
                printf("  Slot %2u: role=%-5s name=%-14s ctr=%lu uses=%lu\r\n",
                       i, role_to_str(static_cast<KeyRole>(s.role)), s.name,
                       static_cast<unsigned long>(s.last_counter),
                       static_cast<unsigned long>(s.use_count));
            }
            return;
        }
        if (!guard_unlocked()) return;
        if (strcasecmp(argv[1], "del") == 0 && argc >= 3) {
            uint8_t id = static_cast<uint8_t>(atoi(argv[2]));
            KeyStore::delete_slot(id);
            printf("Deleted slot %u.\r\n", id);
        } else if (strcasecmp(argv[1], "wipe") == 0) {
            KeyStore::wipe_all_keys();
            printf("All key slots wiped.\r\n");
        }
    } else if (strcasecmp(argv[0], "mqtt") == 0) {
        if (argc < 2 || strcasecmp(argv[1], "status") == 0) {
            MqttHa::print_status();
            return;
        }
        if (!guard_unlocked()) return;
        if (strcasecmp(argv[1], "set") == 0 && argc >= 4) {
            MqttConfig cfg = KeyStore::get_mqtt_config();
            strncpy(cfg.host, argv[2], sizeof(cfg.host) - 1);
            cfg.port = static_cast<uint16_t>(atoi(argv[3]));
            if (argc >= 5) strncpy(cfg.user, argv[4], sizeof(cfg.user) - 1);
            if (argc >= 6) strncpy(cfg.pass, argv[5], sizeof(cfg.pass) - 1);
            cfg.enabled = 1;
            KeyStore::save_mqtt_config(cfg);
            MqttHa::apply_config_update(cfg);
            printf("MQTT updated: %s:%u (enabled)\r\n", cfg.host, cfg.port);
        } else if (strcasecmp(argv[1], "on") == 0) {
            MqttConfig cfg = KeyStore::get_mqtt_config();
            cfg.enabled = 1;
            KeyStore::save_mqtt_config(cfg);
            MqttHa::apply_config_update(cfg);
            printf("MQTT enabled.\r\n");
        } else if (strcasecmp(argv[1], "off") == 0) {
            MqttConfig cfg = KeyStore::get_mqtt_config();
            cfg.enabled = 0;
            KeyStore::save_mqtt_config(cfg);
            MqttHa::apply_config_update(cfg);
            printf("MQTT disabled.\r\n");
        } else if (strcasecmp(argv[1], "pub") == 0) {
            MqttHa::publish_telemetry();
            printf("Telemetry published.\r\n");
        }
    } else if (strcasecmp(argv[0], "ota") == 0) {
        if (argc < 2 || strcasecmp(argv[1], "status") == 0) {
            OtaManager::print_status();
        } else if (strcasecmp(argv[1], "confirm") == 0) {
            printf("confirm_valid -> %s\r\n", OtaManager::confirm_valid() ? "OK" : "FAIL");
        }
    } else if (strcasecmp(argv[0], "led") == 0 && argc >= 2 && strcasecmp(argv[1], "demo") == 0) {
        if (!guard_unlocked()) return;
        Peripherals::start_led_demo();
        printf("LED demo started (%lu ms, non-blocking).\r\n",
               static_cast<unsigned long>(Peripherals::LED_DEMO_DURATION_MS));
    } else if (strcasecmp(argv[0], "btn") == 0 && argc >= 4 && strcasecmp(argv[1], "lock") == 0) {
        if (!guard_unlocked()) return;
        PeriphConfig p = KeyStore::get_periph_config();
        p.button_lock = (strcasecmp(argv[3], "on") == 0 || strcmp(argv[3], "1") == 0) ? 1 : 0;
        KeyStore::save_periph_config(p);
        printf("button_lock=%s\r\n", p.button_lock ? "ON" : "OFF");
    } else if (strcasecmp(argv[0], "ttl") == 0) {
        if (argc < 2 || strcasecmp(argv[1], "status") == 0) {
            printf("TTL CLI locked: %s\r\n", is_ttl_locked() ? "YES" : "NO");
        } else if (argc >= 3 && strcasecmp(argv[1], "lock") == 0 && strcasecmp(argv[2], "on") == 0) {
            PeriphConfig p = KeyStore::get_periph_config();
            p.ttl_locked = 1;
            KeyStore::save_periph_config(p);
            printf("TTL CLI is now LOCKED. Unlock via Admin App or hold K2 10s.\r\n");
        }
    } else if (strcasecmp(argv[0], "factory") == 0 && argc >= 2 && strcasecmp(argv[1], "reset") == 0) {
        if (!guard_unlocked()) return;
        printf("Factory resetting and rebooting...\r\n");
        KeyStore::factory_reset();
        OtaManager::schedule_reboot(400);
    } else if (strcasecmp(argv[0], "reboot") == 0) {
        if (!guard_unlocked()) return;
        printf("Rebooting...\r\n");
        OtaManager::schedule_reboot(300);
    } else {
        printf("Unknown command '%s'. Type 'help'.\r\n", argv[0]);
    }
}

void cli_task(void*) {
    char buf[kLineCap];
    size_t len = 0;
    uint8_t ch = 0;

    print_prompt();
    for (;;) {
        int n = uart_read_bytes(kUart, &ch, 1, pdMS_TO_TICKS(50));
        if (n <= 0) continue;

        if (ch == '\r' || ch == '\n') {
            if (len > 0) {
                buf[len] = '\0';
                printf("\r\n");
                handle_line(buf);
                len = 0;
                print_prompt();
            } else {
                printf("\r\n");
                print_prompt();
            }
        } else if (ch == '\b' || ch == 0x7F) {
            if (len > 0) {
                len--;
                printf("\b \b");
                fflush(stdout);
            }
        } else if (ch >= 0x20 && ch < 0x7F) {
            if (len < kLineCap - 1) {
                buf[len++] = static_cast<char>(ch);
                putchar(ch);
                fflush(stdout);
            }
        }
    }
}

}  // namespace

void init() {
    uart_driver_install(kUart, 1024, 0, 0, nullptr, 0);
    xTaskCreate(cli_task, "ttl_cli", 6144, nullptr, 2, nullptr);
}

}  // namespace TtlCli
