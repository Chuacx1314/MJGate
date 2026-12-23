#include "relay_engine.h"
#include "audit_log.h"
#include "board_pins.h"
#include "config_defaults.h"
#include "key_store.h"
#include "driver/gpio.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include <cstdio>
#include <cstring>

namespace RelayEngine {

namespace {

struct ChannelRuntime {
    bool is_on;
    bool holding;
    uint8_t hold_slot;
    int64_t off_at_us;            // 0 = no auto-off
    int64_t on_since_us;
    int64_t last_hold_ping_us;
    int64_t cooldown_until_us;
    int64_t pending_on_at_us;     // For interlock deadtime / linkage delay
    uint32_t pending_off_ms;      // Optional auto-off duration when pending_on fires
    SourceType pending_src;
    char pending_actor[24];
};

SemaphoreHandle_t s_mutex = nullptr;
ChannelRuntime s_rt[2];
RelayAllConfig s_cfg;
StateChangeCb s_cb = nullptr;

int64_t now_us() { return esp_timer_get_time(); }

gpio_num_t pin_for_ch(uint8_t ch) {
    return (ch == 1) ? RELAY1_PIN : RELAY2_PIN;
}

void write_hw(uint8_t ch, bool on) {
    gpio_set_level(pin_for_ch(ch), relay_level(on));
}

void set_hw_locked(int idx, bool on, bool persist_latch = false) {
    uint8_t ch = static_cast<uint8_t>(idx + 1);
    bool changed = (s_rt[idx].is_on != on);
    s_rt[idx].is_on = on;
    write_hw(ch, on);
    if (on) {
        s_rt[idx].on_since_us = now_us();
    } else {
        s_rt[idx].on_since_us = 0;
        s_rt[idx].off_at_us = 0;
        s_rt[idx].holding = false;
        s_rt[idx].last_hold_ping_us = 0;
    }
    if (persist_latch && s_cfg.ch[idx].mode == static_cast<uint8_t>(RelayMode::LATCH)) {
        if (s_cfg.ch[idx].last_latch_state != (on ? 1 : 0)) {
            s_cfg.ch[idx].last_latch_state = on ? 1 : 0;
            KeyStore::save_relay_config(s_cfg);
        }
    }
    if (changed && s_cb) {
        s_cb(ch, on);
    }
}

void schedule_linkage_locked(uint8_t src_ch, const char* actor) {
    if (!s_cfg.linkage.enabled) return;
    if (s_cfg.linkage.trigger_ch != src_ch) return;
    uint8_t dst_ch = s_cfg.linkage.target_ch;
    if (dst_ch < 1 || dst_ch > 2 || dst_ch == src_ch) return;
    int dst = dst_ch - 1;
    int64_t now = now_us();
    s_rt[dst].pending_on_at_us = now + static_cast<int64_t>(s_cfg.linkage.delay_ms) * 1000LL;
    if (s_cfg.linkage.target_off_sec > 0) {
        s_rt[dst].pending_off_ms = s_cfg.linkage.target_off_sec * 1000U;
    } else if (s_cfg.ch[dst].mode == static_cast<uint8_t>(RelayMode::INCHING)) {
        s_rt[dst].pending_off_ms = s_cfg.ch[dst].inching_ms;
    } else if (s_cfg.ch[dst].mode == static_cast<uint8_t>(RelayMode::COUNTDOWN)) {
        s_rt[dst].pending_off_ms = s_cfg.ch[dst].countdown_sec * 1000U;
    } else {
        s_rt[dst].pending_off_ms = 0;
    }
    s_rt[dst].pending_src = SourceType::LINK;
    strncpy(s_rt[dst].pending_actor, actor ? actor : "linkage", sizeof(s_rt[dst].pending_actor) - 1);
}

void safety_task(void*) {
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(20));
        if (!s_mutex) continue;
        if (xSemaphoreTake(s_mutex, pdMS_TO_TICKS(50)) != pdTRUE) continue;

        int64_t now = now_us();
        for (int i = 0; i < 2; ++i) {
            uint8_t ch = static_cast<uint8_t>(i + 1);
            // 1. Hold deadman watchdog
            if (s_rt[i].holding && s_rt[i].is_on) {
                if (now - s_rt[i].last_hold_ping_us >= static_cast<int64_t>(DEADMAN_TIMEOUT_MS) * 1000LL) {
                    set_hw_locked(i, false, false);
                    AuditLog::add(SourceType::SYS, ch, 0xFF, "deadman", "HOLD_TIMEOUT");
                }
            }

            // 2. Auto-off timer (INCHING / COUNTDOWN / linkage duration)
            if (s_rt[i].is_on && s_rt[i].off_at_us > 0 && now >= s_rt[i].off_at_us) {
                set_hw_locked(i, false, false);
                if (s_cfg.ch[i].cooldown_ms > 0) {
                    s_rt[i].cooldown_until_us = now + static_cast<int64_t>(s_cfg.ch[i].cooldown_ms) * 1000LL;
                }
            }

            // 3. LATCH max_on_sec protection
            if (s_rt[i].is_on && s_cfg.ch[i].mode == static_cast<uint8_t>(RelayMode::LATCH) &&
                s_cfg.ch[i].max_on_sec > 0 && s_rt[i].on_since_us > 0) {
                if (now - s_rt[i].on_since_us >= static_cast<int64_t>(s_cfg.ch[i].max_on_sec) * 1000000LL) {
                    set_hw_locked(i, false, true);
                    AuditLog::add(SourceType::SYS, ch, 0xFF, "safety", "MAX_ON_OFF");
                }
            }

            // 4. Pending delayed ON (INTERLOCK deadtime / LINKAGE delay)
            if (s_rt[i].pending_on_at_us > 0 && now >= s_rt[i].pending_on_at_us) {
                uint32_t off_ms = s_rt[i].pending_off_ms;
                SourceType psrc = s_rt[i].pending_src;
                char pactor[24];
                memcpy(pactor, s_rt[i].pending_actor, sizeof(pactor));
                s_rt[i].pending_on_at_us = 0;
                s_rt[i].pending_off_ms = 0;

                set_hw_locked(i, true, true);
                if (off_ms > 0) {
                    s_rt[i].off_at_us = now + static_cast<int64_t>(off_ms) * 1000LL;
                }
                AuditLog::add(psrc, ch, 0xFF, pactor, "ON");
            }
        }
        xSemaphoreGive(s_mutex);
    }
}

bool turn_on_with_interlock_locked(int idx, uint32_t auto_off_ms, SourceType src,
                                   uint8_t slot_id, const char* actor, bool allow_linkage) {
    uint8_t ch = static_cast<uint8_t>(idx + 1);
    int other = 1 - idx;
    int64_t now = now_us();

    bool need_deadtime = false;
    uint32_t dead_ms = 0;
    if (s_cfg.ch[idx].mode == static_cast<uint8_t>(RelayMode::INTERLOCK) ||
        s_cfg.ch[other].mode == static_cast<uint8_t>(RelayMode::INTERLOCK)) {
        dead_ms = s_cfg.ch[idx].interlock_dead_ms;
        if (dead_ms < 50) dead_ms = 50;
        if (s_rt[other].is_on || s_rt[other].pending_on_at_us > 0) {
            s_rt[other].pending_on_at_us = 0;
            set_hw_locked(other, false, true);
            AuditLog::add(SourceType::SYS, static_cast<uint8_t>(other + 1), 0xFF, "interlock", "FORCE_OFF");
            need_deadtime = true;
        }
    }

    if (need_deadtime) {
        s_rt[idx].pending_on_at_us = now + static_cast<int64_t>(dead_ms) * 1000LL;
        s_rt[idx].pending_off_ms = auto_off_ms;
        s_rt[idx].pending_src = src;
        strncpy(s_rt[idx].pending_actor, actor ? actor : "-", sizeof(s_rt[idx].pending_actor) - 1);
    } else {
        set_hw_locked(idx, true, true);
        s_rt[idx].off_at_us = (auto_off_ms > 0) ? (now + static_cast<int64_t>(auto_off_ms) * 1000LL) : 0;
        AuditLog::add(src, ch, slot_id, actor, auto_off_ms > 0 ? "PULSE" : "ON");
    }

    if (allow_linkage) {
        schedule_linkage_locked(ch, actor);
    }
    return true;
}

}  // namespace

void early_safe_init() {
    // Pre-load OFF level before enabling output driver so relays never glitch at boot
    gpio_set_level(RELAY1_PIN, relay_level(false));
    gpio_set_level(RELAY2_PIN, relay_level(false));
    gpio_config_t io = {};
    io.pin_bit_mask = (1ULL << RELAY1_PIN) | (1ULL << RELAY2_PIN);
    io.mode = GPIO_MODE_OUTPUT;
    io.pull_up_en = GPIO_PULLUP_DISABLE;
    io.pull_down_en = GPIO_PULLDOWN_DISABLE;
    io.intr_type = GPIO_INTR_DISABLE;
    gpio_config(&io);
    gpio_set_level(RELAY1_PIN, relay_level(false));
    gpio_set_level(RELAY2_PIN, relay_level(false));
}

void init() {
    if (!s_mutex) s_mutex = xSemaphoreCreateMutex();
    memset(s_rt, 0, sizeof(s_rt));
    s_cfg = KeyStore::get_relay_config();
    xTaskCreate(safety_task, "relay_safe", 3072, nullptr, 6, nullptr);
}

void apply_power_on_policy() {
    if (!s_mutex) return;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    for (int i = 0; i < 2; ++i) {
        bool turn_on = false;
        if (s_cfg.ch[i].mode == static_cast<uint8_t>(RelayMode::LATCH)) {
            if (s_cfg.ch[i].power_on_policy == static_cast<uint8_t>(PowerOnPolicy::FORCE_ON)) {
                turn_on = true;
            } else if (s_cfg.ch[i].power_on_policy == static_cast<uint8_t>(PowerOnPolicy::RESTORE)) {
                turn_on = (s_cfg.ch[i].last_latch_state != 0);
            }
        }
        set_hw_locked(i, turn_on, false);
    }
    xSemaphoreGive(s_mutex);
}

void apply_config_update(const RelayAllConfig& cfg) {
    if (!s_mutex) return;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_cfg = cfg;
    xSemaphoreGive(s_mutex);
}

void set_state_change_callback(StateChangeCb cb) { s_cb = cb; }

bool trigger(uint8_t ch, SourceType src, uint8_t slot_id, const char* actor, const char** err_out) {
    if (ch < 1 || ch > 2) { if (err_out) *err_out = ERR_BAD_PARAM; return false; }
    int idx = ch - 1;
    xSemaphoreTake(s_mutex, portMAX_DELAY);

    int64_t now = now_us();
    RelayMode mode = static_cast<RelayMode>(s_cfg.ch[idx].mode);

    if (mode == RelayMode::INCHING || mode == RelayMode::LINKAGE) {
        if (s_rt[idx].is_on || s_rt[idx].pending_on_at_us > 0 || now < s_rt[idx].cooldown_until_us) {
            xSemaphoreGive(s_mutex);
            if (err_out) *err_out = ERR_COOLDOWN;
            return false;
        }
        uint32_t ms = s_cfg.ch[idx].inching_ms;
        if (ms < 100) ms = 100;
        if (ms > 60000) ms = 60000;
        turn_on_with_interlock_locked(idx, ms, src, slot_id, actor, true);
    } else if (mode == RelayMode::LATCH || mode == RelayMode::INTERLOCK) {
        if (s_rt[idx].is_on) {
            set_hw_locked(idx, false, true);
            AuditLog::add(src, ch, slot_id, actor, "OFF");
        } else {
            turn_on_with_interlock_locked(idx, 0, src, slot_id, actor, true);
        }
    } else if (mode == RelayMode::COUNTDOWN) {
        uint32_t sec = s_cfg.ch[idx].countdown_sec;
        if (sec < 1) sec = 1;
        turn_on_with_interlock_locked(idx, sec * 1000U, src, slot_id, actor, true);
    } else if (mode == RelayMode::MOMENTARY_HOLD) {
        // Fallback single trigger pulses 500ms if hold_start isn't used
        if (now < s_rt[idx].cooldown_until_us) {
            xSemaphoreGive(s_mutex);
            if (err_out) *err_out = ERR_COOLDOWN;
            return false;
        }
        turn_on_with_interlock_locked(idx, 500, src, slot_id, actor, false);
    }

    xSemaphoreGive(s_mutex);
    return true;
}

bool set_state(uint8_t ch, bool on, SourceType src, uint8_t slot_id, const char* actor, const char** err_out) {
    if (ch < 1 || ch > 2) { if (err_out) *err_out = ERR_BAD_PARAM; return false; }
    int idx = ch - 1;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    if (!on) {
        s_rt[idx].pending_on_at_us = 0;
        set_hw_locked(idx, false, true);
        AuditLog::add(src, ch, slot_id, actor, "OFF");
    } else {
        RelayMode mode = static_cast<RelayMode>(s_cfg.ch[idx].mode);
        if (mode == RelayMode::INCHING || mode == RelayMode::LINKAGE) {
            if (now_us() < s_rt[idx].cooldown_until_us) {
                xSemaphoreGive(s_mutex);
                if (err_out) *err_out = ERR_COOLDOWN;
                return false;
            }
            turn_on_with_interlock_locked(idx, s_cfg.ch[idx].inching_ms, src, slot_id, actor, true);
        } else if (mode == RelayMode::COUNTDOWN) {
            turn_on_with_interlock_locked(idx, s_cfg.ch[idx].countdown_sec * 1000U, src, slot_id, actor, true);
        } else {
            turn_on_with_interlock_locked(idx, 0, src, slot_id, actor, true);
        }
    }
    xSemaphoreGive(s_mutex);
    return true;
}

bool hold_start(uint8_t ch, SourceType src, uint8_t slot_id, const char* actor, const char** err_out) {
    if (ch < 1 || ch > 2) { if (err_out) *err_out = ERR_BAD_PARAM; return false; }
    int idx = ch - 1;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    int64_t now = now_us();
    int other = 1 - idx;
    if (s_cfg.ch[idx].mode == static_cast<uint8_t>(RelayMode::INTERLOCK) ||
        s_cfg.ch[other].mode == static_cast<uint8_t>(RelayMode::INTERLOCK)) {
        if (s_rt[other].is_on) {
            set_hw_locked(other, false, true);
            AuditLog::add(SourceType::SYS, static_cast<uint8_t>(other + 1), 0xFF, "interlock", "FORCE_OFF");
        }
    }
    set_hw_locked(idx, true, false);
    s_rt[idx].holding = true;
    s_rt[idx].hold_slot = slot_id;
    s_rt[idx].off_at_us = 0;
    s_rt[idx].last_hold_ping_us = now;
    AuditLog::add(src, ch, slot_id, actor, "HOLD_START");
    xSemaphoreGive(s_mutex);
    return true;
}

bool hold_ping(uint8_t ch, uint8_t slot_id, const char** err_out) {
    if (ch < 1 || ch > 2) { if (err_out) *err_out = ERR_BAD_PARAM; return false; }
    int idx = ch - 1;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    if (!s_rt[idx].holding || !s_rt[idx].is_on || s_rt[idx].hold_slot != slot_id) {
        xSemaphoreGive(s_mutex);
        if (err_out) *err_out = ERR_BUSY;
        return false;
    }
    s_rt[idx].last_hold_ping_us = now_us();
    xSemaphoreGive(s_mutex);
    return true;
}

bool hold_stop(uint8_t ch, SourceType src, uint8_t slot_id, const char* actor) {
    if (ch < 1 || ch > 2) return false;
    int idx = ch - 1;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    if (s_rt[idx].is_on) {
        set_hw_locked(idx, false, false);
        AuditLog::add(src, ch, slot_id, actor, "HOLD_STOP");
    }
    s_rt[idx].holding = false;
    xSemaphoreGive(s_mutex);
    return true;
}

bool start_countdown(uint8_t ch, uint32_t seconds, SourceType src, uint8_t slot_id, const char* actor, const char** err_out) {
    if (ch < 1 || ch > 2 || seconds < 1 || seconds > 86400) {
        if (err_out) *err_out = ERR_BAD_PARAM;
        return false;
    }
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    turn_on_with_interlock_locked(ch - 1, seconds * 1000U, src, slot_id, actor, true);
    xSemaphoreGive(s_mutex);
    return true;
}

void force_all_off(SourceType src, const char* actor) {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    for (int i = 0; i < 2; ++i) {
        s_rt[i].pending_on_at_us = 0;
        set_hw_locked(i, false, true);
    }
    AuditLog::add(src, 0, 0xFF, actor, "ALL_OFF");
    xSemaphoreGive(s_mutex);
}

bool is_on(uint8_t ch) {
    if (ch < 1 || ch > 2 || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    bool v = s_rt[ch - 1].is_on;
    xSemaphoreGive(s_mutex);
    return v;
}

bool is_holding(uint8_t ch) {
    if (ch < 1 || ch > 2 || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    bool v = s_rt[ch - 1].holding;
    xSemaphoreGive(s_mutex);
    return v;
}

uint32_t remaining_ms(uint8_t ch) {
    if (ch < 1 || ch > 2 || !s_mutex) return 0;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    uint32_t rem = 0;
    if (s_rt[ch - 1].is_on && s_rt[ch - 1].off_at_us > 0) {
        int64_t d = s_rt[ch - 1].off_at_us - now_us();
        if (d > 0) rem = static_cast<uint32_t>(d / 1000LL);
    }
    xSemaphoreGive(s_mutex);
    return rem;
}

void print_status() {
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    for (int i = 0; i < 2; ++i) {
        const auto& c = s_cfg.ch[i];
        printf("  CH%d (%s, GPIO %d): state=%s mode=%s inch=%lums cool=%lums max_on=%lus ilock_dead=%lums cd=%lus pwr=%s\r\n",
               i + 1, c.label, static_cast<int>(pin_for_ch(i + 1)),
               s_rt[i].is_on ? (s_rt[i].holding ? "HOLD_ON" : "ON") : "OFF",
               relay_mode_to_str(static_cast<RelayMode>(c.mode)),
               static_cast<unsigned long>(c.inching_ms),
               static_cast<unsigned long>(c.cooldown_ms),
               static_cast<unsigned long>(c.max_on_sec),
               static_cast<unsigned long>(c.interlock_dead_ms),
               static_cast<unsigned long>(c.countdown_sec),
               power_policy_to_str(static_cast<PowerOnPolicy>(c.power_on_policy)));
    }
    printf("  Linkage: enabled=%s trig=CH%u -> target=CH%u delay=%lums target_off=%lus\r\n",
           s_cfg.linkage.enabled ? "YES" : "NO",
           s_cfg.linkage.trigger_ch, s_cfg.linkage.target_ch,
           static_cast<unsigned long>(s_cfg.linkage.delay_ms),
           static_cast<unsigned long>(s_cfg.linkage.target_off_sec));
    xSemaphoreGive(s_mutex);
}

}  // namespace RelayEngine
