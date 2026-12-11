#include "esp_log.h"
#include "iot_usbh_modem.h"
#include "p4_packet_reg.h"
#include "p4_radio_diag.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

// Called on demand after PPP is up on an EC20 with a separate AT interface.
// Return 1 for registered, 0 for confirmed deregistration, -1 for inconclusive.
int ec20_packet_registration(void)
{
    at_handle_t at = usbh_modem_get_atparser();
    if (!at) return -1;

    esp_modem_at_cereg_t reg = {.stat = -1};
    esp_modem_at_csq_t signal = {.rssi = -1, .ber = -1};
    esp_err_t reg_err = at_cmd_get_network_reg_status(at, &reg);
    esp_err_t signal_err = at_cmd_get_signal_quality(at, &signal);
    int status = reg_err == ESP_OK ? reg.stat : -1;
    int rssi = signal_err == ESP_OK ? signal.rssi : -1;
    ESP_LOGI("ec20", "CEREG=%d (%s), CSQ=%d (%s)", status, esp_err_to_name(reg_err),
             rssi, esp_err_to_name(signal_err));

    static bool reported;
    static TickType_t last_report;
    TickType_t now = xTaskGetTickCount();
    if (!reported || (TickType_t)(now - last_report) >= pdMS_TO_TICKS(60000)) {
        p4_ec20_radio_diag(at);
        last_report = now;
        reported = true;
    }

    if (status == 1 || status == 5) return 1;
    int gprs = p4_gprs_registration(at);
    ESP_LOGI("ec20", "GPRS registration CGREG=%d", gprs);
    if (gprs == 1 || gprs == 5) return 1;
    if ((status == 0 || status == 2 || status == 3) &&
        (gprs == 0 || gprs == 2 || gprs == 3)) return 0;
    return -1;
}
