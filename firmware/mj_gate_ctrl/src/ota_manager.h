#pragma once

#include <cstdint>
#include <cstddef>

namespace OtaManager {

void init();
bool is_pending_verify();
bool confirm_valid();
bool is_busy();

// Streaming upload session (used by HTTP POST /api/ota/upload)
bool begin_upload(size_t expected_size, const char* expected_sha256_hex, const char** err_out = nullptr);
bool write_upload(const uint8_t* data, size_t len);
bool finish_upload(const char** err_out = nullptr);
void abort_upload();

// Background URL pull OTA
bool start_url_ota(const char* url, const char* expected_sha256_hex, const char** err_out = nullptr);

const char* state_str();
const char* last_error();
uint32_t progress_pct();
const char* running_partition_label();
void schedule_reboot(uint32_t delay_ms = 1500);
void print_status();

}  // namespace OtaManager
