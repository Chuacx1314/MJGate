#include "captive_dns.h"
#include "net_manager.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "lwip/sockets.h"
#include <cerrno>
#include <cstring>

namespace CaptiveDns {

namespace {

constexpr const char* TAG = "captive_dns";
constexpr uint16_t kDnsPort = 53;
// 192.168.4.0/24 in network byte order on little-endian ESP32
constexpr uint32_t kApSubnetMask = 0x00FFFFFFu;
constexpr uint32_t kApSubnetNet  = 0x0004A8C0u;

void dns_task(void*) {
    int sock = -1;
    uint8_t buf[512];

    for (;;) {
        if (!NetManager::is_ap_active()) {
            if (sock >= 0) {
                close(sock);
                sock = -1;
                ESP_LOGI(TAG, "stopped (SoftAP inactive)");
            }
            vTaskDelay(pdMS_TO_TICKS(1000));
            continue;
        }

        if (sock < 0) {
            sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
            if (sock < 0) {
                ESP_LOGW(TAG, "socket() failed errno=%d", errno);
                vTaskDelay(pdMS_TO_TICKS(1000));
                continue;
            }
            int reuse = 1;
            setsockopt(sock, SOL_SOCKET, SO_REUSEADDR, &reuse, sizeof(reuse));
            struct timeval tv = {};
            tv.tv_sec = 1;
            tv.tv_usec = 0;
            setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));

            struct sockaddr_in addr = {};
            addr.sin_family = AF_INET;
            addr.sin_addr.s_addr = htonl(INADDR_ANY);
            addr.sin_port = htons(kDnsPort);
            if (bind(sock, reinterpret_cast<struct sockaddr*>(&addr), sizeof(addr)) != 0) {
                ESP_LOGW(TAG, "bind(:53) failed errno=%d", errno);
                close(sock);
                sock = -1;
                vTaskDelay(pdMS_TO_TICKS(1000));
                continue;
            }
            ESP_LOGI(TAG, "listening on UDP :53 for SoftAP 192.168.4.0/24");
        }

        struct sockaddr_in src = {};
        socklen_t srclen = sizeof(src);
        int n = recvfrom(sock, buf, sizeof(buf) - 16, 0,
                         reinterpret_cast<struct sockaddr*>(&src), &srclen);
        if (n < 12) continue;

        // Strict subnet isolation: answer ONLY clients on SoftAP 192.168.4.0/24
        if ((src.sin_addr.s_addr & kApSubnetMask) != kApSubnetNet) continue;

        // Must be standard query (QR == 0) with at least 1 question
        if ((buf[2] & 0x80) != 0) continue;
        uint16_t qdcount = (static_cast<uint16_t>(buf[4]) << 8) | buf[5];
        if (qdcount == 0) continue;

        // Bounds-checked skip of first QNAME
        size_t pos = 12;
        bool valid = false;
        while (pos < static_cast<size_t>(n)) {
            uint8_t llen = buf[pos];
            if (llen == 0) {
                pos++;
                valid = true;
                break;
            }
            if (llen >= 64 || pos + 1 + llen >= static_cast<size_t>(n)) {
                break;
            }
            pos += 1 + llen;
        }
        if (!valid || pos + 4 > static_cast<size_t>(n)) continue;

        uint16_t qtype  = (static_cast<uint16_t>(buf[pos]) << 8) | buf[pos + 1];
        uint16_t qclass = (static_cast<uint16_t>(buf[pos + 2]) << 8) | buf[pos + 3];
        if ((qclass != 1 && qclass != 255) || (qtype != 1 && qtype != 255)) continue;

        size_t q_end = pos + 4;
        if (q_end + 16 > sizeof(buf)) continue;

        // Standard NOERROR response, 1 question echoed, 1 A-record answer -> 192.168.4.1 (TTL=30s)
        buf[2] = 0x81;
        buf[3] = 0x80;
        buf[4] = 0x00; buf[5] = 0x01;  // QDCOUNT = 1
        buf[6] = 0x00; buf[7] = 0x01;  // ANCOUNT = 1
        buf[8] = 0x00; buf[9] = 0x00;  // NSCOUNT = 0
        buf[10] = 0x00; buf[11] = 0x00;  // ARCOUNT = 0

        uint8_t* ans = buf + q_end;
        ans[0] = 0xC0; ans[1] = 0x0C;  // Name pointer to offset 12
        ans[2] = 0x00; ans[3] = 0x01;  // TYPE A
        ans[4] = 0x00; ans[5] = 0x01;  // CLASS IN
        ans[6] = 0x00; ans[7] = 0x00; ans[8] = 0x00; ans[9] = 0x1E;  // TTL 30s
        ans[10] = 0x00; ans[11] = 0x04;  // RDLENGTH 4
        ans[12] = 192; ans[13] = 168; ans[14] = 4; ans[15] = 1;

        sendto(sock, buf, q_end + 16, 0,
               reinterpret_cast<struct sockaddr*>(&src), srclen);
    }
}

}  // namespace

void init() {
    xTaskCreate(dns_task, "captive_dns", 3072, nullptr, 3, nullptr);
}

}  // namespace CaptiveDns
