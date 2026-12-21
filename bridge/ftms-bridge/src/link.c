/*
 * The TCP link to STRIDE (protocol/BRIDGE.md).
 *
 * Connects to the configured host, answers STRIDE's challenge with an HMAC of
 * the nonce, then relays: Bluetooth state and Control Point writes out,
 * values and notifications in. Any message is proof of life; after 1 s of
 * sending nothing we send HB, and after 3 s of hearing nothing the link is
 * dead. A dead or refused link is retried, and the app's Bluetooth link is
 * kept throughout (see ble.c).
 */
#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "bridge.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "lwip/netdb.h"
#include "lwip/sockets.h"
#include "mbedtls/md.h"

#define HB_AFTER_MS 1000
#define DEAD_AFTER_MS 3000
#define RETRY_MS 2000
#define RETRY_DENIED_MS 15000

static SemaphoreHandle_t send_lock;
static int sock = -1;
static volatile bool up;
static int64_t last_tx_ms;

static int64_t now_ms(void) { return esp_timer_get_time() / 1000; }

bool link_is_up(void) { return up; }

/* Send a line whatever the state; for the handshake. */
static bool send_raw(const char *line) {
    bool ok = false;
    xSemaphoreTake(send_lock, portMAX_DELAY);
    if (sock >= 0) {
        int n = strlen(line), off = 0;
        while (off < n) {
            int w = send(sock, line + off, n - off, 0);
            if (w <= 0) break;
            off += w;
        }
        ok = off == n && send(sock, "\n", 1, 0) == 1;
        if (ok) last_tx_ms = now_ms();
    }
    xSemaphoreGive(send_lock);
    return ok;
}

bool link_send(const char *fmt, ...) {
    if (!up) return false;
    char line[200];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    return send_raw(line);
}

static void link_close(const char *why) {
    xSemaphoreTake(send_lock, portMAX_DELAY);
    if (sock >= 0) { close(sock); sock = -1; }
    xSemaphoreGive(send_lock);
    bool was = up;
    up = false;
    logf_("link: closed (%s)", why);
    if (was) ble_link_changed(false);
}

static int connect_stride(void) {
    struct addrinfo hints = {.ai_family = AF_INET, .ai_socktype = SOCK_STREAM}, *res = NULL;
    char port[8];
    snprintf(port, sizeof port, "%d", cfg.port);
    if (getaddrinfo(cfg.host, port, &hints, &res) || !res) {
        logf_("link: cannot resolve %s", cfg.host);
        return -1;
    }
    int s = socket(AF_INET, SOCK_STREAM, 0);
    if (s < 0) { freeaddrinfo(res); return -1; }
    struct timeval tv = {.tv_sec = 3};
    setsockopt(s, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
    int rc = connect(s, res->ai_addr, res->ai_addrlen);
    freeaddrinfo(res);
    if (rc) { close(s); return -1; }
    tv = (struct timeval){.tv_usec = 200 * 1000}; /* short reads, to run timers */
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    int one = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    return s;
}

/* HMAC-SHA256(secret, nonce bytes), as hex. */
static bool answer(const char *nonce_hex, char *mac_hex) {
    uint8_t nonce[64], mac[32];
    int n = hex_decode(nonce_hex, nonce, sizeof nonce);
    if (n <= 0) return false;
    const mbedtls_md_info_t *md = mbedtls_md_info_from_type(MBEDTLS_MD_SHA256);
    if (mbedtls_md_hmac(md, (const uint8_t *)cfg.secret, strlen(cfg.secret), nonce, n, mac)) return false;
    hex_encode(mac, sizeof mac, mac_hex);
    return true;
}

/* One line from STRIDE. Returns false if the link should close. */
static bool handle(char *line, int *retry_ms) {
    char *argv[4] = {0};
    int argc = 0;
    for (char *t = strtok(line, " "); t && argc < 4; t = strtok(NULL, " ")) argv[argc++] = t;
    if (!argc) return true;

    if (!strcmp(argv[0], "STRIDE") && argc >= 3) {
        if (atoi(argv[1]) != BRIDGE_PROTO)
            logf_("link: STRIDE speaks protocol %s, this bridge %d", argv[1], BRIDGE_PROTO);
        char mac[65], hello[120];
        if (!answer(argv[2], mac)) { logf_("link: bad challenge"); return false; }
        snprintf(hello, sizeof hello, "HELLO %d %s %s", BRIDGE_PROTO, BRIDGE_FIRMWARE, mac);
        return send_raw(hello);
    }
    if (!strcmp(argv[0], "OK")) {
        up = true;
        logf_("link: STRIDE accepted the bridge");
        ble_link_changed(true);
        ble_report_state();
        return true;
    }
    if (!strcmp(argv[0], "DENY")) {
        logf_("link: STRIDE refused the bridge (%s)", argc > 1 ? argv[1] : "no reason");
        *retry_ms = RETRY_DENIED_MS;
        return false;
    }
    if (!up) return true; /* nothing else counts before OK */
    if ((!strcmp(argv[0], "VALUE") || !strcmp(argv[0], "NOTIFY")) && argc >= 3) {
        uint8_t b[32];
        int n = hex_decode(argv[2], b, sizeof b);
        unsigned uuid = strtoul(argv[1], NULL, 16);
        if (n < 0 || !uuid) { logf_("link: bad %s line", argv[0]); return true; }
        ble_set_value(uuid, b, n, argv[0][0] == 'N');
        return true;
    }
    if (!strcmp(argv[0], "HB")) return true;
    logf_("link: ignoring '%s'", argv[0]);
    return true;
}

static void link_task(void *arg) {
    char buf[512];
    for (;;) {
        if (!wifi_wait_connected(5000)) continue;
        int retry_ms = RETRY_MS;
        int s = connect_stride();
        if (s < 0) {
            logf_("link: cannot reach STRIDE at %s:%d", cfg.host, cfg.port);
            vTaskDelay(pdMS_TO_TICKS(retry_ms));
            continue;
        }
        xSemaphoreTake(send_lock, portMAX_DELAY);
        sock = s;
        xSemaphoreGive(send_lock);
        logf_("link: connected to %s:%d", cfg.host, cfg.port);
        int64_t last_rx = now_ms();
        last_tx_ms = now_ms();
        int have = 0;
        const char *why = "STRIDE closed it";
        for (;;) {
            int r = recv(s, buf + have, sizeof buf - 1 - have, 0);
            if (r == 0) break;
            if (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK) { why = "receive error"; break; }
            if (r > 0) {
                last_rx = now_ms();
                have += r;
                buf[have] = 0;
                char *start = buf, *nl;
                bool keep = true;
                while (keep && (nl = strchr(start, '\n'))) {
                    *nl = 0;
                    if (nl > start && nl[-1] == '\r') nl[-1] = 0;
                    keep = handle(start, &retry_ms);
                    start = nl + 1;
                }
                if (!keep) { why = "ended by us"; break; }
                have -= start - buf;
                memmove(buf, start, have);
                if (have >= sizeof buf - 1) { why = "line too long"; break; }
            }
            int64_t t = now_ms();
            if (t - last_rx > DEAD_AFTER_MS) { why = "nothing heard for 3 s"; break; }
            if (t - last_tx_ms > HB_AFTER_MS && !send_raw("HB")) { why = "send failed"; break; }
        }
        link_close(why);
        vTaskDelay(pdMS_TO_TICKS(retry_ms));
    }
}

void link_start(void) {
    send_lock = xSemaphoreCreateMutex();
    xTaskCreate(link_task, "link", 6144, NULL, 5, NULL);
}
