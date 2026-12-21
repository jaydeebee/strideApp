/*
 * The bridge: a Bluetooth FTMS treadmill whose contents come from STRIDE.
 * See protocol/BRIDGE.md. Three parts:
 *   main.c  configuration (serial console, NVS), Wi-Fi
 *   ble.c   the FTMS peripheral: GATT table, advertising, the app's link
 *   link.c  the TCP link to STRIDE: authentication, liveness, messages
 * The bridge interprets nothing: Control Point writes go to STRIDE as raw
 * bytes, and STRIDE supplies every value the app reads or is notified of.
 */
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define BRIDGE_PROTO 1
#define BRIDGE_FIRMWARE "0.1"
#define BRIDGE_NAME "STRIDE FTMS"
#define BRIDGE_DEFAULT_PORT 5741

typedef struct {
    char ssid[33];
    char pass[65];
    char host[64];
    int port;
    char secret[65];
} bridge_cfg_t;

extern bridge_cfg_t cfg;

/* main.c */
void logf_(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
bool wifi_wait_connected(int timeout_ms);
/* Lowercase-insensitive hex helpers. hex_encode writes 2n chars + NUL. */
void hex_encode(const uint8_t *b, int n, char *out);
int hex_decode(const char *s, uint8_t *out, int max); /* bytes, or -1 */

/* ble.c */
void ble_start(void);
/* The link to STRIDE came up (authenticated) or went down. */
void ble_link_changed(bool up);
/* STRIDE supplied a value: store it for reads, and notify if asked. */
void ble_set_value(uint16_t uuid, const uint8_t *b, int n, bool notify);
/* Tell STRIDE the current Bluetooth state (after it reconnects). */
void ble_report_state(void);

/* link.c */
void link_start(void);
bool link_is_up(void);
/* Send one message line to STRIDE (no newline). False if the link is down. */
bool link_send(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
