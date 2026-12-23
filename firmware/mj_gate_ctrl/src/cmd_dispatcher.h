#pragma once

#include "app_types.h"
#include "crypto_auth.h"

namespace CmdDispatcher {

void init();

// Pairing window control (K1 3s hold or TTL `pair open`)
void open_pair_window(uint32_t seconds = 60);
void close_pair_window();
bool is_pair_open();
uint32_t pair_remaining_sec();

// Unified entry point for BLE & HTTP encrypted frames (DIR_CLIENT_CMD / DIR_PAIR_BIND)
bool handle_encrypted_frame(const uint8_t* frame, size_t frame_len, SourceType src,
                            uint8_t* resp_out, size_t resp_cap, size_t* resp_len_out);

// Dedicated auth helper for streaming HTTP POST /api/ota/upload
struct OtaAuthCtx {
    uint8_t slot_id;
    uint8_t key[16];
    uint32_t counter;
    uint8_t req_nonce[12];
    size_t size;
    char sha256[65];
    char actor[24];
};

bool authorize_ota_upload(const uint8_t* frame, size_t frame_len, SourceType src,
                          OtaAuthCtx* out_ctx, const char** err_code_out);

// Encrypt a JSON response for an already-authorized request context
bool seal_error_or_json(const uint8_t key[16], uint8_t dir_flags, uint8_t slot_id,
                        uint32_t counter, const uint8_t req_nonce[12],
                        const char* json_str,
                        uint8_t* resp_out, size_t resp_cap, size_t* resp_len_out);

}  // namespace CmdDispatcher
