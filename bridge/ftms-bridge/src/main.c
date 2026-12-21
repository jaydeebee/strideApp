/*
 * Configuration and Wi-Fi.
 *
 * Settings live in NVS and are set over the USB serial console:
 *   set ssid <name>       set pass <password>     set host <STRIDE address>
 *   set port <n>          set secret <text>       show    reboot    ?
 * A change is saved at once and applies after `reboot`.
 */
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "bridge.h"
#include "driver/usb_serial_jtag.h"
#include "driver/usb_serial_jtag_vfs.h"
#include "esp_event.h"
#include "esp_netif.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "nvs.h"
#include "nvs_flash.h"

bridge_cfg_t cfg;

static SemaphoreHandle_t log_lock;
static EventGroupHandle_t wifi_events;
#define WIFI_UP BIT0

/* ---- logging and hex ---------------------------------------------------- */

void logf_(const char *fmt, ...) {
    if (log_lock) xSemaphoreTake(log_lock, portMAX_DELAY);
    printf("[%8.3f] ", esp_timer_get_time() / 1e6);
    va_list ap;
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    printf("\n");
    fflush(stdout);
    if (log_lock) xSemaphoreGive(log_lock);
}

void hex_encode(const uint8_t *b, int n, char *out) {
    static const char d[] = "0123456789ABCDEF";
    for (int i = 0; i < n; i++) {
        out[2 * i] = d[b[i] >> 4];
        out[2 * i + 1] = d[b[i] & 15];
    }
    out[2 * n] = 0;
}

static int nibble(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

int hex_decode(const char *s, uint8_t *out, int max) {
    int n = strlen(s);
    if (n % 2 || n / 2 > max) return -1;
    for (int i = 0; i < n / 2; i++) {
        int hi = nibble(s[2 * i]), lo = nibble(s[2 * i + 1]);
        if (hi < 0 || lo < 0) return -1;
        out[i] = hi << 4 | lo;
    }
    return n / 2;
}

/* ---- configuration ------------------------------------------------------ */

static void get_str(nvs_handle_t h, const char *key, char *out, size_t size) {
    size_t len = size;
    if (nvs_get_str(h, key, out, &len) != ESP_OK) out[0] = 0;
}

static void cfg_load(void) {
    memset(&cfg, 0, sizeof cfg);
    cfg.port = BRIDGE_DEFAULT_PORT;
    nvs_handle_t h;
    if (nvs_open("bridge", NVS_READONLY, &h) != ESP_OK) return;
    get_str(h, "ssid", cfg.ssid, sizeof cfg.ssid);
    get_str(h, "pass", cfg.pass, sizeof cfg.pass);
    get_str(h, "host", cfg.host, sizeof cfg.host);
    get_str(h, "secret", cfg.secret, sizeof cfg.secret);
    int32_t port;
    if (nvs_get_i32(h, "port", &port) == ESP_OK) cfg.port = port;
    nvs_close(h);
}

static bool cfg_save_str(const char *key, const char *value) {
    nvs_handle_t h;
    if (nvs_open("bridge", NVS_READWRITE, &h) != ESP_OK) return false;
    bool ok = nvs_set_str(h, key, value) == ESP_OK && nvs_commit(h) == ESP_OK;
    nvs_close(h);
    return ok;
}

static bool cfg_save_port(int port) {
    nvs_handle_t h;
    if (nvs_open("bridge", NVS_READWRITE, &h) != ESP_OK) return false;
    bool ok = nvs_set_i32(h, "port", port) == ESP_OK && nvs_commit(h) == ESP_OK;
    nvs_close(h);
    return ok;
}

static void cfg_show(void) {
    logf_("ssid   %s", cfg.ssid[0] ? cfg.ssid : "(not set)");
    if (cfg.pass[0]) logf_("pass   (set, %d characters)", (int)strlen(cfg.pass));
    else logf_("pass   (not set)");
    logf_("host   %s", cfg.host[0] ? cfg.host : "(not set)");
    logf_("port   %d", cfg.port);
    logf_("secret %s", cfg.secret[0] ? "(set)" : "(not set)");
    logf_("wifi   %s, STRIDE link %s", wifi_wait_connected(0) ? "connected" : "not connected",
          link_is_up() ? "up" : "down");
}

/* ---- the console -------------------------------------------------------- */

static void console_task(void *arg) {
    char line[160];
    for (;;) {
        if (!fgets(line, sizeof line, stdin)) { vTaskDelay(pdMS_TO_TICKS(50)); continue; }
        line[strcspn(line, "\r\n")] = 0;
        if (!line[0]) continue;
        if (!strncmp(line, "set ", 4)) {
            char *key = line + 4, *value = strchr(key, ' ');
            if (!value) { logf_("usage: set <ssid|pass|host|port|secret> <value>"); continue; }
            *value++ = 0;
            bool ok;
            if (!strcmp(key, "port")) {
                int port = atoi(value);
                ok = port > 0 && port < 65536 && cfg_save_port(port);
            } else if (!strcmp(key, "ssid") || !strcmp(key, "pass") || !strcmp(key, "host") ||
                       !strcmp(key, "secret")) {
                ok = cfg_save_str(key, value);
            } else {
                logf_("unknown setting '%s'", key);
                continue;
            }
            logf_(ok ? "%s saved; type reboot to apply" : "could not save %s", key);
        } else if (!strcmp(line, "show")) {
            cfg_show();
        } else if (!strcmp(line, "reboot")) {
            logf_("rebooting");
            vTaskDelay(pdMS_TO_TICKS(100));
            esp_restart();
        } else if (strlen(line) <= 12) {
            /* Longer lines are the monitor's own messages; ignore them. */
            logf_("commands: set ssid|pass|host|port|secret <value>, show, reboot");
        }
    }
}

/* ---- Wi-Fi -------------------------------------------------------------- */

bool wifi_wait_connected(int timeout_ms) {
    if (!wifi_events) return false;
    return xEventGroupWaitBits(wifi_events, WIFI_UP, pdFALSE, pdTRUE,
                               timeout_ms ? pdMS_TO_TICKS(timeout_ms) : 0) & WIFI_UP;
}

static void wifi_event(void *arg, esp_event_base_t base, int32_t id, void *data) {
    if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
        esp_wifi_connect();
    } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
        static int last_reason, attempts;
        bool was = xEventGroupGetBits(wifi_events) & WIFI_UP;
        xEventGroupClearBits(wifi_events, WIFI_UP);
        wifi_event_sta_disconnected_t *d = data;
        attempts = was ? 0 : attempts + 1;
        /* Say why, when the reason changes and every 10th try after. */
        if (was || d->reason != last_reason || attempts % 10 == 0) {
            const char *why =
                d->reason == WIFI_REASON_NO_AP_FOUND ? "network not found (2.4 GHz only)" :
                d->reason == WIFI_REASON_AUTH_FAIL ||
                d->reason == WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT ||
                d->reason == WIFI_REASON_HANDSHAKE_TIMEOUT ? "wrong password?" :
                d->reason == WIFI_REASON_NO_AP_FOUND_W_COMPATIBLE_SECURITY ? "network security not supported" :
                "";
            logf_("wifi: %s (reason %d%s%s), retrying", was ? "disconnected" : "could not connect",
                  d->reason, why[0] ? ", " : "", why);
        }
        last_reason = d->reason;
        vTaskDelay(pdMS_TO_TICKS(1000));
        esp_wifi_connect();
    } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
        ip_event_got_ip_t *e = data;
        logf_("wifi: connected to \"%s\" as " IPSTR, cfg.ssid, IP2STR(&e->ip_info.ip));
        xEventGroupSetBits(wifi_events, WIFI_UP);
    }
}

static void wifi_start(void) {
    wifi_events = xEventGroupCreate();
    if (!cfg.ssid[0]) { logf_("wifi: no ssid set (set ssid <name>)"); return; }
    esp_netif_init();
    esp_event_loop_create_default();
    esp_netif_create_default_wifi_sta();
    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    esp_wifi_init(&init);
    esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, wifi_event, NULL);
    esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, wifi_event, NULL);
    wifi_config_t wc = {0};
    strncpy((char *)wc.sta.ssid, cfg.ssid, sizeof wc.sta.ssid);
    strncpy((char *)wc.sta.password, cfg.pass, sizeof wc.sta.password);
    esp_wifi_set_mode(WIFI_MODE_STA);
    esp_wifi_set_config(WIFI_IF_STA, &wc);
    esp_wifi_start();
    logf_("wifi: connecting to \"%s\"", cfg.ssid);
}

void app_main(void) {
    log_lock = xSemaphoreCreateMutex();
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        nvs_flash_erase();
        nvs_flash_init();
    }
    cfg_load();

    usb_serial_jtag_driver_config_t ucfg = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    usb_serial_jtag_driver_install(&ucfg);
    usb_serial_jtag_vfs_use_driver();
    setvbuf(stdin, NULL, _IONBF, 0);

    logf_("STRIDE bridge %s, protocol %d. Type ? for commands.", BRIDGE_FIRMWARE, BRIDGE_PROTO);
    xTaskCreate(console_task, "console", 4096, NULL, 4, NULL);
    ble_start();
    wifi_start();
    if (!cfg.host[0] || !cfg.secret[0])
        logf_("link: set host and secret to reach STRIDE");
    else
        link_start();
}
