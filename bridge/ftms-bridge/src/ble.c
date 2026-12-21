/*
 * The FTMS peripheral.
 *
 * Holds the GATT table and the app's link; STRIDE supplies the contents.
 * Reads are answered from the last value STRIDE sent, never by asking it.
 *
 * Advertises only while the link to STRIDE is up and STRIDE has supplied the
 * Feature value, so an app never connects to a bridge with nothing behind
 * it. An app already connected is never dropped because STRIDE went away:
 * Runna does not reconnect mid-workout (protocol/BRIDGE.md). Instead the app
 * is told the machine stopped, and Control Point writes fail until STRIDE is
 * back.
 */
#include <string.h>

#include "bridge.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

#define UUID_FTMS 0x1826
#define UUID_FEATURE 0x2ACC
#define UUID_TREADMILL_DATA 0x2ACD
#define UUID_TRAINING_STATUS 0x2AD3
#define UUID_SPEED_RANGE 0x2AD4
#define UUID_INCLINE_RANGE 0x2AD5
#define UUID_CONTROL_POINT 0x2AD9
#define UUID_MACHINE_STATUS 0x2ADA

#define CP_FAILED 0x04

/* One characteristic: its value as STRIDE last supplied it, and whether the
 * app has subscribed. */
typedef struct {
    uint16_t uuid;
    uint16_t handle;
    bool indicate; /* Control Point responses are indications */
    bool subscribed;
    bool have;
    uint8_t len;
    uint8_t val[32];
} chr_t;

static chr_t chrs[] = {
    {.uuid = UUID_FEATURE},
    {.uuid = UUID_TREADMILL_DATA},
    {.uuid = UUID_TRAINING_STATUS},
    {.uuid = UUID_SPEED_RANGE},
    {.uuid = UUID_INCLINE_RANGE},
    {.uuid = UUID_CONTROL_POINT, .indicate = true},
    {.uuid = UUID_MACHINE_STATUS},
};
#define NCHR (sizeof chrs / sizeof chrs[0])

static SemaphoreHandle_t lock;
static uint16_t conn = BLE_HS_CONN_HANDLE_NONE;
static char conn_addr[18];
static uint8_t own_addr_type;
static bool synced, advertising, link_up;
static uint16_t h_svc_changed;

static chr_t *by_uuid(uint16_t uuid) {
    for (int i = 0; i < NCHR; i++) if (chrs[i].uuid == uuid) return &chrs[i];
    return NULL;
}

static chr_t *by_handle(uint16_t handle) {
    for (int i = 0; i < NCHR; i++) if (chrs[i].handle == handle) return &chrs[i];
    return NULL;
}

/* Send to the app, if it is connected and has subscribed. */
static void push(chr_t *c, const uint8_t *b, int n) {
    if (conn == BLE_HS_CONN_HANDLE_NONE || !c->subscribed) return;
    struct os_mbuf *om = ble_hs_mbuf_from_flat(b, n);
    if (!om) return;
    int rc = c->indicate ? ble_gatts_indicate_custom(conn, c->handle, om)
                         : ble_gatts_notify_custom(conn, c->handle, om);
    if (rc) logf_("ble: sending 0x%04X failed (%d)", c->uuid, rc);
}

static void store(chr_t *c, const uint8_t *b, int n) {
    if (n > sizeof c->val) n = sizeof c->val;
    memcpy(c->val, b, n);
    c->len = n;
    c->have = true;
}

/* ---- advertising -------------------------------------------------------- */

static int gap_event(struct ble_gap_event *e, void *arg);

static void advertise(void) {
    if (!synced || advertising || conn != BLE_HS_CONN_HANDLE_NONE) return;
    if (!link_up || !by_uuid(UUID_FEATURE)->have) return;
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
    f.name = (const uint8_t *)BRIDGE_NAME;
    f.name_len = strlen(BRIDGE_NAME);
    f.name_is_complete = 1;
    int rc = ble_gap_adv_set_fields(&f);
    if (rc) { logf_("ble: setting the advertisement failed (%d)", rc); return; }
    struct ble_gap_adv_params p = {0};
    p.conn_mode = BLE_GAP_CONN_MODE_UND;
    p.disc_mode = BLE_GAP_DISC_MODE_GEN;
    rc = ble_gap_adv_start(own_addr_type, NULL, BLE_HS_FOREVER, &p, gap_event, NULL);
    if (rc && rc != BLE_HS_EALREADY) { logf_("ble: advertising failed (%d)", rc); return; }
    advertising = true;
    logf_("ble: advertising as \"%s\"", BRIDGE_NAME);
    link_send("BLE ADVERTISING");
}

static void stop_advertising(void) {
    if (!advertising) return;
    ble_gap_adv_stop();
    advertising = false;
    logf_("ble: stopped advertising (STRIDE not reachable)");
}

/* ---- GATT --------------------------------------------------------------- */

static int chr_access(uint16_t c, uint16_t attr, struct ble_gatt_access_ctxt *ctxt, void *arg) {
    chr_t *ch = by_uuid(ble_uuid_u16(ctxt->chr->uuid));
    if (!ch) return BLE_ATT_ERR_UNLIKELY;
    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        xSemaphoreTake(lock, portMAX_DELAY);
        int rc = ch->have ? os_mbuf_append(ctxt->om, ch->val, ch->len) : -1;
        xSemaphoreGive(lock);
        if (rc < 0) { logf_("ble: read 0x%04X before STRIDE supplied it", ch->uuid); return BLE_ATT_ERR_UNLIKELY; }
        return rc ? BLE_ATT_ERR_INSUFFICIENT_RES : 0;
    }
    if (ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR && ch->uuid == UUID_CONTROL_POINT) {
        uint8_t b[32];
        uint16_t len = 0;
        if (ble_hs_mbuf_to_flat(ctxt->om, b, sizeof b, &len) || len == 0)
            return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
        char hex[2 * sizeof b + 1];
        hex_encode(b, len, hex);
        if (link_send("CP %s", hex)) {
            logf_("ble: app wrote Control Point %s -> STRIDE", hex);
        } else {
            /* Nobody to decide: fail it at once. */
            logf_("ble: app wrote Control Point %s, STRIDE not reachable, failed", hex);
            uint8_t r[3] = {0x80, b[0], CP_FAILED};
            push(ch, r, 3);
        }
        return 0;
    }
    return BLE_ATT_ERR_UNLIKELY;
}

static uint16_t h_tmp[NCHR];

static const struct ble_gatt_svc_def services[] = {
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = BLE_UUID16_DECLARE(UUID_FTMS),
        .characteristics = (struct ble_gatt_chr_def[]){
            {.uuid = BLE_UUID16_DECLARE(UUID_FEATURE), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_READ, .val_handle = &h_tmp[0]},
            {.uuid = BLE_UUID16_DECLARE(UUID_TREADMILL_DATA), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_NOTIFY, .val_handle = &h_tmp[1]},
            {.uuid = BLE_UUID16_DECLARE(UUID_TRAINING_STATUS), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY, .val_handle = &h_tmp[2]},
            {.uuid = BLE_UUID16_DECLARE(UUID_SPEED_RANGE), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_READ, .val_handle = &h_tmp[3]},
            {.uuid = BLE_UUID16_DECLARE(UUID_INCLINE_RANGE), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_READ, .val_handle = &h_tmp[4]},
            {.uuid = BLE_UUID16_DECLARE(UUID_CONTROL_POINT), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_INDICATE, .val_handle = &h_tmp[5]},
            {.uuid = BLE_UUID16_DECLARE(UUID_MACHINE_STATUS), .access_cb = chr_access,
             .flags = BLE_GATT_CHR_F_NOTIFY, .val_handle = &h_tmp[6]},
            {0},
        },
    },
    {0},
};

/* ---- GAP ---------------------------------------------------------------- */

static int gap_event(struct ble_gap_event *e, void *arg) {
    switch (e->type) {
    case BLE_GAP_EVENT_CONNECT:
        advertising = false;
        if (e->connect.status != 0) {
            logf_("ble: connection failed (%d)", e->connect.status);
            advertise();
            break;
        }
        conn = e->connect.conn_handle;
        struct ble_gap_conn_desc d;
        if (ble_gap_conn_find(conn, &d) == 0) {
            const uint8_t *a = d.peer_id_addr.val;
            snprintf(conn_addr, sizeof conn_addr, "%02X:%02X:%02X:%02X:%02X:%02X",
                     a[5], a[4], a[3], a[2], a[1], a[0]);
        }
        logf_("ble: app connected from %s", conn_addr);
        link_send("BLE CONNECTED %s", conn_addr);
        break;
    case BLE_GAP_EVENT_DISCONNECT:
        logf_("ble: app disconnected (reason 0x%03X)", e->disconnect.reason);
        conn = BLE_HS_CONN_HANDLE_NONE;
        for (int i = 0; i < NCHR; i++) chrs[i].subscribed = false;
        link_send("BLE DISCONNECTED %03X", e->disconnect.reason);
        advertise();
        break;
    case BLE_GAP_EVENT_SUBSCRIBE: {
        bool on = e->subscribe.cur_notify || e->subscribe.cur_indicate;
        chr_t *c = by_handle(e->subscribe.attr_handle);
        if (c) {
            c->subscribed = on;
            logf_("ble: app %s 0x%04X", on ? "subscribed to" : "unsubscribed from", c->uuid);
            link_send("BLE SUBSCRIBED %04X %s", c->uuid, on ? "on" : "off");
        } else if (e->subscribe.attr_handle == h_svc_changed) {
            link_send("BLE SUBSCRIBED 2A05 %s", on ? "on" : "off");
        }
        break;
    }
    case BLE_GAP_EVENT_ADV_COMPLETE:
        advertising = false;
        advertise();
        break;
    default:
        break;
    }
    return 0;
}

static void on_sync(void) {
    ble_hs_util_ensure_addr(0);
    ble_hs_id_infer_auto(0, &own_addr_type);
    ble_gatts_find_chr(BLE_UUID16_DECLARE(0x1801), BLE_UUID16_DECLARE(0x2A05), NULL, &h_svc_changed);
    for (int i = 0; i < NCHR; i++) chrs[i].handle = h_tmp[i];
    synced = true;
    logf_("ble: ready");
    advertise();
}

static void on_reset(int reason) { logf_("ble: host reset (%d)", reason); }

static void host_task(void *arg) {
    nimble_port_run();
    nimble_port_freertos_deinit();
}

/* While STRIDE is unreachable, keep telling a connected app the belt is
 * stopped: Treadmill Data at speed 0, once a second. */
static void stopped_task(void *arg) {
    static const uint8_t still[4] = {0x00, 0x00, 0x00, 0x00}; /* flags 0, speed 0 */
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(1000));
        if (!link_up && conn != BLE_HS_CONN_HANDLE_NONE) push(by_uuid(UUID_TREADMILL_DATA), still, 4);
    }
}

/* ---- called from the link ---------------------------------------------- */

void ble_link_changed(bool up) {
    link_up = up;
    if (up) { advertise(); return; }
    stop_advertising();
    if (conn == BLE_HS_CONN_HANDLE_NONE) return;
    /* An app is connected and STRIDE is gone: tell the app the machine has
     * *paused*. Not stopped: Runna takes "stopped by the user" (02 01) as the
     * end of its workout, and a Wi-Fi blip must not end someone's run. Paused,
     * the workout survives, and resumes once STRIDE is back and the person
     * presses START. Training Status is left alone for the same reason. */
    logf_("ble: STRIDE lost with an app connected, reporting the belt paused");
    static const uint8_t paused[2] = {0x02, 0x02};
    push(by_uuid(UUID_MACHINE_STATUS), paused, 2);
}

void ble_set_value(uint16_t uuid, const uint8_t *b, int n, bool notify) {
    chr_t *c = by_uuid(uuid);
    if (!c) { logf_("ble: STRIDE sent a value for unknown 0x%04X", uuid); return; }
    if (c->uuid != UUID_CONTROL_POINT && c->uuid != UUID_MACHINE_STATUS) {
        xSemaphoreTake(lock, portMAX_DELAY);
        store(c, b, n);
        xSemaphoreGive(lock);
    }
    if (notify) push(c, b, n);
    if (uuid == UUID_FEATURE) advertise();
}

void ble_report_state(void) {
    if (conn == BLE_HS_CONN_HANDLE_NONE) return; /* advertise() reports ADVERTISING */
    link_send("BLE CONNECTED %s", conn_addr);
    for (int i = 0; i < NCHR; i++)
        if (chrs[i].subscribed) link_send("BLE SUBSCRIBED %04X on", chrs[i].uuid);
}

void ble_start(void) {
    lock = xSemaphoreCreateMutex();
    if (nimble_port_init() != ESP_OK) { logf_("ble: init failed"); return; }
    ble_hs_cfg.sync_cb = on_sync;
    ble_hs_cfg.reset_cb = on_reset;
    ble_svc_gap_init();
    ble_svc_gatt_init();
    ble_gatts_count_cfg(services);
    ble_gatts_add_svcs(services);
    ble_svc_gap_device_name_set(BRIDGE_NAME);
    nimble_port_freertos_init(host_task);
    xTaskCreate(stopped_task, "stopped", 3072, NULL, 4, NULL);
}
