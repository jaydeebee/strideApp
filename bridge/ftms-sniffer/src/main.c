/*
 * FTMS sniffer: find out what a fitness app (Runna, first) asks of a treadmill.
 *
 * The TinyS3 advertises as a Bluetooth FTMS treadmill with the X22i's limits.
 * Every read, subscription and Control Point command the app sends is logged
 * over USB serial, decoded, with a timestamp. The "treadmill" is simulated: it
 * obeys every command at once and reports that back, so the app behaves as it
 * would against a real machine. Nothing here touches the real treadmill; the
 * person mirrors the commands on the console by hand.
 *
 * Typed commands on the serial console play the person on the belt, so we can
 * see how the app reacts to being overridden:
 *   s <mph>   speed changed on the console     i <pct>  incline changed
 *   p         paused on the console            x        stopped on the console
 *   r         started/resumed on the console   k        safety key pulled
 *   l         control permission lost          d        drop the connection
 *   ?         show state
 */
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "driver/usb_serial_jtag.h"
#include "esp_timer.h"
#include "driver/usb_serial_jtag_vfs.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "nvs_flash.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

#define DEVICE_NAME "TinyS3 FTMS"

/* The X22i's limits, as STRIDE reads them from the board. */
#define MIN_KPH_X100 80
#define MAX_KPH_X100 1931
#define KPH_STEP_X100 10
#define MIN_GRADE_X10 (-60)
#define MAX_GRADE_X10 400
#define GRADE_STEP_X10 5
/* What the X22i's own START key runs at. */
#define START_KPH_X100 160

#define UUID_FTMS 0x1826
#define UUID_FEATURE 0x2ACC
#define UUID_TREADMILL_DATA 0x2ACD
#define UUID_TRAINING_STATUS 0x2AD3
#define UUID_SPEED_RANGE 0x2AD4
#define UUID_INCLINE_RANGE 0x2AD5
#define UUID_CONTROL_POINT 0x2AD9
#define UUID_MACHINE_STATUS 0x2ADA

/* Training Status values used here. */
#define TS_IDLE 0x01
#define TS_MANUAL 0x0D

/* Control Point result codes. */
#define CP_SUCCESS 0x01
#define CP_NOT_SUPPORTED 0x02
#define CP_INVALID_PARAM 0x03

static SemaphoreHandle_t lock;
static uint16_t conn = BLE_HS_CONN_HANDLE_NONE;
static uint8_t own_addr_type;
static uint16_t h_data, h_training, h_cp, h_status, h_svc_changed;
static bool sub_data, sub_training, sub_cp, sub_status;

/* The simulated machine. */
static int kph_x100;      /* belt speed */
static int last_kph_x100; /* speed to resume at */
static int grade_x10;
static bool running;
static bool controlled; /* the app holds control */
/* The app's workout, as Training Status reports it: begun by the app's
 * Start, ended by its Stop or by the link dropping. Deliberately not the
 * belt: Runna only attaches to a machine reporting Idle, so a reconnecting
 * Runna must see Idle even though the belt is still turning. */
static bool app_session;
static double distance_m;
static uint32_t elapsed_s;

/* ---- logging ------------------------------------------------------------ */

static void logf_(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void logf_(const char *fmt, ...) {
    double t = esp_timer_get_time() / 1e6;
    printf("[%8.3f] ", t);
    va_list ap;
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    printf("\n");
    fflush(stdout);
}

static const char *hex(const uint8_t *b, int n) {
    static char out[3 * 64 + 1];
    int o = 0;
    for (int i = 0; i < n && i < 64; i++) o += sprintf(out + o, "%02X ", b[i]);
    if (o) out[o - 1] = 0; else out[0] = 0;
    return out;
}

static double mph(int kph100) { return kph100 / 100.0 / 1.609344; }

static const char *chr_name(uint16_t handle) {
    if (handle == h_data) return "Treadmill Data";
    if (handle == h_training) return "Training Status";
    if (handle == h_cp) return "Control Point";
    if (handle == h_status) return "Machine Status";
    if (handle == h_svc_changed) return "Service Changed";
    return "?";
}

/* ---- encoding ----------------------------------------------------------- */

static int put16(uint8_t *b, int i, int v) { b[i] = v & 0xFF; b[i + 1] = (v >> 8) & 0xFF; return i + 2; }
static int put24(uint8_t *b, int i, int v) { b[i] = v & 0xFF; b[i + 1] = (v >> 8) & 0xFF; b[i + 2] = (v >> 16) & 0xFF; return i + 3; }
static int put32(uint8_t *b, int i, uint32_t v) { i = put16(b, i, v & 0xFFFF); return put16(b, i, v >> 16); }

/* Speed, total distance, inclination + ramp angle, elapsed time. */
static int treadmill_data(uint8_t *b) {
    int i = put16(b, 0, (1 << 2) | (1 << 3) | (1 << 10));
    i = put16(b, i, kph_x100);
    i = put24(b, i, (int)distance_m);
    i = put16(b, i, grade_x10);
    i = put16(b, i, 0x7FFF); /* ramp angle: not available */
    return put16(b, i, elapsed_s > 0xFFFF ? 0xFFFF : (int)elapsed_s);
}

/* ---- sending ------------------------------------------------------------ */

static void notify(uint16_t handle, bool subscribed, const uint8_t *b, int n, bool indicate) {
    if (conn == BLE_HS_CONN_HANDLE_NONE || !subscribed) return;
    struct os_mbuf *om = ble_hs_mbuf_from_flat(b, n);
    if (!om) return;
    int rc = indicate ? ble_gatts_indicate_custom(conn, handle, om)
                      : ble_gatts_notify_custom(conn, handle, om);
    if (rc) logf_("  ! sending to %s failed (%d)", chr_name(handle), rc);
}

static void send_status(const uint8_t *b, int n, const char *what) {
    logf_("  -> Machine Status: %s  [%s]%s", what, hex(b, n), sub_status ? "" : " (not subscribed, not sent)");
    notify(h_status, sub_status, b, n, false);
}

static void set_session(bool on, const char *why) {
    if (app_session == on) return;
    app_session = on;
    logf_("  training status now %s (%s)", on ? "Manual Mode" : "Idle", why);
    uint8_t b[2] = {0x00, on ? TS_MANUAL : TS_IDLE};
    notify(h_training, sub_training, b, 2, false);
}

static void send_data(void) {
    uint8_t b[16];
    int n = treadmill_data(b);
    notify(h_data, sub_data, b, n, false);
}

/* ---- the Control Point -------------------------------------------------- */

static void control_point(const uint8_t *b, int n) {
    uint8_t op = n > 0 ? b[0] : 0xFF;
    uint8_t result = CP_SUCCESS;
    const char *warn = (op != 0x00 && !controlled) ? "  (without Request Control first)" : "";
    xSemaphoreTake(lock, portMAX_DELAY);
    switch (op) {
    case 0x00:
        controlled = true;
        logf_("<- Request Control");
        break;
    case 0x01:
        logf_("<- Reset%s", warn);
        controlled = false;
        running = false;
        kph_x100 = 0;
        grade_x10 = 0;
        break;
    case 0x02: {
        if (n < 3) { result = CP_INVALID_PARAM; logf_("<- Set Target Speed, too short"); break; }
        int v = b[1] | (b[2] << 8);
        logf_("<- Set Target Speed %.2f km/h = %.2f mph%s", v / 100.0, mph(v), warn);
        if (v < MIN_KPH_X100 && v != 0) logf_("   below the X22i's minimum");
        if (v > MAX_KPH_X100) { v = MAX_KPH_X100; logf_("   above the X22i's maximum, clamped"); }
        if (running) kph_x100 = v;
        last_kph_x100 = v;
        uint8_t s[3] = {0x05, v & 0xFF, v >> 8};
        xSemaphoreGive(lock);
        send_status(s, 3, "target speed changed");
        goto respond;
    }
    case 0x03: {
        if (n < 3) { result = CP_INVALID_PARAM; logf_("<- Set Target Inclination, too short"); break; }
        int v = (int16_t)(b[1] | (b[2] << 8));
        logf_("<- Set Target Inclination %.1f%%%s", v / 10.0, warn);
        if (v < MIN_GRADE_X10) { v = MIN_GRADE_X10; logf_("   below the X22i's minimum, clamped"); }
        if (v > MAX_GRADE_X10) { v = MAX_GRADE_X10; logf_("   above the X22i's maximum, clamped"); }
        grade_x10 = v;
        uint8_t s[3] = {0x06, v & 0xFF, (v >> 8) & 0xFF};
        xSemaphoreGive(lock);
        send_status(s, 3, "target incline changed");
        goto respond;
    }
    case 0x07:
        logf_("<- Start or Resume%s", warn);
        running = true;
        kph_x100 = last_kph_x100 ? last_kph_x100 : START_KPH_X100;
        last_kph_x100 = kph_x100;
        logf_("   belt now %.2f mph", mph(kph_x100));
        xSemaphoreGive(lock);
        set_session(true, "the app started");
        goto respond;
    case 0x08: {
        uint8_t p = n > 1 ? b[1] : 0;
        logf_("<- %s%s", p == 1 ? "Stop" : p == 2 ? "Pause" : "Stop/Pause (no parameter)", warn);
        running = false;
        kph_x100 = 0;
        if (p == 1) { elapsed_s = 0; distance_m = 0; }
        xSemaphoreGive(lock);
        if (p != 2) set_session(false, "the app stopped");
        goto respond;
    }
    default:
        result = CP_NOT_SUPPORTED;
        logf_("<- unsupported op 0x%02X  [%s]", op, hex(b, n));
        break;
    }
    xSemaphoreGive(lock);
respond:;
    uint8_t r[3] = {0x80, op, result};
    logf_("  -> Control Point response [%s]%s", hex(r, 3),
          sub_cp ? "" : " (indications not enabled, not sent)");
    notify(h_cp, sub_cp, r, 3, true);
}

/* ---- GATT --------------------------------------------------------------- */

static int chr_access(uint16_t c, uint16_t attr, struct ble_gatt_access_ctxt *ctxt, void *arg) {
    uint16_t uuid = ble_uuid_u16(ctxt->chr->uuid);
    uint8_t b[32];
    int n = 0;
    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        switch (uuid) {
        case UUID_FEATURE:
            /* Features: total distance, inclination, elapsed time.
             * Target settings: speed, inclination. */
            n = put32(b, 0, (1 << 2) | (1 << 3) | (1 << 12));
            n = put32(b, n, (1 << 0) | (1 << 1));
            break;
        case UUID_SPEED_RANGE:
            n = put16(b, 0, MIN_KPH_X100);
            n = put16(b, n, MAX_KPH_X100);
            n = put16(b, n, KPH_STEP_X100);
            break;
        case UUID_INCLINE_RANGE:
            n = put16(b, 0, MIN_GRADE_X10);
            n = put16(b, n, MAX_GRADE_X10);
            n = put16(b, n, GRADE_STEP_X10);
            break;
        case UUID_TRAINING_STATUS:
            b[0] = 0x00;
            b[1] = app_session ? TS_MANUAL : TS_IDLE;
            n = 2;
            break;
        case UUID_TREADMILL_DATA:
            n = treadmill_data(b);
            break;
        default:
            return BLE_ATT_ERR_UNLIKELY;
        }
        logf_("<- read 0x%04X -> [%s]", uuid, hex(b, n));
        return os_mbuf_append(ctxt->om, b, n) ? BLE_ATT_ERR_INSUFFICIENT_RES : 0;
    }
    if (ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR && uuid == UUID_CONTROL_POINT) {
        uint16_t len = 0;
        if (ble_hs_mbuf_to_flat(ctxt->om, b, sizeof b, &len)) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
        logf_("<- write Control Point [%s]", hex(b, len));
        control_point(b, len);
        return 0;
    }
    return BLE_ATT_ERR_UNLIKELY;
}

static const struct ble_gatt_svc_def services[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = BLE_UUID16_DECLARE(UUID_FTMS),
        .characteristics = (struct ble_gatt_chr_def[]){
            {.uuid = BLE_UUID16_DECLARE(UUID_FEATURE), .access_cb = chr_access, .flags = BLE_GATT_CHR_F_READ},
            {.uuid = BLE_UUID16_DECLARE(UUID_TREADMILL_DATA), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_NOTIFY, .val_handle = &h_data},
            {.uuid = BLE_UUID16_DECLARE(UUID_TRAINING_STATUS), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY, .val_handle = &h_training},
            {.uuid = BLE_UUID16_DECLARE(UUID_SPEED_RANGE), .access_cb = chr_access, .flags = BLE_GATT_CHR_F_READ},
            {.uuid = BLE_UUID16_DECLARE(UUID_INCLINE_RANGE), .access_cb = chr_access, .flags = BLE_GATT_CHR_F_READ},
            {.uuid = BLE_UUID16_DECLARE(UUID_CONTROL_POINT), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_INDICATE, .val_handle = &h_cp},
            {.uuid = BLE_UUID16_DECLARE(UUID_MACHINE_STATUS), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_NOTIFY, .val_handle = &h_status},
            {0},
        },
    },
    {0},
};

/* ---- GAP ---------------------------------------------------------------- */

static void advertise(void);

static int gap_event(struct ble_gap_event *e, void *arg) {
    switch (e->type) {
    case BLE_GAP_EVENT_CONNECT:
        if (e->connect.status == 0) {
            conn = e->connect.conn_handle;
            struct ble_gap_conn_desc d;
            if (ble_gap_conn_find(conn, &d) == 0) {
                const uint8_t *a = d.peer_id_addr.val;
                logf_("connected: %02X:%02X:%02X:%02X:%02X:%02X, interval %.2f ms",
                      a[5], a[4], a[3], a[2], a[1], a[0], d.conn_itvl * 1.25);
            }
        } else {
            logf_("connection failed (%d), advertising again", e->connect.status);
            advertise();
        }
        break;
    case BLE_GAP_EVENT_DISCONNECT:
        logf_("disconnected (reason 0x%03X), advertising again", e->disconnect.reason);
        conn = BLE_HS_CONN_HANDLE_NONE;
        sub_data = sub_training = sub_cp = sub_status = false;
        controlled = false;
        if (app_session) {
            app_session = false;
            logf_("  training status now Idle (link dropped); belt stays %s at %.2f mph",
                  running ? "running" : "stopped", mph(kph_x100));
        }
        advertise();
        break;
    case BLE_GAP_EVENT_SUBSCRIBE: {
        uint16_t h = e->subscribe.attr_handle;
        bool on = e->subscribe.cur_notify || e->subscribe.cur_indicate;
        if (h == h_data) sub_data = on;
        else if (h == h_training) sub_training = on;
        else if (h == h_cp) sub_cp = on;
        else if (h == h_status) sub_status = on;
        logf_("<- %s %s %s", on ? "subscribed to" : "unsubscribed from", chr_name(h),
              e->subscribe.cur_indicate ? "(indications)" : on ? "(notifications)" : "");
        break;
    }
    case BLE_GAP_EVENT_MTU:
        logf_("MTU now %d", e->mtu.value);
        break;
    case BLE_GAP_EVENT_ADV_COMPLETE:
        advertise();
        break;
    default:
        break;
    }
    return 0;
}

static void advertise(void) {
    struct ble_hs_adv_fields f = {0};
    f.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    static ble_uuid16_t uuids[] = {BLE_UUID16_INIT(UUID_FTMS)};
    f.uuids16 = uuids;
    f.num_uuids16 = 1;
    f.uuids16_is_complete = 1;
    /* FTMS service data: the machine is available, and it is a treadmill. */
    static const uint8_t svc_data[] = {UUID_FTMS & 0xFF, UUID_FTMS >> 8, 0x01, 0x01, 0x00};
    f.svc_data_uuid16 = svc_data;
    f.svc_data_uuid16_len = sizeof svc_data;
    f.name = (const uint8_t *)DEVICE_NAME;
    f.name_len = strlen(DEVICE_NAME);
    f.name_is_complete = 1;
    int rc = ble_gap_adv_set_fields(&f);
    if (rc) { logf_("! setting advertisement failed (%d)", rc); return; }
    struct ble_gap_adv_params p = {0};
    p.conn_mode = BLE_GAP_CONN_MODE_UND;
    p.disc_mode = BLE_GAP_DISC_MODE_GEN;
    rc = ble_gap_adv_start(own_addr_type, NULL, BLE_HS_FOREVER, &p, gap_event, NULL);
    if (rc && rc != BLE_HS_EALREADY) logf_("! advertising failed (%d)", rc);
}

static void on_sync(void) {
    ble_hs_util_ensure_addr(0);
    ble_hs_id_infer_auto(0, &own_addr_type);
    ble_gatts_find_chr(BLE_UUID16_DECLARE(0x1801), BLE_UUID16_DECLARE(0x2A05), NULL, &h_svc_changed);
    uint8_t a[6] = {0};
    ble_hs_id_copy_addr(own_addr_type, a, NULL);
    logf_("advertising as \"%s\" (%02X:%02X:%02X:%02X:%02X:%02X)", DEVICE_NAME,
          a[5], a[4], a[3], a[2], a[1], a[0]);
    advertise();
}

static void on_reset(int reason) { logf_("! BLE host reset (%d)", reason); }

static void host_task(void *arg) {
    nimble_port_run();
    nimble_port_freertos_deinit();
}

/* ---- the simulated belt, once a second ---------------------------------- */

static void tick_task(void *arg) {
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        xSemaphoreTake(lock, portMAX_DELAY);
        if (running) {
            elapsed_s++;
            distance_m += kph_x100 / 100.0 / 3.6;
        }
        xSemaphoreGive(lock);
        send_data();
    }
}

/* ---- the console: the person on the belt -------------------------------- */

static void show_state(void) {
    logf_("state: %s, %.2f mph, %.1f%%, %.0f m, %lus, app session %s, app %s control; subscribed:%s%s%s%s",
          running ? "running" : "stopped", mph(kph_x100), grade_x10 / 10.0, distance_m,
          (unsigned long)elapsed_s, app_session ? "on" : "off", controlled ? "has" : "does not have",
          sub_data ? " data" : "", sub_training ? " training" : "",
          sub_cp ? " control-point" : "", sub_status ? " status" : "");
}

static void console_task(void *arg) {
    char line[64];
    for (;;) {
        if (!fgets(line, sizeof line, stdin)) { vTaskDelay(pdMS_TO_TICKS(50)); continue; }
        line[strcspn(line, "\r\n")] = 0;
        if (!line[0]) continue;
        /* Commands are one letter and maybe a number. Anything longer is
         * stray text (the monitor's own messages arrive here on reconnect). */
        if (strlen(line) > 12 || (line[1] && line[1] != ' ')) continue;
        char c = line[0];
        double v = atof(line + 1);
        xSemaphoreTake(lock, portMAX_DELAY);
        switch (c) {
        case 's': {
            int k = (int)(v * 1.609344 * 100 + 0.5);
            kph_x100 = last_kph_x100 = k;
            xSemaphoreGive(lock);
            logf_("console: speed set to %.1f mph by hand", v);
            uint8_t s[3] = {0x05, k & 0xFF, k >> 8};
            send_status(s, 3, "target speed changed (by hand)");
            continue;
        }
        case 'i': {
            int g = (int)(v * 10 + (v < 0 ? -0.5 : 0.5));
            grade_x10 = g;
            xSemaphoreGive(lock);
            logf_("console: incline set to %.1f%% by hand", v);
            uint8_t s[3] = {0x06, g & 0xFF, (g >> 8) & 0xFF};
            send_status(s, 3, "target incline changed (by hand)");
            continue;
        }
        case 'p':
        case 'x': {
            running = false;
            kph_x100 = 0;
            xSemaphoreGive(lock);
            logf_("console: %s pressed", c == 'p' ? "PAUSE" : "STOP");
            uint8_t s[2] = {0x02, c == 'p' ? 0x02 : 0x01};
            send_status(s, 2, c == 'p' ? "paused by the user" : "stopped by the user");
            continue;
        }
        case 'r': {
            running = true;
            kph_x100 = last_kph_x100 ? last_kph_x100 : START_KPH_X100;
            xSemaphoreGive(lock);
            logf_("console: START pressed, belt %.2f mph", mph(kph_x100));
            uint8_t s[1] = {0x04};
            send_status(s, 1, "started by the user");
            continue;
        }
        case 'k': {
            running = false;
            kph_x100 = 0;
            xSemaphoreGive(lock);
            logf_("console: safety key pulled");
            uint8_t s[1] = {0x03};
            send_status(s, 1, "stopped by the safety key");
            continue;
        }
        case 'd': {
            uint16_t c2 = conn;
            xSemaphoreGive(lock);
            if (c2 == BLE_HS_CONN_HANDLE_NONE) { logf_("nothing connected"); continue; }
            logf_("console: dropping the connection");
            int rc = ble_gap_terminate(c2, BLE_ERR_REM_USER_CONN_TERM);
            if (rc) logf_("! disconnect failed (%d)", rc);
            continue;
        }
        case 'l': {
            controlled = false;
            xSemaphoreGive(lock);
            uint8_t s[1] = {0xFF};
            send_status(s, 1, "control permission lost");
            continue;
        }
        default:
            xSemaphoreGive(lock);
            if (c != '?') logf_("unknown command '%s'", line);
            logf_("commands: s <mph>, i <pct>, p, x, r, k, l, d, ?");
            show_state();
            continue;
        }
    }
}

void app_main(void) {
    lock = xSemaphoreCreateMutex();

    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        nvs_flash_erase();
        nvs_flash_init();
    }

    usb_serial_jtag_driver_config_t ucfg = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    usb_serial_jtag_driver_install(&ucfg);
    usb_serial_jtag_vfs_use_driver();
    setvbuf(stdin, NULL, _IONBF, 0);

    if (nimble_port_init() != ESP_OK) { logf_("! BLE init failed"); return; }
    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.reset_cb = on_reset;
    ble_svc_gap_init();
    ble_svc_gatt_init();
    ble_gatts_count_cfg(services);
    ble_gatts_add_svcs(services);
    ble_svc_gap_device_name_set(DEVICE_NAME);

    logf_("FTMS sniffer. Type ? for commands.");
    nimble_port_freertos_init(host_task);
    xTaskCreate(tick_task, "tick", 4096, NULL, 5, NULL);
    xTaskCreate(console_task, "console", 4096, NULL, 4, NULL);
}
