/*
 * MJ WIFI 2CH (ESP-WROOM-32D) - Phase 1 Interactive GPIO Probe Firmware
 *
 * Safe-by-default hardware discovery tool for Arduino-ESP32 3.3.x (115200 baud).
 * Zero external library dependencies. Does NOT toggle or drive any GPIO on boot.
 *
 * Safety rules enforced in code:
 *  - SPI Flash pins (GPIO 6..11) are NEVER touched.
 *  - UART0 pins (GPIO 1, 3) are NEVER driven or reconfigured.
 *  - Input-only pins (GPIO 34, 35, 36, 39) are ONLY configured as INPUT (never INPUT_PULLUP or OUTPUT).
 *  - pulse/sweep always drive pre-loaded output latch and restore INPUT (high-Z) afterwards.
 */

#include <Arduino.h>
#include <ctype.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include "driver/gpio.h"

namespace {

constexpr uint32_t kSerialBaud = 115200;
constexpr size_t kLineBufSize = 128;

// 20 safe bidirectional GPIOs (excludes Flash 6..11 and UART0 1, 3)
constexpr uint8_t kSafeOutPins[] = {
    0, 2, 4, 5, 12, 13, 14, 15, 16, 17, 18, 19, 21, 22, 23, 25, 26, 27, 32, 33
};
constexpr size_t kSafeOutCount = sizeof(kSafeOutPins) / sizeof(kSafeOutPins[0]);

// 4 input-only GPIOs (no internal pull-up / pull-down, cannot output)
constexpr uint8_t kInputOnlyPins[] = {34, 35, 36, 39};
constexpr size_t kInputOnlyCount = sizeof(kInputOnlyPins) / sizeof(kInputOnlyPins[0]);

// All 24 safe observable GPIOs
constexpr uint8_t kSafeAllInPins[] = {
    0, 2, 4, 5, 12, 13, 14, 15, 16, 17, 18, 19, 21, 22, 23, 25, 26, 27, 32, 33,
    34, 35, 36, 39
};
constexpr size_t kSafeAllInCount = sizeof(kSafeAllInPins) / sizeof(kSafeAllInPins[0]);

char g_lineBuf[kLineBufSize];
size_t g_lineLen = 0;

bool containsPin(const uint8_t* list, size_t count, int pin) {
  if (pin < 0 || pin > 39) return false;
  for (size_t i = 0; i < count; ++i) {
    if (list[i] == static_cast<uint8_t>(pin)) return true;
  }
  return false;
}

bool isFlashPin(int pin) { return pin >= 6 && pin <= 11; }
bool isUart0Pin(int pin) { return pin == 1 || pin == 3; }
bool isInputOnlyPin(int pin) { return containsPin(kInputOnlyPins, kInputOnlyCount, pin); }
bool isSafeOutPin(int pin) { return containsPin(kSafeOutPins, kSafeOutCount, pin); }
bool isSafeInPin(int pin) { return containsPin(kSafeAllInPins, kSafeAllInCount, pin); }

const char* strappingNote(int pin) {
  switch (pin) {
    case 0:
      return "HIGH RISK: Boot mode strapping (LOW=download) + ROM clock output at boot";
    case 2:
      return "HIGH/MED: Strapping (must be LOW/floating to enter serial download); often onboard LED";
    case 5:
      return "MED: Strapping (SDIO slave timing) + brief PWM glitch at boot";
    case 12:
      return "HIGH RISK: MTDI strapping (HIGH at boot selects 1.8V flash and can crash 3.3V flash!)";
    case 14:
      return "MED: Outputs brief PWM signal at boot";
    case 15:
      return "MED: Strapping (ROM boot log silence) + brief PWM signal at boot";
    default:
      return "";
  }
}

void printPinSafetySummary(int pin) {
  Serial.printf("GPIO %2d : ", pin);
  if (isFlashPin(pin)) {
    Serial.println("FORBIDDEN (internal SPI Flash pin - never touch)");
  } else if (isUart0Pin(pin)) {
    Serial.println("RESERVED (UART0 serial TXD0/RXD0 - do not drive)");
  } else if (isInputOnlyPin(pin)) {
    Serial.println("INPUT-ONLY (no internal pull-up/pull-down; good for K1/K2/433MHz RX)");
  } else if (isSafeOutPin(pin)) {
    const char* note = strappingNote(pin);
    int lvl = gpio_get_level(static_cast<gpio_num_t>(pin));
    if (note[0] != '\0') {
      Serial.printf("cur=%d | %s\n", lvl, note);
    } else {
      Serial.printf("cur=%d | SAFE (clean general-purpose I/O)\n", lvl);
    }
  } else {
    Serial.println("UNAVAILABLE / invalid ESP32-WROOM-32D GPIO");
  }
}

void validateOutPinOrExplain(int pin) {
  if (isFlashPin(pin)) {
    Serial.printf("[REFUSED] GPIO %d is wired to internal SPI Flash.\n", pin);
  } else if (isUart0Pin(pin)) {
    Serial.printf("[REFUSED] GPIO %d is UART0 serial console (TXD0/RXD0).\n", pin);
  } else if (isInputOnlyPin(pin)) {
    Serial.printf("[REFUSED] GPIO %d is input-only on ESP32 (cannot output).\n", pin);
  } else {
    Serial.printf("[REFUSED] GPIO %d is not a valid safe output GPIO.\n", pin);
  }
}

void printMacFormatted() {
  uint64_t mac = ESP.getEfuseMac();
  // ESP.getEfuseMac() stores bytes in little-endian order relative to printed MAC
  Serial.printf("%02X:%02X:%02X:%02X:%02X:%02X",
                static_cast<uint8_t>(mac & 0xFF),
                static_cast<uint8_t>((mac >> 8) & 0xFF),
                static_cast<uint8_t>((mac >> 16) & 0xFF),
                static_cast<uint8_t>((mac >> 24) & 0xFF),
                static_cast<uint8_t>((mac >> 32) & 0xFF),
                static_cast<uint8_t>((mac >> 40) & 0xFF));
}

void printFlashModeStr(FlashMode_t mode) {
  switch (mode) {
    case FM_QIO:  Serial.print("QIO"); break;
    case FM_QOUT: Serial.print("QOUT"); break;
    case FM_DIO:  Serial.print("DIO"); break;
    case FM_DOUT: Serial.print("DOUT"); break;
    case FM_FAST_READ: Serial.print("FAST_READ"); break;
    case FM_SLOW_READ: Serial.print("SLOW_READ"); break;
    default: Serial.print("UNKNOWN"); break;
  }
}

void printAllPinLevels() {
  Serial.println("Safe GPIO levels (read-only via gpio_get_level, mode untouched):");
  for (size_t i = 0; i < kSafeAllInCount; ++i) {
    uint8_t p = kSafeAllInPins[i];
    int lvl = gpio_get_level(static_cast<gpio_num_t>(p));
    Serial.printf("  %2u=%d%s", p, lvl, isInputOnlyPin(p) ? "(IN)" : "    ");
    if ((i + 1) % 6 == 0 || i + 1 == kSafeAllInCount) {
      Serial.println();
    }
  }
}

void restoreAllOutPinsToInput() {
  for (size_t i = 0; i < kSafeOutCount; ++i) {
    pinMode(kSafeOutPins[i], INPUT);
  }
}

void restoreAllSafePinsToInput() {
  for (size_t i = 0; i < kSafeAllInCount; ++i) {
    pinMode(kSafeAllInPins[i], INPUT);
  }
}

bool drainSerialInput() {
  bool had = false;
  while (Serial.available() > 0) {
    Serial.read();
    had = true;
  }
  return had;
}

void printPrompt() {
  Serial.print("\npin_probe> ");
}

void cmdHelp() {
  Serial.println();
  Serial.println("=== MJ WIFI 2CH Pin Probe Commands (115200 baud) ===");
  Serial.println("  help                     - Show this command list");
  Serial.println("  info | status            - Show chip, MAC, Flash info & 24 safe GPIO levels");
  Serial.println("  scan_in [float|pullup]   - Watch all 24 safe GPIOs (default: float); any key stops");
  Serial.println("  rf_watch <gpio> [sec]    - Measure OOK/433MHz pulse widths (default 10s, 3..60s)");
  Serial.println("  pulse <gpio> <high|low> [ms]");
  Serial.println("                           - Briefly drive GPIO (default 300ms, 50..5000ms) then INPUT");
  Serial.println("  set <gpio> <high|low|input>");
  Serial.println("                           - Hold GPIO level (confirm polarity) or release to INPUT");
  Serial.println("  reset_pins               - Release all 20 output GPIOs back to high-Z INPUT");
  Serial.println("  sweep <high|low> [ms]    - Step-by-step interactive pulse across 20 output GPIOs");
  Serial.println("  boot_check [gpio ...]    - Show ESP32 strapping/boot-glitch risk notes");
  Serial.println();
  Serial.println("Examples:");
  Serial.println("  scan_in");
  Serial.println("  scan_in pullup");
  Serial.println("  rf_watch 34 15");
  Serial.println("  sweep high 300");
  Serial.println("  pulse 23 high 500");
  Serial.println("  boot_check 23 22 4");
}

void cmdInfo() {
  Serial.println();
  Serial.println("=== Chip & Hardware Info ===");
  Serial.printf("Chip Model   : %s (rev %d, %d cores, %u MHz)\n",
                ESP.getChipModel(), ESP.getChipRevision(),
                ESP.getChipCores(), ESP.getCpuFreqMHz());
  Serial.print("Factory MAC  : ");
  printMacFormatted();
  Serial.println();
  Serial.printf("Flash Size   : %u bytes (%.2f MB)\n",
                ESP.getFlashChipSize(),
                static_cast<double>(ESP.getFlashChipSize()) / (1024.0 * 1024.0));
  Serial.printf("Flash Speed  : %u MHz | Mode: ", ESP.getFlashChipSpeed() / 1000000U);
  printFlashModeStr(ESP.getFlashChipMode());
  Serial.println();
  Serial.printf("SDK Version  : %s\n", ESP.getSdkVersion());
  Serial.printf("Uptime       : %lu ms\n", static_cast<unsigned long>(millis()));
  printAllPinLevels();
}

void cmdScanIn(bool usePullup) {
  drainSerialInput();

  uint8_t lastState[kSafeAllInCount];
  uint32_t winEdges[kSafeAllInCount];
  uint32_t secEdges[kSafeAllInCount];
  bool suppressed[kSafeAllInCount];

  Serial.println();
  if (usePullup) {
    Serial.println("=== scan_in PULLUP (GPIO 34/35/36/39 remain INPUT) ===");
  } else {
    Serial.println("=== scan_in FLOAT (all 24 pins high-Z INPUT, safest mode) ===");
  }
  Serial.println("Press K1 / K2 or a 433MHz remote now. Press ANY KEY to stop.");

  for (size_t i = 0; i < kSafeAllInCount; ++i) {
    uint8_t p = kSafeAllInPins[i];
    if (usePullup && !isInputOnlyPin(p)) {
      pinMode(p, INPUT_PULLUP);
    } else {
      pinMode(p, INPUT);
    }
    winEdges[i] = 0;
    secEdges[i] = 0;
    suppressed[i] = false;
  }
  delay(5);

  Serial.println("Initial states:");
  for (size_t i = 0; i < kSafeAllInCount; ++i) {
    uint8_t p = kSafeAllInPins[i];
    lastState[i] = static_cast<uint8_t>(digitalRead(p));
    Serial.printf("  %2u=%u%s", p, lastState[i], isInputOnlyPin(p) ? "(IN)" : "    ");
    if ((i + 1) % 6 == 0 || i + 1 == kSafeAllInCount) {
      Serial.println();
    }
  }
  Serial.println("Watching edges...");

  uint32_t lastBucketMs = millis();
  uint32_t lastSummaryMs = millis();

  while (true) {
    if (Serial.available() > 0) {
      delay(20);
      drainSerialInput();
      break;
    }

    uint32_t now = millis();

    for (size_t i = 0; i < kSafeAllInCount; ++i) {
      uint8_t p = kSafeAllInPins[i];
      uint8_t cur = static_cast<uint8_t>(digitalRead(p));
      if (cur != lastState[i]) {
        uint8_t prev = lastState[i];
        lastState[i] = cur;
        winEdges[i]++;
        secEdges[i]++;

        if (winEdges[i] <= 8 && !suppressed[i]) {
          Serial.printf("[%7lu ms] [EDGE] GPIO %2u : %s -> %s\n",
                        static_cast<unsigned long>(now),
                        p,
                        prev ? "HIGH" : "LOW",
                        cur ? "HIGH" : "LOW");
        } else if (!suppressed[i]) {
          suppressed[i] = true;
          Serial.printf("[%7lu ms] [NOISY] GPIO %2u > 8 edges/250ms, switching to 1s summary\n",
                        static_cast<unsigned long>(now), p);
        }
      }
    }

    if (now - lastBucketMs >= 250) {
      lastBucketMs = now;
      for (size_t i = 0; i < kSafeAllInCount; ++i) {
        winEdges[i] = 0;
      }
    }

    if (now - lastSummaryMs >= 1000) {
      lastSummaryMs = now;
      for (size_t i = 0; i < kSafeAllInCount; ++i) {
        if (suppressed[i]) {
          if (secEdges[i] > 0) {
            Serial.printf("[%7lu ms] [FAST/RF?] GPIO %2u : %lu edges/s (use 'rf_watch %u' to verify 433MHz)\n",
                          static_cast<unsigned long>(now),
                          kSafeAllInPins[i],
                          static_cast<unsigned long>(secEdges[i]),
                          kSafeAllInPins[i]);
          } else {
            suppressed[i] = false;
            Serial.printf("[%7lu ms] [QUIET] GPIO %2u stabilized at %s\n",
                          static_cast<unsigned long>(now),
                          kSafeAllInPins[i],
                          lastState[i] ? "HIGH" : "LOW");
          }
        }
        secEdges[i] = 0;
      }
    }

    delay(1);
  }

  restoreAllSafePinsToInput();
  Serial.println("scan_in stopped. All 24 safe GPIOs restored to high-Z INPUT.");
}

// Compute approximate median from fixed histogram buckets (0..10000 us)
uint32_t estimateMedianUs(const uint32_t* buckets, size_t nBuckets, uint32_t totalSamples, uint32_t bucketWidthUs) {
  if (totalSamples == 0) return 0;
  uint32_t target = (totalSamples + 1) / 2;
  uint32_t acc = 0;
  for (size_t i = 0; i < nBuckets; ++i) {
    acc += buckets[i];
    if (acc >= target) {
      return static_cast<uint32_t>(i * bucketWidthUs + bucketWidthUs / 2);
    }
  }
  return static_cast<uint32_t>(nBuckets * bucketWidthUs);
}

void cmdRfWatch(int pin, int seconds) {
  if (!isSafeInPin(pin)) {
    if (isFlashPin(pin)) {
      Serial.printf("[REFUSED] GPIO %d is internal SPI Flash.\n", pin);
    } else if (isUart0Pin(pin)) {
      Serial.printf("[REFUSED] GPIO %d is UART0 serial.\n", pin);
    } else {
      Serial.printf("[REFUSED] GPIO %d is not a valid safe input GPIO.\n", pin);
    }
    return;
  }

  if (seconds < 3) seconds = 3;
  if (seconds > 60) seconds = 60;

  drainSerialInput();
  pinMode(pin, INPUT);

  Serial.println();
  Serial.printf("=== rf_watch GPIO %d for %d s (INPUT, press ANY KEY to stop) ===\n", pin, seconds);
  Serial.println("Hold a 433MHz remote button (EV1527/PT2262) and look for high OOK(150..2500us) counts.");

  constexpr size_t kHistBuckets = 50; // 50 * 100us = 0..5000us
  constexpr uint32_t kBucketWidth = 100;
  uint32_t hist[kHistBuckets];

  uint32_t startMs = millis();
  uint32_t durationMs = static_cast<uint32_t>(seconds) * 1000UL;
  uint32_t winStartMs = startMs;

  int lastLvl = digitalRead(pin);
  uint32_t lastEdgeUs = micros();

  uint32_t edges = 0;
  uint32_t ookCount = 0;
  uint32_t minUs = UINT32_MAX;
  uint32_t maxUs = 0;
  uint32_t histCount = 0;
  memset(hist, 0, sizeof(hist));

  while (millis() - startMs < durationMs) {
    if (Serial.available() > 0) {
      delay(20);
      drainSerialInput();
      Serial.println("rf_watch stopped by user.");
      break;
    }

    int curLvl = digitalRead(pin);
    if (curLvl != lastLvl) {
      uint32_t nowUs = micros();
      uint32_t dt = nowUs - lastEdgeUs;
      lastEdgeUs = nowUs;
      lastLvl = curLvl;

      edges++;
      if (dt < minUs) minUs = dt;
      if (dt > maxUs) maxUs = dt;
      if (dt >= 150 && dt <= 2500) {
        ookCount++;
      }
      size_t b = dt / kBucketWidth;
      if (b >= kHistBuckets) b = kHistBuckets - 1;
      hist[b]++;
      histCount++;
    }

    uint32_t nowMs = millis();
    if (nowMs - winStartMs >= 500) {
      if (edges == 0) {
        Serial.printf("[%4lu ms] edges=  0 (idle, level=%d)\n",
                      static_cast<unsigned long>(nowMs - startMs), lastLvl);
      } else {
        uint32_t med = estimateMedianUs(hist, kHistBuckets, histCount, kBucketWidth);
        Serial.printf("[%4lu ms] edges=%4lu | OOK(150-2500us)=%4lu | min=%5lu med~%4lu max=%6lu us%s\n",
                      static_cast<unsigned long>(nowMs - startMs),
                      static_cast<unsigned long>(edges),
                      static_cast<unsigned long>(ookCount),
                      static_cast<unsigned long>(minUs),
                      static_cast<unsigned long>(med),
                      static_cast<unsigned long>(maxUs),
                      (ookCount >= 20) ? "  <== RF BURST?" : "");
      }
      winStartMs = nowMs;
      edges = 0;
      ookCount = 0;
      minUs = UINT32_MAX;
      maxUs = 0;
      histCount = 0;
      memset(hist, 0, sizeof(hist));
    }
  }

  pinMode(pin, INPUT);
  Serial.printf("rf_watch finished on GPIO %d.\n", pin);
}

bool parseLevelArg(const char* tok, bool* outHigh) {
  if (strcasecmp(tok, "high") == 0 || strcmp(tok, "1") == 0 || strcasecmp(tok, "h") == 0) {
    *outHigh = true;
    return true;
  }
  if (strcasecmp(tok, "low") == 0 || strcmp(tok, "0") == 0 || strcasecmp(tok, "l") == 0) {
    *outHigh = false;
    return true;
  }
  return false;
}

bool parseIntStrict(const char* tok, int* outVal) {
  if (!tok || tok[0] == '\0') return false;
  char* endPtr = nullptr;
  long v = strtol(tok, &endPtr, 10);
  if (*endPtr != '\0') return false;
  *outVal = static_cast<int>(v);
  return true;
}

void doPulse(int pin, bool high, int ms) {
  if (!isSafeOutPin(pin)) {
    validateOutPinOrExplain(pin);
    return;
  }
  if (ms < 50) ms = 50;
  if (ms > 5000) ms = 5000;

  int preLvl = gpio_get_level(static_cast<gpio_num_t>(pin));
  const char* note = strappingNote(pin);
  Serial.printf("Pulsing GPIO %2d -> %s for %d ms (pre-level=%d)%s%s\n",
                pin, high ? "HIGH" : "LOW", ms, preLvl,
                (note[0] != '\0') ? " | NOTE: " : "",
                note);

  // Pre-load output register BEFORE enabling OUTPUT driver to avoid glitches
  digitalWrite(pin, high ? HIGH : LOW);
  pinMode(pin, OUTPUT);
  delay(static_cast<uint32_t>(ms));
  pinMode(pin, INPUT);
  digitalWrite(pin, LOW);
  Serial.printf("Done. GPIO %2d released to high-Z INPUT (post-level=%d).\n",
                pin, gpio_get_level(static_cast<gpio_num_t>(pin)));
}

void cmdSet(int pin, const char* modeTok) {
  if (!isSafeOutPin(pin)) {
    validateOutPinOrExplain(pin);
    return;
  }

  bool high = false;
  if (strcasecmp(modeTok, "input") == 0 || strcasecmp(modeTok, "hiz") == 0 ||
      strcasecmp(modeTok, "off") == 0 || strcasecmp(modeTok, "release") == 0) {
    pinMode(pin, INPUT);
    digitalWrite(pin, LOW);
    Serial.printf("GPIO %2d -> high-Z INPUT (level now=%d).\n",
                  pin, gpio_get_level(static_cast<gpio_num_t>(pin)));
  } else if (parseLevelArg(modeTok, &high)) {
    const char* note = strappingNote(pin);
    if (note[0] != '\0') {
      Serial.printf("[WARN] GPIO %2d: %s\n", pin, note);
    }
    digitalWrite(pin, high ? HIGH : LOW);
    pinMode(pin, OUTPUT);
    Serial.printf("GPIO %2d HELD at %s. Remember: 'set %d input' or 'reset_pins' when done!\n",
                  pin, high ? "HIGH" : "LOW", pin);
  } else {
    Serial.println("Usage: set <gpio> <high|low|input>");
  }
}

char readBlockingKey() {
  while (Serial.available() == 0) {
    delay(10);
  }
  char c = static_cast<char>(Serial.read());
  // Swallow trailing \r/\n pair if sent by terminal
  delay(15);
  drainSerialInput();
  return c;
}

void cmdSweep(bool high, int ms) {
  if (ms < 50) ms = 50;
  if (ms > 2000) ms = 2000;

  Serial.println();
  Serial.printf("=== Interactive Sweep: %s, %d ms (%u safe output GPIOs) ===\n",
                high ? "HIGH" : "LOW", ms, static_cast<unsigned>(kSafeOutCount));
  Serial.println("Keys: [Enter]=pulse current | r=repeat previous | s=skip | q=quit");
  Serial.println();

  int prevPin = -1;
  for (size_t i = 0; i < kSafeOutCount; ) {
    int pin = kSafeOutPins[i];
    const char* note = strappingNote(pin);
    Serial.printf("[%2u/%2u] Next GPIO %2d (cur=%d)",
                  static_cast<unsigned>(i + 1),
                  static_cast<unsigned>(kSafeOutCount),
                  pin,
                  gpio_get_level(static_cast<gpio_num_t>(pin)));
    if (note[0] != '\0') {
      Serial.printf(" [%s]", note);
    }
    Serial.print(" -> [Enter]=pulse, r=repeat prev, s=skip, q=quit: ");

    char key = readBlockingKey();
    Serial.println();

    if (key == 'q' || key == 'Q') {
      Serial.println("Sweep aborted by user.");
      break;
    } else if (key == 'r' || key == 'R') {
      if (prevPin >= 0) {
        Serial.printf("  Repeating previous GPIO %d:\n", prevPin);
        doPulse(prevPin, high, ms);
      } else {
        Serial.println("  No previous GPIO yet.");
      }
      continue;
    } else if (key == 's' || key == 'S') {
      Serial.printf("  Skipped GPIO %d.\n", pin);
      i++;
      continue;
    } else {
      doPulse(pin, high, ms);
      prevPin = pin;
      i++;
    }
  }

  restoreAllOutPinsToInput();
  Serial.println("Sweep complete. All 20 output GPIOs ensured high-Z INPUT.");
}

void cmdBootCheck(int argc, char** argv) {
  Serial.println();
  Serial.println("=== ESP32 Strapping & Boot-Glitch Check ===");
  if (argc > 1) {
    for (int i = 1; i < argc; ++i) {
      int pin = -1;
      if (!parseIntStrict(argv[i], &pin)) {
        Serial.printf("Invalid GPIO token: '%s'\n", argv[i]);
        continue;
      }
      printPinSafetySummary(pin);
    }
    return;
  }

  Serial.println("Strapping / Boot-sensitive pins:");
  const uint8_t sensitive[] = {0, 2, 5, 12, 14, 15};
  for (size_t i = 0; i < sizeof(sensitive); ++i) {
    printPinSafetySummary(sensitive[i]);
  }
  Serial.println();
  Serial.println("Reserved pins:");
  printPinSafetySummary(1);
  printPinSafetySummary(3);
  Serial.println("GPIO  6..11 : FORBIDDEN (internal SPI Flash)");
  Serial.println();
  Serial.println("Input-only pins (no internal pull-up/down):");
  Serial.println("GPIO 34, 35, 36, 39");
  Serial.println();
  Serial.println("Clean general-purpose relay-friendly pins:");
  Serial.println("GPIO 4, 13, 16, 17, 18, 19, 21, 22, 23, 25, 26, 27, 32, 33");
  printAllPinLevels();
}

void executeCommand(char* line) {
  // Trim leading/trailing spaces
  while (*line && isspace(static_cast<unsigned char>(*line))) line++;
  size_t len = strlen(line);
  while (len > 0 && isspace(static_cast<unsigned char>(line[len - 1]))) {
    line[--len] = '\0';
  }
  if (len == 0) return;

  // Tokenize up to 10 whitespace-separated arguments
  char* argv[10];
  int argc = 0;
  char* tok = strtok(line, " \t");
  while (tok && argc < 10) {
    argv[argc++] = tok;
    tok = strtok(nullptr, " \t");
  }
  if (argc == 0) return;

  const char* cmd = argv[0];

  if (strcasecmp(cmd, "help") == 0 || strcmp(cmd, "?") == 0) {
    cmdHelp();
  } else if (strcasecmp(cmd, "info") == 0 || strcasecmp(cmd, "status") == 0) {
    cmdInfo();
  } else if (strcasecmp(cmd, "scan_in") == 0) {
    bool usePullup = false;
    if (argc >= 2) {
      if (strcasecmp(argv[1], "pullup") == 0 || strcasecmp(argv[1], "pu") == 0) {
        usePullup = true;
      } else if (strcasecmp(argv[1], "float") == 0 || strcasecmp(argv[1], "in") == 0) {
        usePullup = false;
      } else {
        Serial.println("Usage: scan_in [float|pullup]");
        return;
      }
    }
    cmdScanIn(usePullup);
  } else if (strcasecmp(cmd, "rf_watch") == 0) {
    if (argc < 2) {
      Serial.println("Usage: rf_watch <gpio> [sec]");
      return;
    }
    int pin = -1;
    int sec = 10;
    if (!parseIntStrict(argv[1], &pin)) {
      Serial.println("Invalid GPIO number.");
      return;
    }
    if (argc >= 3 && !parseIntStrict(argv[2], &sec)) {
      Serial.println("Invalid duration seconds.");
      return;
    }
    cmdRfWatch(pin, sec);
  } else if (strcasecmp(cmd, "pulse") == 0) {
    if (argc < 3) {
      Serial.println("Usage: pulse <gpio> <high|low> [ms]");
      return;
    }
    int pin = -1;
    bool high = false;
    int ms = 300;
    if (!parseIntStrict(argv[1], &pin)) {
      Serial.println("Invalid GPIO number.");
      return;
    }
    if (!parseLevelArg(argv[2], &high)) {
      Serial.println("Level must be 'high' or 'low'.");
      return;
    }
    if (argc >= 4 && !parseIntStrict(argv[3], &ms)) {
      Serial.println("Invalid pulse width (ms).");
      return;
    }
    doPulse(pin, high, ms);
  } else if (strcasecmp(cmd, "set") == 0) {
    if (argc < 3) {
      Serial.println("Usage: set <gpio> <high|low|input>");
      return;
    }
    int pin = -1;
    if (!parseIntStrict(argv[1], &pin)) {
      Serial.println("Invalid GPIO number.");
      return;
    }
    cmdSet(pin, argv[2]);
  } else if (strcasecmp(cmd, "reset_pins") == 0) {
    restoreAllOutPinsToInput();
    Serial.println("All 20 safe output GPIOs restored to high-Z INPUT.");
  } else if (strcasecmp(cmd, "sweep") == 0) {
    if (argc < 2) {
      Serial.println("Usage: sweep <high|low> [ms]");
      return;
    }
    bool high = false;
    int ms = 300;
    if (!parseLevelArg(argv[1], &high)) {
      Serial.println("Level must be 'high' or 'low'.");
      return;
    }
    if (argc >= 3 && !parseIntStrict(argv[2], &ms)) {
      Serial.println("Invalid pulse width (ms).");
      return;
    }
    cmdSweep(high, ms);
  } else if (strcasecmp(cmd, "boot_check") == 0) {
    cmdBootCheck(argc, argv);
  } else {
    Serial.printf("Unknown command: '%s'. Type 'help' for usage.\n", cmd);
  }
}

}  // namespace

void setup() {
  // Intentionally do NOT call pinMode/digitalWrite on any GPIO during boot.
  Serial.begin(kSerialBaud);
  delay(250);

  Serial.println();
  Serial.println("===================================================");
  Serial.println("  MJ WIFI 2CH (ESP-WROOM-32D) GPIO Pin Probe v1.0  ");
  Serial.println("  Safe boot: NO GPIOs driven on startup.           ");
  Serial.println("===================================================");
  cmdInfo();
  cmdHelp();
  printPrompt();
}

void loop() {
  while (Serial.available() > 0) {
    char c = static_cast<char>(Serial.read());

    if (c == '\r' || c == '\n') {
      if (g_lineLen > 0) {
        g_lineBuf[g_lineLen] = '\0';
        Serial.println();
        Serial.printf("> %s\n", g_lineBuf);
        executeCommand(g_lineBuf);
        g_lineLen = 0;
        printPrompt();
      }
      // Handle \r\n gracefully: ignore empty second line terminator
    } else if (c == '\b' || c == 0x7F) {
      if (g_lineLen > 0) {
        g_lineLen--;
      }
    } else if (c >= 0x20 && c < 0x7F) {
      if (g_lineLen < kLineBufSize - 1) {
        g_lineBuf[g_lineLen++] = c;
      }
    }
  }
  delay(5);
}
