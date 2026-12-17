#include "flash_log.h"
#include "flash_log_store.h"
#include "intercom.h"

#include <inttypes.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include "esp_app_desc.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_rom_crc.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"

typedef struct {
    const char *tag;
    const char *format;
    bool sample;
} log_rule_t;

// Exact tag and format pairs keep arbitrary AT responses, SDP and credentials off flash.
static const log_rule_t rules[] = {
    {"intercom", "USB 4G PPP failed (status %ld)", false},
    {"intercom", "USB 4G PPP connected: " IPSTR, false},
    {"intercom", "USB 4G PPP disconnected", false},
    {"intercom", "USB 4G PPP stopped by request", false},
    {"intercom", "Waiting for USB 4G modem on USB-A", false},
    {"intercom", "Camera %s, audio %s", false},
    {"audio", "Playing connection prompt %d", false},
    {"intercom", "Waiting for network time", true},
    {"intercom", "Added backup DNS in slot %d after time sync timeout", true},
    {"intercom", "System time synchronized", false},
    {"cellular", "No recent signaling; server TCP probe: %s", false},
    {"cellular", "PPP link unavailable on repeated checks; requesting redial", false},
    {"esp-modem-dte", "USB CDC device connected, VID: 0x%04x, PID: 0x%04x", false},
    {"esp-modem-dte", "Matched USB Modem: \"%s\", Modem Interface: %d, AT Interface: %d", false},
    {"esp-modem-dte", "No matched USB Modem found, ignore this connection", false},
    {"esp-modem-dte", "Optional AT port unavailable; dialing on the modem port", false},
    {"USBH_CDC", "Device %d suddenly disconnected", false},
    {"USBH_CDC", "IN Transfer failed, EP:%d, status %d", true},
    {"USBH_CDC", "Air780E IN restart failed, EP:%d, error %d", true},
    {"USBH_CDC", "Air780E IN submit failed, EP:%d, error %d", true},
    {"USBH_CDC", "Air780E IN polling resumed, EP:%d", true},
    {"USBH_CDC", "OUT Transfer failed, EP:%d, status %d", true},
    {"USBH_CDC", "Air780E OUT restart failed, error %d", true},
    {"USBH_CDC", "Air780E OUT submit failed, error %d", true},
    {"USBH_CDC", "Air780E OUT sending resumed, EP:%d", true},
    {"HUB", "Root port reset failed", true},
    {"USBH", "Dev %d EP 0 Error", true},
    {"USBH", "Dev %d EP 0 STALL", true},
    {"ENUM", "%s FAILED", true},
    {"p4_usb", "Cellular USB full speed selected by configuration", false},
    {"p4_usb", "Cellular USB enumeration failed, retry %u/%u", true},
    {"p4_usb", "Cellular USB enumeration retries exhausted", true},
    {"p4_usb", "Cellular USB limited to full speed after repeated link failures", false},
    {"p4_usb", "Air780E USB limited to full speed after AT recovery", false},
    {"p4_usb", "USB device %04x:%04x enumerated at %s", true},
    {"esp-modem-dte", "%s(%d): Failed to open MODEM port", false},
    {"esp-modem-dte", "%s(%d): Failed to open AT port", false},
    {"esp-modem-dte", "%s(%d): dial up failed", false},
    {"esp-modem-dte", "Failed to sync with modem DCE, trying to exit data mode", false},
    {"modem_board", "%s(%d): Modem sync failed!", false},
    {"modem_board", "%s(%d): SIM card not ready!", false},
    {"modem_board", "SIM status: %s", true},
    {"modem_board", "SIM carrier: %s", true},
    {"modem_board", "CID1 APN: %s", true},
    {"modem_board", "PPP profile CID=%u APN=%s", true},
    {"modem_board", "PPP dial rejected on CID=%u", true},
    {"modem_board", "%s(%d): Modem network registration not ready!", false},
    {"modem_board", "%s(%d): Modem signal quality not ready! rssi=%d, ber=%d", false},
    {"modem_board", "%s(%d): PDP context setup failed", false},
    {"modem_board", "%s(%d): Failed to start PPP driver", false},
    {"modem_board", "%s(%d): Failed to stop PPP", false},
    {"modem_board", "Unable to queue PPP stop: %s", false},
    {"modem_board", "AT+CEREG? failed: %s", false},
    {"modem_board", "DTE connected", false},
    {"modem_board", "DTE disconnected", false},
    {"modem_board", "Signal quality CSQ=%d,%d", true},
    {"modem_board", "Network registration CEREG=%d,%d", true},
    {"modem_board", "Packet registration CGREG stat=%d", true},
    {"modem_board", "PPP Dial up...", false},
    {"modem_board", "PPP IPv4 timeout after %u seconds; requesting redial", false},
    {"modem_board", "Modem setup failed; retrying in 15 seconds", false},
    {"modem_board", "Still waiting for PPP close confirmation", true},
    {"modem_board", "Previous PPP session closed", false},
    {"modem_board", "Air780E AT timed out after PPP; cycling USB host port", false},
    {"modem_board", "Air780E USB port recovery: off=%s on=%s", true},
    {"ec20", "CEREG=%d (%s), CSQ=%d (%s)", true},
    {"ec20", "GPRS registration CGREG=%d", true},
    {"ec20", "Packet attachment CGATT=%d", true},
    {"ec20", "nwscanmode=%d", true},
    {"ec20", "access=%s", true},
    {"ec20", "COPS mode=%d AcT=%d", true},
    {"ec20", "CFUN=%d", true},
    {"ec20", "CEER=%.*s", true},
    {"ec20", "Dial context CID1 type=%s APN=%s", true},
    {"rtc", "WebRTC signaling connected", false},
    {"rtc", "WebRTC signaling disconnected (event %d)", false},
    {"rtc", "WebSocket end: type=%d socket=%d tls=%d http=%d close=%d", true},
    {"rtc", "Peer state %d", false},
    {"rtc", "Start WebRTC failed: %d", false},
};
#define RULE_COUNT (sizeof(rules) / sizeof(rules[0]))
#define QUEUE_LENGTH 24

typedef struct {
    int64_t ms;
    size_t rule;
    char level;
    char body[148];
} log_event_t;

static StaticQueue_t queue_control;
static uint8_t queue_buffer[QUEUE_LENGTH * sizeof(log_event_t)];
static QueueHandle_t queue;
static _Atomic(vprintf_like_t) serial_sink = vprintf;
static atomic_bool capture;
static atomic_uint dropped;

static void capture_line(const char *format, va_list args)
{
    // Both project environments use IDF text log v1 with RTOS timestamps.
    static const char prefix[] = " (%" PRIu32 ") %s: ";
    if (!format[0] || !strchr("IWE", format[0]) || strncmp(format + 1, prefix, sizeof(prefix) - 1)) return;
    const char *body = format + sizeof(prefix);
    size_t length = strlen(body);
    if (length == 0 || body[length - 1] != '\n') return;
    --length;
    (void)va_arg(args, uint32_t);
    const char *tag = va_arg(args, const char *);
    if (!tag) return;
    for (size_t i = 0; i < RULE_COUNT; ++i) {
        const log_rule_t *rule = &rules[i];
        if (strcmp(tag, rule->tag) || strlen(rule->format) != length || memcmp(body, rule->format, length)) continue;
        log_event_t event = {.ms = esp_timer_get_time() / 1000, .rule = i, .level = format[0]};
        if (vsnprintf(event.body, sizeof(event.body), rule->format, args) >= 0 &&
            xQueueSend(queue, &event, 0) != pdPASS) {
            atomic_fetch_add(&dropped, 1);
        }
        return;
    }
}

static int capture_vprintf(const char *format, va_list args)
{
    if (atomic_load(&capture) && !xPortInIsrContext()) {
        va_list copy;
        va_copy(copy, args);
        capture_line(format, copy);
        va_end(copy);
    }
    return atomic_load(&serial_sink)(format, args);
}

static bool store_line(const char *line)
{
    static unsigned failures;
    esp_err_t err = flash_log_store_append(line, strlen(line));
    if (err != ESP_OK) {
        if (failures++ == 0) ESP_LOGW("flashlog", "Diagnostic flash write failed: %s", esp_err_to_name(err));
        return false;
    }
    if (failures) {
        ESP_LOGW("flashlog", "Diagnostic flash writes resumed after %u failed records", failures);
        failures = 0;
    }
    return true;
}

static void persist_event(const log_event_t *event)
{
    static struct { int64_t ms; uint32_t crc; } last[RULE_COUNT];
    uint32_t crc = esp_rom_crc32_le(0, (const uint8_t *)event->body, strlen(event->body));
    size_t i = event->rule;
    // Suppress only unchanged periodic readings. Keep every transition and error.
    if (rules[i].sample && last[i].ms && last[i].crc == crc && event->ms - last[i].ms < 300000) return;
    char record[FLASH_LOG_STORE_MAX_RECORD];
    snprintf(record, sizeof(record), "uptime_ms=%" PRId64 " %c %s: %s",
             event->ms, event->level, rules[i].tag, event->body);
    if (store_line(record)) {
        last[i].ms = event->ms;
        last[i].crc = crc;
    }
}

static void log_writer(void *arg)
{
    esp_err_t err = flash_log_store_init();
    if (err != ESP_OK) {
        atomic_store(&capture, false);
        ESP_LOGW("flashlog", "Persistent diagnostics unavailable: %s", esp_err_to_name(err));
        vTaskDelete(NULL);
        return;
    }
    char record[FLASH_LOG_STORE_MAX_RECORD];
    const esp_app_desc_t *app = esp_app_get_description();
    static const char *const reset_names[] = {
        [ESP_RST_UNKNOWN] = "unknown", [ESP_RST_POWERON] = "power_on", [ESP_RST_EXT] = "external",
        [ESP_RST_SW] = "software", [ESP_RST_PANIC] = "panic", [ESP_RST_INT_WDT] = "interrupt_watchdog",
        [ESP_RST_TASK_WDT] = "task_watchdog", [ESP_RST_WDT] = "watchdog", [ESP_RST_DEEPSLEEP] = "deep_sleep",
        [ESP_RST_BROWNOUT] = "brownout", [ESP_RST_SDIO] = "sdio", [ESP_RST_USB] = "usb",
        [ESP_RST_JTAG] = "jtag", [ESP_RST_EFUSE] = "efuse", [ESP_RST_PWR_GLITCH] = "power_glitch",
        [ESP_RST_CPU_LOCKUP] = "cpu_lockup",
    };
    unsigned reset = (unsigned)esp_reset_reason();
    const char *reason = reset < sizeof(reset_names) / sizeof(reset_names[0]) ? reset_names[reset] : "unknown";
    snprintf(record, sizeof(record), "uptime_ms=%" PRId64 " boot reset_reason=%s(%u) app_sha=%02x%02x%02x%02x",
             esp_timer_get_time() / 1000, reason, reset, app->app_elf_sha256[0],
             app->app_elf_sha256[1], app->app_elf_sha256[2], app->app_elf_sha256[3]);
    store_line(record);
    bool anchored = false;
    int64_t heartbeat_ms = esp_timer_get_time() / 1000;
    for (;;) {
        log_event_t event;
        if (xQueueReceive(queue, &event, pdMS_TO_TICKS(2000)) == pdPASS) persist_event(&event);
        int64_t ms = esp_timer_get_time() / 1000;
        time_t now = time(NULL);
        if (!anchored && now >= 1735689600) {
            snprintf(record, sizeof(record), "uptime_ms=%" PRId64 " time_anchor unix_s=%" PRId64, ms, (int64_t)now);
            anchored = store_line(record);
        }
        if (ms - heartbeat_ms >= 300000) {
            unsigned lost = atomic_exchange(&dropped, 0);
            snprintf(record, sizeof(record), "uptime_ms=%" PRId64 " heartbeat unix_s=%" PRId64
                     " signaling_recent=%u free_internal=%u queue_dropped=%u",
                     ms, now >= 1735689600 ? (int64_t)now : 0, (unsigned)rtc_signaling_recent(),
                     (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT), lost);
            if (!store_line(record)) atomic_fetch_add(&dropped, lost);
            heartbeat_ms = ms;
        }
    }
}

void flash_log_start(void)
{
    queue = xQueueCreateStatic(QUEUE_LENGTH, sizeof(log_event_t), queue_buffer, &queue_control);
    if (!queue) return;
    atomic_store(&serial_sink, esp_log_set_vprintf(capture_vprintf));
    atomic_store(&capture, true);
    if (xTaskCreate(log_writer, "flashlog", 4096, NULL, 2, NULL) != pdPASS) {
        atomic_store(&capture, false);
        ESP_LOGW("flashlog", "Could not start diagnostic flash writer");
    }
}
