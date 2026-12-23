#include "peripherals.h"
#include "audit_log.h"
#include "ble_service.h"
#include "board_pins.h"
#include "cmd_dispatcher.h"
#include "config_defaults.h"
#include "crypto_auth.h"
#include "key_store.h"
#include "mqtt_ha.h"
#include "net_manager.h"
#include "ota_manager.h"
#include "relay_engine.h"
#include "driver/gpio.h"
#include "driver/ledc.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include <atomic>
#include <cmath>
#include <cstdint>

namespace Peripherals {

namespace {

constexpr const char* TAG = "periph";

// LEDC hardware PWM (10-bit, 1 kHz)
constexpr ledc_mode_t kLedcMode = LEDC_LOW_SPEED_MODE;
constexpr ledc_timer_t kLedcTimer = LEDC_TIMER_0;
constexpr ledc_timer_bit_t kLedcRes = LEDC_TIMER_10_BIT;
constexpr uint32_t kLedcMaxDuty = (1U << 10) - 1;  // 1023
constexpr ledc_channel_t kChLed1 = LEDC_CHANNEL_0;
constexpr ledc_channel_t kChLed2 = LEDC_CHANNEL_1;
constexpr ledc_channel_t kChStatus = LEDC_CHANNEL_2;

// Tunable visual brightness percentages (gamma-corrected before PWM duty)
constexpr float kStatusDimPct = 18.0f;         // ~3.2% linear duty (gentle dim glow for non-online states)
constexpr float kStatusOnlinePeakPct = 85.0f;  // ~72.3% linear duty (clear bright peak when breathing from 0% off)
constexpr uint32_t kBootAnimMs = 900;
constexpr float kTwoPi = 6.28318530718f;

std::atomic<int64_t> s_demo_start_ms{-1};
uint32_t s_last_duty[3] = {UINT32_MAX, UINT32_MAX, UINT32_MAX};

struct BtnState {
    gpio_num_t pin;
    bool pressed;
    int64_t press_start_us;
    bool long_fired;
};

int64_t now_us() { return esp_timer_get_time(); }

void init_unused_pin(gpio_num_t pin) {
    gpio_config_t io = {};
    io.pin_bit_mask = (1ULL << pin);
    io.mode = GPIO_MODE_INPUT;
    io.pull_up_en = GPIO_PULLUP_DISABLE;
    io.pull_down_en = GPIO_PULLDOWN_DISABLE;
    io.intr_type = GPIO_INTR_DISABLE;
    gpio_config(&io);
}

uint32_t pct_to_duty(float pct) {
    if (pct <= 0.0f) return 0;
    if (pct > 100.0f) pct = 100.0f;
    // Quadratic gamma curve matches logarithmic human brightness perception.
    // No artificial minimum duty floor: low fade tails must reach true 0 (fully OFF) on 102Ω blue LEDs.
    uint32_t d = static_cast<uint32_t>((pct * pct * static_cast<float>(kLedcMaxDuty)) / 10000.0f + 0.5f);
    if (d > kLedcMaxDuty) d = kLedcMaxDuty;
    return d;
}

void write_pwm(int idx, ledc_channel_t ch, float pct) {
    uint32_t duty = pct_to_duty(pct);
    if (s_last_duty[idx] == duty) return;
    s_last_duty[idx] = duty;
    ledc_set_duty(kLedcMode, ch, duty);
    ledc_update_duty(kLedcMode, ch);
}

float breath_wave(uint32_t phase_ms, uint32_t period_ms, float min_pct, float max_pct) {
    float t = static_cast<float>(phase_ms % period_ms) / static_cast<float>(period_ms);
    float w = 0.5f * (1.0f - cosf(kTwoPi * t));
    return min_pct + (max_pct - min_pct) * w;
}

float breath_with_dwell(uint32_t phase_ms, uint32_t active_ms, uint32_t dwell_off_ms, float peak_pct) {
    uint32_t period = active_ms + dwell_off_ms;
    uint32_t p = phase_ms % period;
    if (p >= active_ms) return 0.0f;
    float t = static_cast<float>(p) / static_cast<float>(active_ms);
    float w = 0.5f * (1.0f - cosf(kTwoPi * t));
    return peak_pct * w;
}

float pulse_window_pct(int64_t t_ms, int64_t start_ms, int64_t dur_ms, float peak_pct) {
    if (t_ms < start_ms || t_ms >= start_ms + dur_ms) return 0.0f;
    return breath_wave(static_cast<uint32_t>(t_ms - start_ms), static_cast<uint32_t>(dur_ms), 0.0f, peak_pct);
}

float step_slew(float current, float target, float dt_ms, float rise_ms, float fall_ms) {
    if (target > current) {
        float step = (100.0f * dt_ms) / rise_ms;
        return (current + step >= target) ? target : (current + step);
    }
    if (target < current) {
        float step = (100.0f * dt_ms) / fall_ms;
        return (current - step <= target) ? target : (current - step);
    }
    return current;
}

void init_led_pwm() {
    // Pre-drive OFF before attaching LEDC to prevent any brief power-on flash
    const gpio_num_t led_pins[3] = {LED_CH1_PIN, LED_CH2_PIN, LED_STATUS_PIN};
    for (gpio_num_t pin : led_pins) {
        gpio_set_level(pin, led_level(false));
        gpio_config_t io = {};
        io.pin_bit_mask = (1ULL << pin);
        io.mode = GPIO_MODE_OUTPUT;
        io.pull_up_en = GPIO_PULLUP_DISABLE;
        io.pull_down_en = GPIO_PULLDOWN_DISABLE;
        io.intr_type = GPIO_INTR_DISABLE;
        gpio_config(&io);
        gpio_set_level(pin, led_level(false));
    }

    ledc_timer_config_t tcfg = {};
    tcfg.speed_mode = kLedcMode;
    tcfg.duty_resolution = kLedcRes;
    tcfg.timer_num = kLedcTimer;
    tcfg.freq_hz = LED_PWM_FREQ_HZ;
    tcfg.clk_cfg = LEDC_AUTO_CLK;
    ESP_ERROR_CHECK(ledc_timer_config(&tcfg));

    const ledc_channel_t chs[3] = {kChLed1, kChLed2, kChStatus};
    for (int i = 0; i < 3; ++i) {
        ledc_channel_config_t ccfg = {};
        ccfg.gpio_num = led_pins[i];
        ccfg.speed_mode = kLedcMode;
        ccfg.channel = chs[i];
        ccfg.intr_type = LEDC_INTR_DISABLE;
        ccfg.timer_sel = kLedcTimer;
        ccfg.duty = 0;
        ccfg.hpoint = 0;
        ccfg.flags.output_invert = LED_ACTIVE_LOW ? 1 : 0;
        ESP_ERROR_CHECK(ledc_channel_config(&ccfg));
        s_last_duty[i] = 0;
    }
    ESP_LOGI(TAG, "LEDC PWM ready (%lu Hz, 10-bit): CH1=GPIO%d CH2=GPIO%d STATUS=GPIO%d",
             static_cast<unsigned long>(LED_PWM_FREQ_HZ),
             static_cast<int>(LED_CH1_PIN), static_cast<int>(LED_CH2_PIN), static_cast<int>(LED_STATUS_PIN));
}

float eval_status_pct(uint32_t ph_ms) {
    if (CryptoAuth::is_locked_out()) {
        return ((ph_ms / 100U) % 2U == 0U) ? 100.0f : 0.0f;            // Urgent fast blink: security lockout
    }
    if (CmdDispatcher::is_pair_open()) {
        return breath_wave(ph_ms, 800U, 0.0f, 95.0f);                   // Smooth fast breath: pairing open
    }
    if (OtaManager::is_busy()) {
        return breath_wave(ph_ms, 600U, 15.0f, 100.0f);                // Fast breathing: OTA flashing
    }
    if (BleService::is_connected()) {
        uint32_t p = ph_ms % 1600U;
        return (p < 100U || (p >= 200U && p < 300U)) ? 95.0f : 20.0f;  // Dim glow + double flash: BLE active
    }
    bool sta_ok = NetManager::is_sta_connected();
    if (NetManager::is_ap_active() && !sta_ok) {
        return ((ph_ms / 300U) % 2U == 0U) ? 85.0f : 0.0f;             // Slow blink: SoftAP emergency mode
    }
    if (!sta_ok) {
        return breath_wave(ph_ms, 1600U, 0.0f, 70.0f);                 // Medium breathing: connecting/retrying Wi-Fi
    }
    if (MqttHa::is_connected()) {
        return breath_with_dwell(ph_ms, 3400U, 600U, kStatusOnlinePeakPct);  // Full dark (600ms dwell) <-> bright breath: all online
    }
    return ((ph_ms % 3000U) < 150U) ? 55.0f : kStatusDimPct;           // Dim + gentle single blip: STA OK, MQTT down
}

bool read_btn_pressed(gpio_num_t pin) {
    int lvl = gpio_get_level(pin);
    return BTN_ACTIVE_LOW ? (lvl == 0) : (lvl == 1);
}

void periph_task(void*) {
    BtnState k1 = {BTN_K1_PIN, false, 0, false};
    BtnState k2 = {BTN_K2_PIN, false, 0, false};
    const int64_t boot_ms = now_us() / 1000LL;
    int64_t last_ms = boot_ms;
    int64_t last_adv_refresh_ms = boot_ms;
    float cur_ch1 = 0.0f;
    float cur_ch2 = 0.0f;

    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(20));
        int64_t now = now_us();
        int64_t ms = now / 1000LL;
        float dt_ms = static_cast<float>(ms - last_ms);
        if (dt_ms < 1.0f) dt_ms = 1.0f;
        if (dt_ms > 200.0f) dt_ms = 200.0f;
        last_ms = ms;
        uint32_t ph_ms = static_cast<uint32_t>(ms);

        // --- K1 (GPIO 34, input-only): short = CH1, 3s hold = 60s pairing + SoftAP ---
        bool p1 = read_btn_pressed(k1.pin);
        if (p1 && !k1.pressed) {
            k1.pressed = true;
            k1.press_start_us = now;
            k1.long_fired = false;
        } else if (p1 && k1.pressed && !k1.long_fired) {
            if ((now - k1.press_start_us) >= 3000000LL) {
                k1.long_fired = true;
                CmdDispatcher::open_pair_window(PAIR_WINDOW_DEFAULT_SEC);
                BleService::refresh_adv_flags();
            }
        } else if (!p1 && k1.pressed) {
            int64_t held_ms = (now - k1.press_start_us) / 1000LL;
            k1.pressed = false;
            if (!k1.long_fired && held_ms >= 40 && held_ms < 1500) {
                PeriphConfig pcfg = KeyStore::get_periph_config();
                if (!pcfg.button_lock) {
                    const char* err = nullptr;
                    RelayEngine::trigger(1, SourceType::BTN, 0xFF, "K1", &err);
                } else {
                    AuditLog::add(SourceType::BTN, 1, 0xFF, "K1", "BTN_LOCKED");
                }
            }
        }

        // --- K2 (GPIO 32): short = CH2, 10s hold = factory reset ---
        bool p2 = read_btn_pressed(k2.pin);
        if (p2 && !k2.pressed) {
            k2.pressed = true;
            k2.press_start_us = now;
            k2.long_fired = false;
        } else if (p2 && k2.pressed && !k2.long_fired) {
            if ((now - k2.press_start_us) >= 10000000LL) {
                k2.long_fired = true;
                AuditLog::add(SourceType::BTN, 0, 0xFF, "K2", "FACTORY_RESET");
                KeyStore::factory_reset();
                OtaManager::schedule_reboot(500);
            }
        } else if (!p2 && k2.pressed) {
            int64_t held_ms = (now - k2.press_start_us) / 1000LL;
            k2.pressed = false;
            if (!k2.long_fired && held_ms >= 40 && held_ms < 1500) {
                PeriphConfig pcfg = KeyStore::get_periph_config();
                if (!pcfg.button_lock) {
                    const char* err = nullptr;
                    RelayEngine::trigger(2, SourceType::BTN, 0xFF, "K2", &err);
                } else {
                    AuditLog::add(SourceType::BTN, 2, 0xFF, "K2", "BTN_LOCKED");
                }
            }
        }

        // --- Priority 0: Boot sweep (pure LED, never touches relays) ---
        int64_t boot_elapsed = ms - boot_ms;
        int64_t demo_start = s_demo_start_ms.load(std::memory_order_relaxed);
        float out_ch1 = 0.0f;
        float out_ch2 = 0.0f;
        float out_status = 0.0f;

        if (boot_elapsed < static_cast<int64_t>(kBootAnimMs)) {
            out_ch1 = pulse_window_pct(boot_elapsed, 0, 450, 90.0f);
            out_status = pulse_window_pct(boot_elapsed, 225, 450, 70.0f);
            out_ch2 = pulse_window_pct(boot_elapsed, 450, 450, 90.0f);
            cur_ch1 = 0.0f;
            cur_ch2 = 0.0f;
        } else if (demo_start >= 0) {
            // --- Priority 1: Non-blocking led_demo showcase (9s) ---
            int64_t t = ms - demo_start;
            if (t >= static_cast<int64_t>(LED_DEMO_DURATION_MS)) {
                s_demo_start_ms.store(-1, std::memory_order_relaxed);
                out_status = eval_status_pct(ph_ms);
            } else if (t < 2000) {
                out_status = kStatusDimPct;                                                 // Steady dim glow
            } else if (t < 5000) {
                out_status = breath_wave(static_cast<uint32_t>(t - 2000), 3000U, 8.0f, 75.0f);  // Slow breath
            } else if (t < 6800) {
                uint32_t p = static_cast<uint32_t>(t - 5000) % 1600U;
                out_status = (p < 100U || (p >= 200U && p < 300U)) ? 95.0f : 20.0f;         // Dim + double blink
            } else if (t < 8000) {
                out_status = (((t - 6800) / 100) % 2 == 0) ? 100.0f : 0.0f;                 // Urgent fast blink
            } else {
                uint32_t e = static_cast<uint32_t>(t - 8000);
                out_ch1 = breath_wave(e, 1000U, 0.0f, 90.0f);
                out_ch2 = breath_wave(e, 1000U, 0.0f, 90.0f);
                out_status = breath_wave(e, 1000U, 0.0f, 60.0f);                            // Three-channel fade
            }
            cur_ch1 = out_ch1;
            cur_ch2 = out_ch2;
        } else {
            // --- Normal operation: CH1/CH2 fully decoupled from network/BLE ---
            if (RelayEngine::is_holding(1)) {
                cur_ch1 = breath_wave(ph_ms, 500U, 60.0f, 100.0f);
            } else {
                float tgt1 = RelayEngine::is_on(1) ? 100.0f : 0.0f;
                cur_ch1 = step_slew(cur_ch1, tgt1, dt_ms, 75.0f, 200.0f);
            }
            if (RelayEngine::is_holding(2)) {
                cur_ch2 = breath_wave(ph_ms, 500U, 60.0f, 100.0f);
            } else {
                float tgt2 = RelayEngine::is_on(2) ? 100.0f : 0.0f;
                cur_ch2 = step_slew(cur_ch2, tgt2, dt_ms, 75.0f, 200.0f);
            }
            out_ch1 = cur_ch1;
            out_ch2 = cur_ch2;
            out_status = eval_status_pct(ph_ms);
        }

        write_pwm(0, kChLed1, out_ch1);
        write_pwm(1, kChLed2, out_ch2);
        write_pwm(2, kChStatus, out_status);

        // Refresh BLE advertising status flags once per second
        if ((ms - last_adv_refresh_ms) >= 1000LL) {
            last_adv_refresh_ms = ms;
            BleService::refresh_adv_flags();
        }
    }
}

}  // namespace

void init() {
    init_led_pwm();

    // K1 (GPIO 34): INPUT-ONLY! MUST disable internal pull-up / pull-down
    gpio_config_t k1_io = {};
    k1_io.pin_bit_mask = (1ULL << BTN_K1_PIN);
    k1_io.mode = GPIO_MODE_INPUT;
    k1_io.pull_up_en = GPIO_PULLUP_DISABLE;
    k1_io.pull_down_en = GPIO_PULLDOWN_DISABLE;
    gpio_config(&k1_io);

    // K2 (GPIO 32): external pull-up present; safe to enable internal pull-up too
    gpio_config_t k2_io = {};
    k2_io.pin_bit_mask = (1ULL << BTN_K2_PIN);
    k2_io.mode = GPIO_MODE_INPUT;
    k2_io.pull_up_en = GPIO_PULLUP_ENABLE;
    k2_io.pull_down_en = GPIO_PULLDOWN_DISABLE;
    gpio_config(&k2_io);

    // Unused GPIO 17 on this 2-gang PCB stays in safe high-Z INPUT
    init_unused_pin(LED_UNUSED_PIN);

    xTaskCreate(periph_task, "periph", 3072, nullptr, 3, nullptr);
}

void start_led_demo() {
    s_demo_start_ms.store(now_us() / 1000LL, std::memory_order_relaxed);
}

}  // namespace Peripherals
