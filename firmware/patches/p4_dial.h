#pragma once

#include <string.h>
#include <stdio.h>

// A timeout/transport error cannot tell us anything about the selected APN.
// Only a final modem rejection should trigger a different profile next time.
static inline bool p4_dial_reply(at_handle_t parser, const char *reply)
{
    esp_err_t *result = modem_at_get_handle_line_ctx(parser);
    const char *end;
    for (const char *s = reply; (end = strstr(s, "\r\n")) != NULL; s = end + 2) {
        size_t n = end - s;
        if ((n == 7 && !memcmp(s, "CONNECT", 7)) ||
            (n > 8 && !memcmp(s, "CONNECT ", 8))) {
            *result = ESP_OK;
            return true;
        }
        if ((n == 10 && !memcmp(s, "NO CARRIER", 10)) || (n == 5 && !memcmp(s, "ERROR", 5)) ||
            (n >= 11 && !memcmp(s, "+CME ERROR:", 11))) {
            *result = ESP_ERR_INVALID_RESPONSE;
            return true;
        }
    }
    return false;
}

static inline esp_err_t p4_dial(at_handle_t parser, unsigned cid)
{
    if (cid == 0 || cid > 255) return ESP_ERR_INVALID_ARG;
    char command[16];
    snprintf(command, sizeof(command), "ATD*99***%u#", cid);
    esp_err_t result = ESP_FAIL;
    esp_err_t err = modem_at_send_command(parser, command, CONFIG_MODEM_COMMAND_TIMEOUT_MODE_CHANGE,
                                          p4_dial_reply, &result);
    return err == ESP_OK ? result : err;
}
