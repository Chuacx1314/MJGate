#pragma once

#include <cstdint>

namespace Peripherals {

constexpr uint32_t LED_DEMO_DURATION_MS = 9000;

void init();
void start_led_demo();  // Non-blocking 9s preview of dim / breathe / double-blink / fast-blink / channel fade

}  // namespace Peripherals
