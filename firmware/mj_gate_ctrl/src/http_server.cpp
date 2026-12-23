#include "http_server.h"
#include "audit_log.h"
#include "cmd_dispatcher.h"
#include "config_defaults.h"
#include "crypto_auth.h"
#include "key_store.h"
#include "net_manager.h"
#include "ota_manager.h"
#include "cJSON.h"
#include "esp_http_server.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "lwip/sockets.h"
#include <cstdio>
#include <cstdlib>
#include <cstring>

extern const uint8_t emergency_html_gz_start[] asm("_binary_emergency_html_gz_start");
extern const uint8_t emergency_html_gz_end[]   asm("_binary_emergency_html_gz_end");

namespace HttpServer {

namespace {

constexpr const char* TAG = "httpd";
httpd_handle_t s_server = nullptr;

bool is_proxied_request(httpd_req_t* req) {
    return httpd_req_get_hdr_value_len(req, "CF-Ray") > 0 ||
           httpd_req_get_hdr_value_len(req, "CF-Connecting-IP") > 0 ||
           httpd_req_get_hdr_value_len(req, "X-Forwarded-For") > 0;
}

SourceType detect_source(httpd_req_t* req) {
    if (is_proxied_request(req)) {
        return SourceType::REMOTE;
    }
    int sock = httpd_req_to_sockfd(req);
    struct sockaddr_in6 addr = {};
    socklen_t len = sizeof(addr);
    if (getsockname(sock, reinterpret_cast<struct sockaddr*>(&addr), &len) == 0) {
        uint32_t ip4 = addr.sin6_addr.un.u32_addr[3];
        // SoftAP subnet is 192.168.4.x
        if ((ip4 & 0x00FFFFFFu) == 0x0004A8C0u) return SourceType::AP;
    }
    return SourceType::LAN;
}

esp_err_t send_json(httpd_req_t* req, int status, const char* json_str) {
    if (status == 400) httpd_resp_set_status(req, "400 Bad Request");
    else if (status == 401) httpd_resp_set_status(req, "401 Unauthorized");
    else if (status == 403) httpd_resp_set_status(req, "403 Forbidden");
    else if (status == 404) httpd_resp_set_status(req, "404 Not Found");
    else if (status == 429) httpd_resp_set_status(req, "429 Too Many Requests");
    else if (status == 500) httpd_resp_set_status(req, "500 Internal Server Error");
    else httpd_resp_set_status(req, "200 OK");
    httpd_resp_set_type(req, "application/json");
    httpd_resp_set_hdr(req, "Cache-Control", "no-store");
    return httpd_resp_sendstr(req, json_str);
}

esp_err_t handle_info(httpd_req_t* req) {
    char dev_id[13];
    KeyStore::get_device_id(dev_id);
    cJSON* r = cJSON_CreateObject();
    cJSON_AddStringToObject(r, "device_id", dev_id);
    cJSON_AddStringToObject(r, "model", MJGATE_MODEL_NAME);
    cJSON_AddStringToObject(r, "fw", MJGATE_FW_VERSION);
    cJSON_AddNumberToObject(r, "proto", MJGATE_PROTO_VERSION);
    cJSON_AddBoolToObject(r, "pair_open", CmdDispatcher::is_pair_open());
    cJSON_AddBoolToObject(r, "slot0_bound", KeyStore::is_slot0_bound());
    cJSON_AddStringToObject(r, "link", NetManager::link_mode_str());
    cJSON_AddBoolToObject(r, "locked_out", CryptoAuth::is_locked_out());
    char* s = cJSON_PrintUnformatted(r);
    esp_err_t rc = s ? send_json(req, 200, s) : ESP_FAIL;
    cJSON_free(s);
    cJSON_Delete(r);
    return rc;
}

esp_err_t handle_challenge(httpd_req_t* req) {
    uint32_t lock_ms = 0;
    if (CryptoAuth::is_locked_out(&lock_ms)) {
        char buf[96];
        snprintf(buf, sizeof(buf), "{\"ok\":false,\"err\":\"%s\",\"retry_ms\":%lu}",
                 ERR_LOCKED_OUT, static_cast<unsigned long>(lock_ms));
        return send_json(req, 429, buf);
    }
    uint8_t nonce[12];
    CryptoAuth::issue_challenge(nonce);
    char nonce_b64[24] = {0};
    CryptoAuth::base64_encode(nonce, 12, nonce_b64, sizeof(nonce_b64));
    char buf[96];
    snprintf(buf, sizeof(buf), "{\"ok\":true,\"nonce\":\"%s\",\"ttl_ms\":%lu}",
             nonce_b64, static_cast<unsigned long>(CHALLENGE_TTL_MS));
    return send_json(req, 200, buf);
}

bool read_body_frame(httpd_req_t* req, uint8_t* frame_out, size_t cap, size_t* len_out, bool* was_json) {
    *was_json = false;
    if (req->content_len <= 0 || static_cast<size_t>(req->content_len) > cap * 2) return false;
    char ctype[64] = {0};
    httpd_req_get_hdr_value_str(req, "Content-Type", ctype, sizeof(ctype));
    bool is_json = (strstr(ctype, "json") != nullptr);
    *was_json = is_json;

    size_t raw_len = static_cast<size_t>(req->content_len);
    auto* raw = static_cast<uint8_t*>(malloc(raw_len + 1));
    if (!raw) return false;

    size_t got = 0;
    while (got < raw_len) {
        int n = httpd_req_recv(req, reinterpret_cast<char*>(raw + got), raw_len - got);
        if (n <= 0) {
            if (n == HTTPD_SOCK_ERR_TIMEOUT) continue;
            free(raw);
            return false;
        }
        got += static_cast<size_t>(n);
    }
    raw[got] = '\0';

    bool ok = false;
    if (is_json) {
        cJSON* j = cJSON_Parse(reinterpret_cast<const char*>(raw));
        if (j) {
            const cJSON* jf = cJSON_GetObjectItemCaseSensitive(j, "frame");
            if (cJSON_IsString(jf)) {
                ok = CryptoAuth::base64_decode(jf->valuestring, strlen(jf->valuestring),
                                               frame_out, cap, len_out);
            }
            cJSON_Delete(j);
        }
    } else {
        if (got <= cap) {
            memcpy(frame_out, raw, got);
            *len_out = got;
            ok = true;
        }
    }
    free(raw);
    return ok;
}

esp_err_t handle_encrypted_post(httpd_req_t* req) {
    uint32_t lock_ms = 0;
    if (CryptoAuth::is_locked_out(&lock_ms)) {
        char buf[96];
        snprintf(buf, sizeof(buf), "{\"ok\":false,\"err\":\"%s\",\"retry_ms\":%lu}",
                 ERR_LOCKED_OUT, static_cast<unsigned long>(lock_ms));
        return send_json(req, 429, buf);
    }

    auto* frame = static_cast<uint8_t*>(malloc(MAX_FRAME_LEN));
    auto* resp = static_cast<uint8_t*>(malloc(MAX_RESP_FRAME_LEN));
    if (!frame || !resp) {
        free(frame);
        free(resp);
        return send_json(req, 500, "{\"ok\":false,\"err\":\"ERR_INTERNAL\"}");
    }

    size_t flen = 0, rlen = 0;
    bool was_json = false;
    if (!read_body_frame(req, frame, MAX_FRAME_LEN, &flen, &was_json)) {
        free(frame);
        free(resp);
        return send_json(req, 400, "{\"ok\":false,\"err\":\"ERR_BAD_PARAM\"}");
    }

    bool ok = CmdDispatcher::handle_encrypted_frame(
        frame, flen, detect_source(req), resp, MAX_RESP_FRAME_LEN, &rlen);
    free(frame);

    esp_err_t rc = ESP_OK;
    if (!ok || rlen == 0) {
        rc = send_json(req, 401, "{\"ok\":false,\"err\":\"ERR_AUTH_FAILED\"}");
    } else if (was_json) {
        size_t b64_cap = ((rlen + 2) / 3) * 4 + 32;
        char* b64 = static_cast<char*>(malloc(b64_cap));
        if (b64 && CryptoAuth::base64_encode(resp, rlen, b64, b64_cap)) {
            httpd_resp_set_type(req, "application/json");
            httpd_resp_set_hdr(req, "Cache-Control", "no-store");
            httpd_resp_sendstr_chunk(req, "{\"ok\":true,\"frame\":\"");
            httpd_resp_sendstr_chunk(req, b64);
            httpd_resp_sendstr_chunk(req, "\"}");
            httpd_resp_sendstr_chunk(req, nullptr);
        } else {
            rc = send_json(req, 500, "{\"ok\":false,\"err\":\"ERR_INTERNAL\"}");
        }
        free(b64);
    } else {
        httpd_resp_set_type(req, "application/octet-stream");
        httpd_resp_set_hdr(req, "Cache-Control", "no-store");
        rc = httpd_resp_send(req, reinterpret_cast<const char*>(resp), static_cast<ssize_t>(rlen));
    }
    free(resp);
    return rc;
}

esp_err_t handle_pair_bind_http(httpd_req_t* req) {
    if (is_proxied_request(req)) {
        AuditLog::add(SourceType::REMOTE, 0, 0, "pair", "PAIR_REM_DENY");
        return send_json(req, 403, "{\"ok\":false,\"err\":\"ERR_FORBIDDEN\",\"msg\":\"pair_bind disallowed via remote proxy\"}");
    }
    return handle_encrypted_post(req);
}

esp_err_t handle_ota_upload(httpd_req_t* req) {
    char auth_hdr[512] = {0};
    if (httpd_req_get_hdr_value_str(req, "X-MJGate-Auth", auth_hdr, sizeof(auth_hdr)) != ESP_OK) {
        return send_json(req, 401, "{\"ok\":false,\"err\":\"ERR_AUTH_FAILED\",\"msg\":\"missing X-MJGate-Auth\"}");
    }

    uint8_t auth_frame[384];
    size_t auth_len = 0;
    if (!CryptoAuth::base64_decode(auth_hdr, strlen(auth_hdr), auth_frame, sizeof(auth_frame), &auth_len)) {
        return send_json(req, 401, "{\"ok\":false,\"err\":\"ERR_AUTH_FAILED\",\"msg\":\"bad base64\"}");
    }

    CmdDispatcher::OtaAuthCtx ctx;
    const char* err = nullptr;
    if (!CmdDispatcher::authorize_ota_upload(auth_frame, auth_len, detect_source(req), &ctx, &err)) {
        int code = (err && strcmp(err, ERR_FORBIDDEN) == 0) ? 403 :
                   (err && strcmp(err, ERR_LOCKED_OUT) == 0) ? 429 : 401;
        char buf[96];
        snprintf(buf, sizeof(buf), "{\"ok\":false,\"err\":\"%s\"}", err ? err : ERR_AUTH_FAILED);
        return send_json(req, code, buf);
    }

    if (static_cast<size_t>(req->content_len) != ctx.size) {
        return send_json(req, 400, "{\"ok\":false,\"err\":\"ERR_BAD_PARAM\",\"msg\":\"content-length mismatch\"}");
    }

    if (!OtaManager::begin_upload(ctx.size, ctx.sha256, &err)) {
        char buf[128];
        snprintf(buf, sizeof(buf), "{\"ok\":false,\"err\":\"%s\",\"msg\":\"%s\"}",
                 err ? err : ERR_OTA_FAILED, OtaManager::last_error());
        return send_json(req, 500, buf);
    }

    uint8_t buf[2048];
    size_t remaining = ctx.size;
    bool ok = true;
    while (remaining > 0) {
        size_t chunk = (remaining > sizeof(buf)) ? sizeof(buf) : remaining;
        int n = httpd_req_recv(req, reinterpret_cast<char*>(buf), chunk);
        if (n <= 0) {
            if (n == HTTPD_SOCK_ERR_TIMEOUT) continue;
            ok = false;
            break;
        }
        if (!OtaManager::write_upload(buf, static_cast<size_t>(n))) {
            ok = false;
            break;
        }
        remaining -= static_cast<size_t>(n);
    }

    char resp_json[160];
    if (!ok) {
        OtaManager::abort_upload();
        snprintf(resp_json, sizeof(resp_json), "{\"ok\":false,\"err\":\"%s\",\"msg\":\"upload interrupted\"}", ERR_OTA_FAILED);
    } else if (!OtaManager::finish_upload(&err)) {
        snprintf(resp_json, sizeof(resp_json), "{\"ok\":false,\"err\":\"%s\",\"msg\":\"%s\"}",
                 err ? err : ERR_OTA_FAILED, OtaManager::last_error());
    } else {
        AuditLog::add(detect_source(req), 0, ctx.slot_id, ctx.actor, "OTA_UPLOAD_OK");
        snprintf(resp_json, sizeof(resp_json), "{\"ok\":true,\"state\":\"SUCCESS\",\"reboot_ms\":1500}");
        OtaManager::schedule_reboot(1500);
    }

    uint8_t enc_resp[384];
    size_t enc_len = 0;
    if (CmdDispatcher::seal_error_or_json(ctx.key, DIR_ESP_RESP, ctx.slot_id, ctx.counter,
                                          ctx.req_nonce, resp_json, enc_resp, sizeof(enc_resp), &enc_len)) {
        httpd_resp_set_type(req, "application/octet-stream");
        httpd_resp_set_hdr(req, "Cache-Control", "no-store");
        return httpd_resp_send(req, reinterpret_cast<const char*>(enc_resp), static_cast<ssize_t>(enc_len));
    }
    return send_json(req, ok ? 200 : 500, resp_json);
}

esp_err_t handle_web_ui(httpd_req_t* req) {
    if (is_proxied_request(req)) {
        return send_json(req, 403, "{\"ok\":false,\"err\":\"ERR_FORBIDDEN\",\"msg\":\"web ui disallowed via remote proxy\"}");
    }
    const size_t gz_len = static_cast<size_t>(emergency_html_gz_end - emergency_html_gz_start);
    httpd_resp_set_status(req, "200 OK");
    httpd_resp_set_type(req, "text/html; charset=utf-8");
    httpd_resp_set_hdr(req, "Content-Encoding", "gzip");
    httpd_resp_set_hdr(req, "Cache-Control", "no-store");
    httpd_resp_set_hdr(req, "X-Content-Type-Options", "nosniff");
    httpd_resp_set_hdr(req, "X-Frame-Options", "DENY");
    httpd_resp_set_hdr(req, "Content-Security-Policy",
                       "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src data:;");
    return httpd_resp_send(req, reinterpret_cast<const char*>(emergency_html_gz_start),
                           static_cast<ssize_t>(gz_len));
}

esp_err_t handle_favicon(httpd_req_t* req) {
    if (is_proxied_request(req)) {
        return send_json(req, 403, "{\"ok\":false,\"err\":\"ERR_FORBIDDEN\"}");
    }
    httpd_resp_set_status(req, "204 No Content");
    httpd_resp_set_hdr(req, "Cache-Control", "public, max-age=86400");
    return httpd_resp_send(req, nullptr, 0);
}

esp_err_t handle_not_found(httpd_req_t* req, httpd_err_code_t) {
    if (is_proxied_request(req)) {
        return send_json(req, 403, "{\"ok\":false,\"err\":\"ERR_FORBIDDEN\"}");
    }
    if (strncmp(req->uri, "/api/", 5) == 0) {
        return send_json(req, 404, "{\"ok\":false,\"err\":\"ERR_NOT_FOUND\"}");
    }
    if (detect_source(req) == SourceType::AP) {
        httpd_resp_set_status(req, "302 Found");
        httpd_resp_set_hdr(req, "Location", "http://192.168.4.1/");
        httpd_resp_set_hdr(req, "Cache-Control", "no-store");
        return httpd_resp_sendstr(req, "Redirecting to http://192.168.4.1/");
    }
    return send_json(req, 404, "{\"ok\":false,\"err\":\"ERR_NOT_FOUND\"}");
}

}  // namespace

void init() {
    httpd_config_t cfg = HTTPD_DEFAULT_CONFIG();
    cfg.server_port = HTTP_SERVER_PORT;
    cfg.stack_size = 8192;
    cfg.max_open_sockets = 7;
    cfg.max_uri_handlers = 12;
    cfg.lru_purge_enable = true;
    cfg.recv_wait_timeout = 10;
    cfg.send_wait_timeout = 10;
    cfg.max_req_hdr_len = 4096;

    if (httpd_start(&s_server, &cfg) != ESP_OK) {
        ESP_LOGE(TAG, "httpd_start failed");
        return;
    }

    httpd_uri_t u_root = {};
    u_root.uri = "/";
    u_root.method = HTTP_GET;
    u_root.handler = handle_web_ui;
    httpd_register_uri_handler(s_server, &u_root);

    httpd_uri_t u_fav = {};
    u_fav.uri = "/favicon.ico";
    u_fav.method = HTTP_GET;
    u_fav.handler = handle_favicon;
    httpd_register_uri_handler(s_server, &u_fav);

    httpd_register_err_handler(s_server, HTTPD_404_NOT_FOUND, handle_not_found);

    httpd_uri_t u_info = {};
    u_info.uri = "/api/info";
    u_info.method = HTTP_GET;
    u_info.handler = handle_info;
    httpd_register_uri_handler(s_server, &u_info);

    httpd_uri_t u_chal = {};
    u_chal.uri = "/api/challenge";
    u_chal.method = HTTP_GET;
    u_chal.handler = handle_challenge;
    httpd_register_uri_handler(s_server, &u_chal);

    httpd_uri_t u_pair = {};
    u_pair.uri = "/api/pair/bind";
    u_pair.method = HTTP_POST;
    u_pair.handler = handle_pair_bind_http;
    httpd_register_uri_handler(s_server, &u_pair);

    httpd_uri_t u_cmd = {};
    u_cmd.uri = "/api/cmd";
    u_cmd.method = HTTP_POST;
    u_cmd.handler = handle_encrypted_post;
    httpd_register_uri_handler(s_server, &u_cmd);

    httpd_uri_t u_ota = {};
    u_ota.uri = "/api/ota/upload";
    u_ota.method = HTTP_POST;
    u_ota.handler = handle_ota_upload;
    httpd_register_uri_handler(s_server, &u_ota);
}

}  // namespace HttpServer
