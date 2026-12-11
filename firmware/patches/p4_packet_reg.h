#pragma once

#include <stdio.h>
#include <string.h>
#include "modem_at_parser.h"

static inline bool p4_gprs_reply(at_handle_t parser, const char *reply)
{
    if (strstr(reply, "ERROR")) return true;
    if (!strstr(reply, "\r\nOK\r\n")) return false;
    int *status = modem_at_get_handle_line_ctx(parser);
    for (const char *field = reply; (field = strstr(field, "+CGREG:")); ++field) {
        if (sscanf(field, "+CGREG: %*d,%d", status) == 1) break;
    }
    return true;
}

// 2G/3G packet registration is independent of LTE EPS registration.
static inline int p4_gprs_registration(at_handle_t parser)
{
    int status = -1;
    esp_err_t err = modem_at_send_command(parser, "AT+CGREG?", 1200, p4_gprs_reply, &status);
    return err == ESP_OK ? status : -1;
}
