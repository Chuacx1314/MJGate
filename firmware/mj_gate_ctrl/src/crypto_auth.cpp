#include "crypto_auth.h"
#include "app_types.h"
#include "config_defaults.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "mbedtls/base64.h"
#include "mbedtls/gcm.h"
#include "mbedtls/sha256.h"
#include <cctype>
#include <cstdio>
#include <cstring>

namespace CryptoAuth {

namespace {

struct NonceSlot {
    bool active;
    uint8_t nonce[12];
    int64_t expire_us;
};

SemaphoreHandle_t s_mutex = nullptr;
NonceSlot s_pool[CHALLENGE_POOL_SIZE];
size_t s_next_slot = 0;

uint32_t s_fail_count = 0;
int64_t s_lockout_until_us = 0;

int64_t now_us() { return esp_timer_get_time(); }

void build_header(uint8_t hdr[ENVELOPE_HDR_LEN], uint8_t dir_flags,
                  uint8_t slot_id, uint32_t counter, const uint8_t nonce[12]) {
    hdr[0] = MJGATE_PROTO_VERSION;
    hdr[1] = dir_flags;
    hdr[2] = slot_id;
    hdr[3] = 0x00;
    hdr[4] = static_cast<uint8_t>(counter & 0xFF);
    hdr[5] = static_cast<uint8_t>((counter >> 8) & 0xFF);
    hdr[6] = static_cast<uint8_t>((counter >> 16) & 0xFF);
    hdr[7] = static_cast<uint8_t>((counter >> 24) & 0xFF);
    memcpy(hdr + 8, nonce, 12);
}

int hex_val(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
    if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
    return -1;
}

}  // namespace

void init() {
    if (!s_mutex) {
        s_mutex = xSemaphoreCreateMutex();
    }
    memset(s_pool, 0, sizeof(s_pool));
    s_next_slot = 0;
    s_fail_count = 0;
    s_lockout_until_us = 0;
}

void issue_challenge(uint8_t nonce_out[12]) {
    esp_fill_random(nonce_out, 12);
    if (!s_mutex) return;
    xSemaphoreTake(s_mutex, portMAX_DELAY);

    int64_t now = now_us();
    int pick = -1;
    for (int i = 0; i < CHALLENGE_POOL_SIZE; ++i) {
        if (!s_pool[i].active || now >= s_pool[i].expire_us) {
            pick = i;
            break;
        }
    }
    if (pick < 0) {
        pick = static_cast<int>(s_next_slot);
        s_next_slot = (s_next_slot + 1) % CHALLENGE_POOL_SIZE;
    }

    s_pool[pick].active = true;
    memcpy(s_pool[pick].nonce, nonce_out, 12);
    s_pool[pick].expire_us = now + static_cast<int64_t>(CHALLENGE_TTL_MS) * 1000LL;
    xSemaphoreGive(s_mutex);
}

bool consume_challenge(const uint8_t nonce[12]) {
    if (!nonce || !s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);

    int64_t now = now_us();
    bool matched = false;
    for (int i = 0; i < CHALLENGE_POOL_SIZE; ++i) {
        if (!s_pool[i].active) continue;
        if (now >= s_pool[i].expire_us) {
            s_pool[i].active = false;
            continue;
        }
        // Constant-time compare
        uint8_t diff = 0;
        for (int b = 0; b < 12; ++b) diff |= (s_pool[i].nonce[b] ^ nonce[b]);
        if (diff == 0) {
            s_pool[i].active = false;
            memset(s_pool[i].nonce, 0, 12);
            matched = true;
            break;
        }
    }
    xSemaphoreGive(s_mutex);
    return matched;
}

bool parse_header(const uint8_t* frame, size_t frame_len, EnvelopeHeader* out) {
    if (!frame || !out || frame_len < ENVELOPE_MIN_LEN) return false;
    out->version = frame[0];
    out->dir_flags = frame[1];
    out->slot_id = frame[2];
    out->reserved = frame[3];
    out->counter = static_cast<uint32_t>(frame[4]) |
                   (static_cast<uint32_t>(frame[5]) << 8) |
                   (static_cast<uint32_t>(frame[6]) << 16) |
                   (static_cast<uint32_t>(frame[7]) << 24);
    memcpy(out->nonce, frame + 8, 12);
    return (out->version == MJGATE_PROTO_VERSION && out->reserved == 0x00);
}

void derive_pair_key(const char* setup_pin, const uint8_t nonce[12], uint8_t key_out[16]) {
    static const char* kPrefix = "MJGATE-PAIR-V1:";
    uint8_t digest[32];
    mbedtls_sha256_context ctx;
    mbedtls_sha256_init(&ctx);
    mbedtls_sha256_starts(&ctx, 0);
    mbedtls_sha256_update(&ctx, reinterpret_cast<const uint8_t*>(kPrefix), strlen(kPrefix));
    if (setup_pin) {
        mbedtls_sha256_update(&ctx, reinterpret_cast<const uint8_t*>(setup_pin), strlen(setup_pin));
    }
    mbedtls_sha256_update(&ctx, nonce, 12);
    mbedtls_sha256_finish(&ctx, digest);
    mbedtls_sha256_free(&ctx);
    memcpy(key_out, digest, 16);
    memset(digest, 0, sizeof(digest));
}

bool seal_frame(const uint8_t key[16], uint8_t dir_flags, uint8_t slot_id,
                uint32_t counter, const uint8_t nonce[12],
                const uint8_t* plaintext, size_t pt_len,
                uint8_t* frame_out, size_t frame_cap, size_t* frame_len_out) {
    size_t total = ENVELOPE_HDR_LEN + pt_len + ENVELOPE_TAG_LEN;
    if (!key || !nonce || !frame_out || frame_cap < total) return false;
    if (pt_len > 0 && !plaintext) return false;

    build_header(frame_out, dir_flags, slot_id, counter, nonce);

    mbedtls_gcm_context gcm;
    mbedtls_gcm_init(&gcm);
    int rc = mbedtls_gcm_setkey(&gcm, MBEDTLS_CIPHER_ID_AES, key, 128);
    if (rc == 0) {
        rc = mbedtls_gcm_crypt_and_tag(
            &gcm, MBEDTLS_GCM_ENCRYPT, pt_len,
            nonce, 12,
            frame_out, ENVELOPE_HDR_LEN,
            plaintext, frame_out + ENVELOPE_HDR_LEN,
            ENVELOPE_TAG_LEN, frame_out + ENVELOPE_HDR_LEN + pt_len);
    }
    mbedtls_gcm_free(&gcm);
    if (rc != 0) return false;
    if (frame_len_out) *frame_len_out = total;
    return true;
}

bool open_frame(const uint8_t key[16], const uint8_t* frame, size_t frame_len,
                EnvelopeHeader* hdr_out, uint8_t* pt_out, size_t pt_cap, size_t* pt_len_out) {
    if (!key || !frame || !pt_out || frame_len < ENVELOPE_MIN_LEN) return false;
    EnvelopeHeader hdr;
    if (!parse_header(frame, frame_len, &hdr)) return false;

    size_t ct_len = frame_len - ENVELOPE_HDR_LEN - ENVELOPE_TAG_LEN;
    if (pt_cap < ct_len + 1) return false;  // +1 for NUL terminator

    mbedtls_gcm_context gcm;
    mbedtls_gcm_init(&gcm);
    int rc = mbedtls_gcm_setkey(&gcm, MBEDTLS_CIPHER_ID_AES, key, 128);
    if (rc == 0) {
        rc = mbedtls_gcm_auth_decrypt(
            &gcm, ct_len,
            hdr.nonce, 12,
            frame, ENVELOPE_HDR_LEN,
            frame + ENVELOPE_HDR_LEN + ct_len, ENVELOPE_TAG_LEN,
            frame + ENVELOPE_HDR_LEN, pt_out);
    }
    mbedtls_gcm_free(&gcm);
    if (rc != 0) {
        memset(pt_out, 0, ct_len + 1);
        return false;
    }

    pt_out[ct_len] = '\0';
    if (hdr_out) *hdr_out = hdr;
    if (pt_len_out) *pt_len_out = ct_len;
    return true;
}

void make_response_nonce(const uint8_t req_nonce[12], uint8_t resp_nonce_out[12]) {
    memcpy(resp_nonce_out, req_nonce, 12);
    resp_nonce_out[11] ^= 0xFF;
}

bool is_locked_out(uint32_t* remain_ms_out) {
    if (!s_mutex) return false;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    int64_t diff = s_lockout_until_us - now_us();
    bool locked = (diff > 0);
    if (remain_ms_out) {
        *remain_ms_out = locked ? static_cast<uint32_t>(diff / 1000LL) : 0;
    }
    xSemaphoreGive(s_mutex);
    return locked;
}

uint32_t record_auth_failure() {
    if (!s_mutex) return 0;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_fail_count++;
    uint32_t lock_sec = 0;
    if (s_fail_count == 5) lock_sec = 10;
    else if (s_fail_count == 6) lock_sec = 30;
    else if (s_fail_count >= 7) lock_sec = 120;
    if (lock_sec > 0) {
        s_lockout_until_us = now_us() + static_cast<int64_t>(lock_sec) * 1000000LL;
    }
    xSemaphoreGive(s_mutex);
    return lock_sec;
}

void record_auth_success() {
    if (!s_mutex) return;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    s_fail_count = 0;
    s_lockout_until_us = 0;
    xSemaphoreGive(s_mutex);
}

uint32_t fail_count() {
    if (!s_mutex) return 0;
    xSemaphoreTake(s_mutex, portMAX_DELAY);
    uint32_t c = s_fail_count;
    xSemaphoreGive(s_mutex);
    return c;
}

void bytes_to_hex(const uint8_t* in, size_t len, char* out) {
    static const char* kHex = "0123456789abcdef";
    for (size_t i = 0; i < len; ++i) {
        out[i * 2]     = kHex[(in[i] >> 4) & 0x0F];
        out[i * 2 + 1] = kHex[in[i] & 0x0F];
    }
    out[len * 2] = '\0';
}

bool hex_to_bytes(const char* hex, uint8_t* out, size_t out_len) {
    if (!hex || !out || strlen(hex) != out_len * 2) return false;
    for (size_t i = 0; i < out_len; ++i) {
        int hi = hex_val(hex[i * 2]);
        int lo = hex_val(hex[i * 2 + 1]);
        if (hi < 0 || lo < 0) return false;
        out[i] = static_cast<uint8_t>((hi << 4) | lo);
    }
    return true;
}

bool base64_encode(const uint8_t* in, size_t in_len, char* out, size_t out_cap, size_t* out_len) {
    size_t olen = 0;
    int rc = mbedtls_base64_encode(reinterpret_cast<unsigned char*>(out), out_cap, &olen, in, in_len);
    if (rc != 0) return false;
    if (out_len) *out_len = olen;
    return true;
}

bool base64_decode(const char* in, size_t in_len, uint8_t* out, size_t out_cap, size_t* out_len) {
    size_t olen = 0;
    int rc = mbedtls_base64_decode(out, out_cap, &olen,
                                   reinterpret_cast<const unsigned char*>(in), in_len);
    if (rc != 0) return false;
    if (out_len) *out_len = olen;
    return true;
}

bool sha256_verify_hex(const uint8_t digest[32], const char* expected_hex) {
    uint8_t expected[32];
    if (!hex_to_bytes(expected_hex, expected, 32)) return false;
    uint8_t diff = 0;
    for (int i = 0; i < 32; ++i) diff |= (digest[i] ^ expected[i]);
    return (diff == 0);
}

bool run_selftest(bool verbose) {
    bool ok = true;

    // KAT Vector 1: CMD REQ (must match Python cryptography output verbatim)
    static const char* kKey1Hex   = "00112233445566778899aabbccddeeff";
    static const char* kNonce1Hex = "a1b2c3d4e5f60718293a4b5c";
    static const char* kPt1       = "{\"cmd\":\"relay_trigger\",\"args\":{\"ch\":1}}";
    static const char* kFrame1Hex =
        "010101002a000000a1b2c3d4e5f60718293a4b5c"
        "3d95c3ccd2b4fe439009ccd82747510214c881876382d8bdfb5bd0e971c9879c9faba5ee19ff30"
        "2ea8cbd983af923a3590b12855c9248b";

    uint8_t key1[16], nonce1[12], frame[256], expected[256], pt_buf[128];
    size_t flen = 0, pt_len = 0;
    hex_to_bytes(kKey1Hex, key1, 16);
    hex_to_bytes(kNonce1Hex, nonce1, 12);
    hex_to_bytes(kFrame1Hex, expected, strlen(kFrame1Hex) / 2);

    bool v1 = seal_frame(key1, DIR_CLIENT_CMD, 1, 42, nonce1,
                         reinterpret_cast<const uint8_t*>(kPt1), strlen(kPt1),
                         frame, sizeof(frame), &flen) &&
              flen == strlen(kFrame1Hex) / 2 &&
              memcmp(frame, expected, flen) == 0;
    EnvelopeHeader hdr;
    v1 = v1 && open_frame(key1, frame, flen, &hdr, pt_buf, sizeof(pt_buf), &pt_len) &&
         pt_len == strlen(kPt1) && memcmp(pt_buf, kPt1, pt_len) == 0 &&
         hdr.counter == 42 && hdr.slot_id == 1;
    // Tamper check
    frame[flen - 1] ^= 0x01;
    bool tamper_ok = !open_frame(key1, frame, flen, &hdr, pt_buf, sizeof(pt_buf), &pt_len);
    v1 = v1 && tamper_ok;
    if (verbose) printf("  [KAT1] CMD REQ AES-128-GCM + tamper reject : %s\r\n", v1 ? "PASS" : "FAIL");
    ok = ok && v1;

    // KAT Vector 2: CMD RESP (resp_nonce[11] ^= 0xFF)
    static const char* kPt2 = "{\"ok\":true,\"ch\":1}";
    static const char* kFrame2Hex =
        "010201002a000000a1b2c3d4e5f60718293a4ba3"
        "e95d2cd0f3bc0bf6dd9dacf19df547295394"
        "8f2cb81e99a6861448067248aaeb7ec3";
    uint8_t nonce2[12];
    make_response_nonce(nonce1, nonce2);
    hex_to_bytes(kFrame2Hex, expected, strlen(kFrame2Hex) / 2);
    bool v2 = seal_frame(key1, DIR_ESP_RESP, 1, 42, nonce2,
                         reinterpret_cast<const uint8_t*>(kPt2), strlen(kPt2),
                         frame, sizeof(frame), &flen) &&
              flen == strlen(kFrame2Hex) / 2 &&
              memcmp(frame, expected, flen) == 0;
    if (verbose) printf("  [KAT2] CMD RESP nonce-flip AES-128-GCM   : %s\r\n", v2 ? "PASS" : "FAIL");
    ok = ok && v2;

    // KAT Vector 3: Slot 0 Pairing KDF + PairBind
    static const char* kNonce3Hex   = "102132435465768798a9bacb";
    static const char* kPairKeyHex  = "349c9d70ebfa80000c2f90d76aa4f414";
    static const char* kPt3         = "{\"cmd\":\"pair_bind\",\"args\":{\"name\":\"OwnerPhone\"}}";
    static const char* kFrame3Hex   =
        "0103000001000000102132435465768798a9bacb"
        "ab0a6f3546db5b14e782f62338b81a78123c6b583e9267c58933984a99c1458c4587b6ff190935fe8224ecc754567daa"
        "27230743111a3d7cbaf56d31de95b1d0";
    uint8_t nonce3[12], pair_key[16], exp_pk[16];
    hex_to_bytes(kNonce3Hex, nonce3, 12);
    hex_to_bytes(kPairKeyHex, exp_pk, 16);
    hex_to_bytes(kFrame3Hex, expected, strlen(kFrame3Hex) / 2);
    derive_pair_key("48291736", nonce3, pair_key);
    bool v3 = (memcmp(pair_key, exp_pk, 16) == 0) &&
              seal_frame(pair_key, DIR_PAIR_BIND, 0, 1, nonce3,
                         reinterpret_cast<const uint8_t*>(kPt3), strlen(kPt3),
                         frame, sizeof(frame), &flen) &&
              flen == strlen(kFrame3Hex) / 2 &&
              memcmp(frame, expected, flen) == 0;
    if (verbose) printf("  [KAT3] Slot 0 Pair KDF + PairBind        : %s\r\n", v3 ? "PASS" : "FAIL");
    ok = ok && v3;

    // Nonce pool single-use check
    uint8_t test_nonce[12];
    issue_challenge(test_nonce);
    bool v4 = consume_challenge(test_nonce) && !consume_challenge(test_nonce);
    if (verbose) printf("  [TEST] Challenge single-use anti-replay  : %s\r\n", v4 ? "PASS" : "FAIL");
    ok = ok && v4;

    if (verbose) printf("SELFTEST OVERALL: %s\r\n", ok ? "PASS" : "FAIL");
    return ok;
}

}  // namespace CryptoAuth
