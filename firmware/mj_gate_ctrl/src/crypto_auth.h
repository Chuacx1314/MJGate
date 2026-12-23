#pragma once

#include <cstdint>
#include <cstddef>

namespace CryptoAuth {

struct EnvelopeHeader {
    uint8_t version;
    uint8_t dir_flags;
    uint8_t slot_id;
    uint8_t reserved;
    uint32_t counter;
    uint8_t nonce[12];
};

void init();

// 4-slot concurrent random challenge nonce pool (15s TTL, single-use)
void issue_challenge(uint8_t nonce_out[12]);
bool consume_challenge(const uint8_t nonce[12]);

// Parse 20-byte header from incoming frame (little-endian counter)
bool parse_header(const uint8_t* frame, size_t frame_len, EnvelopeHeader* out);

// Derive 16B pairing key = SHA-256("MJGATE-PAIR-V1:" || setup_pin || nonce12)[0..15]
void derive_pair_key(const char* setup_pin, const uint8_t nonce[12], uint8_t key_out[16]);

// AES-128-GCM seal & open using the 20-byte envelope header as AAD
bool seal_frame(const uint8_t key[16], uint8_t dir_flags, uint8_t slot_id,
                uint32_t counter, const uint8_t nonce[12],
                const uint8_t* plaintext, size_t pt_len,
                uint8_t* frame_out, size_t frame_cap, size_t* frame_len_out);

bool open_frame(const uint8_t key[16], const uint8_t* frame, size_t frame_len,
                EnvelopeHeader* hdr_out, uint8_t* pt_out, size_t pt_cap, size_t* pt_len_out);

// Guarantee non-reused nonce for responses: resp_nonce[11] = req_nonce[11] ^ 0xFF
void make_response_nonce(const uint8_t req_nonce[12], uint8_t resp_nonce_out[12]);

// Brute-force backoff lockout (5->10s, 6->30s, >=7->120s)
bool is_locked_out(uint32_t* remain_ms_out = nullptr);
uint32_t record_auth_failure();   // Returns lockout seconds triggered (0 if none)
void record_auth_success();
uint32_t fail_count();

// Encoding helpers
void bytes_to_hex(const uint8_t* in, size_t len, char* out);
bool hex_to_bytes(const char* hex, uint8_t* out, size_t out_len);
bool base64_encode(const uint8_t* in, size_t in_len, char* out, size_t out_cap, size_t* out_len = nullptr);
bool base64_decode(const char* in, size_t in_len, uint8_t* out, size_t out_cap, size_t* out_len);
bool sha256_verify_hex(const uint8_t digest[32], const char* expected_hex);

// Runs KAT self-tests matching docs/APP_PROTOCOL_SPEC.md
bool run_selftest(bool verbose = true);

}  // namespace CryptoAuth
