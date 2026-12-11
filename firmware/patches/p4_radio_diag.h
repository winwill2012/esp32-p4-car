#pragma once

#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <strings.h>
#include "esp_err.h"
#include "esp_log.h"
#include "modem_at_parser.h"

// Return a known label rather than logging modem text, which can contain cell information.
static inline const char *p4_ec20_access(const char *field)
{
    static const char *const names[] = {
        "No Service", "NONE", "GSM", "GPRS", "EDGE", "WCDMA", "HSDPA", "HSUPA",
        "HSPA", "HSPA+", "TDSCDMA", "FDD LTE", "TDD LTE", "CDMA1X", "CDMA1X AND HDR",
        "HDR", "EVDO"
    };
    field += strspn(field, " \t\"");
    size_t length = strcspn(field, "\",\r\n");
    for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); ++i) {
        if (strlen(names[i]) == length && strncmp(field, names[i], length) == 0) return names[i];
    }
    return "unknown";
}

static inline bool p4_ec20_radio_reply(at_handle_t parser, const char *reply)
{
    const char *prefix = modem_at_get_handle_line_ctx(parser);
    if (!prefix) return false;
    if (strstr(reply, "ERROR\r\n") || strstr(reply, "+CME ERROR:")) {
        ESP_LOGI("ec20", "%s query rejected", prefix);
        return true;
    }
    if (!strstr(reply, "\r\nOK\r\n") && strncmp(reply, "OK\r\n", 4) != 0) return false;
    const char *field = strstr(reply, prefix);
    if (!field) {
        ESP_LOGI("ec20", "%s no result", prefix);
        return true;
    }
    field += strlen(prefix);
    if (strcmp(prefix, "+CEER:") == 0) {
        field += strspn(field, " \t");
        size_t n = strcspn(field, "\r\n");
        if (n > 0 && n < 96 && strspn(field, "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789 ,_-()/.:") >= n) {
            ESP_LOGI("ec20", "CEER=%.*s", (int)n, field);
        }
    } else if (strcmp(prefix, "+CGATT:") == 0) {
        int attached = -1;
        sscanf(field, " %1d", &attached);
        ESP_LOGI("ec20", "Packet attachment CGATT=%d", attached);
    } else if (strcmp(prefix, "+CGDCONT:") == 0) {
        // Report the dialed context only; other contexts can contain private APNs.
        char type[12] = {0}, apn[64] = {0};
        if (sscanf(field, " 1,\"%11[A-Za-z0-9]\",\"%63[^\"]", type, apn) >= 1) {
            const char *label = !apn[0] ? "empty" : "custom";
            const char *public_apns[] = {"ctnet", "cmnet", "3gnet"};
            for (size_t i = 0; i < sizeof(public_apns) / sizeof(public_apns[0]); ++i) {
                if (strcasecmp(apn, public_apns[i]) == 0) label = public_apns[i];
            }
            ESP_LOGI("ec20", "Dial context CID1 type=%s APN=%s", type, label);
        }
    } else if (strcmp(prefix, "+QCFG:") == 0) {
        int mode = -1;
        if (sscanf(field, " \"nwscanmode\",%d", &mode) == 1) ESP_LOGI("ec20", "nwscanmode=%d", mode);
    } else if (strcmp(prefix, "+QNWINFO:") == 0) {
        ESP_LOGI("ec20", "access=%s", p4_ec20_access(field));
    } else if (strcmp(prefix, "+COPS:") == 0) {
        int mode = -1, access = -1;
        // Read selection mode and optional AcT. Skip the quoted operator field.
        sscanf(field, " %1d,%*1d,\"%*[^\"\r\n]\",%2d", &mode, &access);
        ESP_LOGI("ec20", "COPS mode=%d AcT=%d", mode, access);
    } else {
        int mode = -1;
        sscanf(field, " %2d", &mode);
        ESP_LOGI("ec20", "CFUN=%d", mode);
    }
    return true;
}

// Call from the modem daemon, after EC20 identification. No commands change the radio settings.
static inline void p4_ec20_radio_diag(at_handle_t parser)
{
    static const struct { const char *command; const char *prefix; } queries[] = {
        {"AT+CEER", "+CEER:"}, {"AT+CFUN?", "+CFUN:"}, {"AT+COPS?", "+COPS:"},
        {"AT+QNWINFO", "+QNWINFO:"}, {"AT+QCFG=\"nwscanmode\"", "+QCFG:"},
        {"AT+CGATT?", "+CGATT:"}, {"AT+CGDCONT?", "+CGDCONT:"}
    };
    if (!parser) return;
    for (size_t i = 0; i < sizeof(queries) / sizeof(queries[0]); ++i) {
        esp_err_t err = modem_at_send_command(parser, queries[i].command, 1200,
                                              p4_ec20_radio_reply, (void *)queries[i].prefix);
        if (err != ESP_OK) ESP_LOGI("ec20", "%s query failed (%s)", queries[i].prefix, esp_err_to_name(err));
    }
}
