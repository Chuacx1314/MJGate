#pragma once

#include "driver/gpio.h"

// Phase 1 verified pin mapping for MJ WIFI 2CH (Single-Core ESP32-SOLO-1 rev v1.1)
// All relay pins are clean non-strapping GPIOs with boot level 0.
constexpr gpio_num_t RELAY1_PIN = GPIO_NUM_21;  // Left relay (CH1)
constexpr gpio_num_t RELAY2_PIN = GPIO_NUM_23;  // Right relay (CH2)
constexpr bool RELAY_ACTIVE_LOW = false;        // Active-HIGH trigger

// Physical buttons (external pull-ups installed on PCB)
constexpr gpio_num_t BTN_K1_PIN = GPIO_NUM_34;  // Upper button K1 (INPUT-ONLY! no internal PU/PD)
constexpr gpio_num_t BTN_K2_PIN = GPIO_NUM_32;  // Lower button K2 (Active-LOW)
constexpr bool BTN_ACTIVE_LOW = true;

// Status LEDs (v1.0.7 verified 3 independent channels across 4 SMD LEDs, Active-HIGH, LEDC PWM)
constexpr gpio_num_t LED_CH1_PIN = GPIO_NUM_19;     // Far-left horizontal LED (562Ω) -> CH1 relay only
constexpr gpio_num_t LED_CH2_PIN = GPIO_NUM_18;     // Far-right horizontal LED (562Ω) -> CH2 relay only
constexpr gpio_num_t LED_STATUS_PIN = GPIO_NUM_16;  // Center twin vertical blue LEDs (2x102Ω parallel) -> System status
constexpr gpio_num_t LED_UNUSED_PIN = GPIO_NUM_17;  // No visible LED on this 2-gang PCB (kept high-Z INPUT)
constexpr bool LED_ACTIVE_LOW = false;
constexpr uint32_t LED_PWM_FREQ_HZ = 1000;          // 1 kHz flicker-free, silent PWM

// 433MHz RF receiver disabled per user confirmation (prevents fixed-code cloning)
constexpr int RF433_RX_PIN = -1;

inline int relay_level(bool on) {
    if (RELAY_ACTIVE_LOW) return on ? 0 : 1;
    return on ? 1 : 0;
}

inline int led_level(bool on) {
    if (LED_ACTIVE_LOW) return on ? 0 : 1;
    return on ? 1 : 0;
}
