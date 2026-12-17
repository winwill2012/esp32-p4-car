#pragma once

#include <stdbool.h>
#include <string.h>
#include <strings.h>

#ifdef ESP_PLATFORM
#include "esp_err.h"
#include "modem_at_parser.h"
#endif

typedef enum {
    P4_SIM_UNKNOWN, P4_SIM_READY, P4_SIM_MISSING, P4_SIM_PIN, P4_SIM_PUK,
    P4_SIM_FAILURE, P4_SIM_BUSY, P4_SIM_WRONG, P4_SIM_PIN2, P4_SIM_PUK2,
    P4_SIM_ERROR, P4_SIM_TIMEOUT
} p4_sim_state_t;

typedef enum {
    P4_CARRIER_UNKNOWN, P4_CARRIER_CMCC, P4_CARRIER_CUCC, P4_CARRIER_CTCC
} p4_carrier_t;

static inline const char *p4_sim_state_name(p4_sim_state_t state)
{
    static const char *const labels[] = {
        "unknown", "ready", "missing", "PIN", "PUK", "failure", "busy", "wrong",
        "PIN2", "PUK2", "error", "timeout"
    };
    return (unsigned)state < sizeof(labels) / sizeof(labels[0]) ? labels[state] : "unknown";
}

static inline const char *p4_carrier_name(p4_carrier_t carrier)
{
    static const char *const labels[] = {"unknown", "CMCC", "CUCC", "CTCC"};
    return (unsigned)carrier < sizeof(labels) / sizeof(labels[0]) ? labels[carrier] : "unknown";
}

// Use only the home PLMN, never a visited network from COPS. A reseller may
// share its host's PLMN, so this alone cannot authorize replacing a private APN.
static inline p4_carrier_t p4_imsi_carrier(const char *digits, size_t len)
{
    if (len != 15 || memcmp(digits, "460", 3) != 0) return P4_CARRIER_UNKNOWN;
    for (size_t i = 3; i < len; ++i) {
        if (digits[i] < '0' || digits[i] > '9') return P4_CARRIER_UNKNOWN;
    }
    switch ((digits[3] - '0') * 10 + (digits[4] - '0')) {
    case 0: case 2: case 4: case 7: case 8: case 13: return P4_CARRIER_CMCC;
    case 1: case 6: case 9: return P4_CARRIER_CUCC;
    case 3: case 5: case 11: return P4_CARRIER_CTCC;
    default: return P4_CARRIER_UNKNOWN;
    }
}

// Match the entire field. "NOT READY" must never pass the readiness gate.
static inline p4_sim_state_t p4_sim_field(const char *s, size_t len, bool error)
{
    static const struct { const char *name; p4_sim_state_t state; } states[] = {
        {"SIM REMOVED", P4_SIM_MISSING}, {"SIM not inserted", P4_SIM_MISSING},
        {"SIM PIN", P4_SIM_PIN}, {"SIM PUK", P4_SIM_PUK},
        {"SIM PIN2", P4_SIM_PIN2}, {"SIM PUK2", P4_SIM_PUK2},
        {"SIM PIN required", P4_SIM_PIN}, {"SIM PUK required", P4_SIM_PUK},
        {"SIM PIN2 required", P4_SIM_PIN2}, {"SIM PUK2 required", P4_SIM_PUK2},
        {"SIM failure", P4_SIM_FAILURE}, {"SIM busy", P4_SIM_BUSY}, {"SIM wrong", P4_SIM_WRONG}
    };
    if (!error && len == 5 && strncasecmp(s, "READY", len) == 0) return P4_SIM_READY;
    if (error && len == 2 && s[0] == '1' && s[1] >= '0' && s[1] <= '8') {
        // 3GPP TS 27.007 +CME ERROR 10..18, including 16 (incorrect password).
        static const p4_sim_state_t codes[] = {
            P4_SIM_MISSING, P4_SIM_PIN, P4_SIM_PUK, P4_SIM_FAILURE, P4_SIM_BUSY,
            P4_SIM_WRONG, P4_SIM_ERROR, P4_SIM_PIN2, P4_SIM_PUK2
        };
        return codes[s[1] - '0'];
    }
    for (size_t i = 0; i < sizeof(states) / sizeof(states[0]); ++i) {
        if (len == strlen(states[i].name) && strncasecmp(s, states[i].name, len) == 0)
            return states[i].state;
    }
    return error ? P4_SIM_ERROR : P4_SIM_UNKNOWN;
}

typedef struct {
    p4_sim_state_t state;
    p4_carrier_t carrier;
    bool cimi;
} p4_sim_result_t;

// modem_at accumulates chunks until a callback returns true. Only commit a
// positive result at the final OK. Never copy an IMSI into the result or a log.
static inline bool p4_sim_reply(at_handle_t parser, const char *reply)
{
    p4_sim_result_t *result = modem_at_get_handle_line_ctx(parser);
    if (!result || !reply) return false;
    p4_sim_state_t state = P4_SIM_UNKNOWN;
    p4_carrier_t carrier = P4_CARRIER_UNKNOWN;
    bool seen = false;
    const char *end;
    for (const char *s = reply; (end = strstr(s, "\r\n")) != NULL; s = end + 2) {
        s += strspn(s, " \t\r");
        const char *last = end;
        while (last > s && (last[-1] == ' ' || last[-1] == '\t')) --last;
        if (last <= s) continue;
        size_t len = last - s;
        if (len == 2 && memcmp(s, "OK", 2) == 0) {
            result->state = state;
            result->carrier = carrier;
            return true;
        }
        if (len == 5 && memcmp(s, "ERROR", 5) == 0) {
            result->state = P4_SIM_ERROR;
            return true;
        }
        if (len >= 11 && memcmp(s, "+CME ERROR:", 11) == 0) {
            s += 11;
            s += strspn(s, " \t");
            result->state = p4_sim_field(s, last > s ? last - s : 0, true);
            return true;
        }
        if (result->cimi) {
            if (len >= 6 && memcmp(s, "+CIMI:", 6) == 0) {
                s += 6;
                s += strspn(s, " \t");
            } else if (*s < '0' || *s > '9') {
                continue;
            }
            carrier = seen ? P4_CARRIER_UNKNOWN : p4_imsi_carrier(s, last > s ? last - s : 0);
            seen = true;
        } else if (len >= 6 && memcmp(s, "+CPIN:", 6) == 0) {
            s += 6;
            s += strspn(s, " \t");
            state = p4_sim_field(s, last > s ? last - s : 0, false);
        }
    }
    return false;
}

static inline p4_sim_state_t p4_sim_probe(at_handle_t parser)
{
    p4_sim_result_t result = {0};
    esp_err_t err = modem_at_send_command(parser, "AT+CPIN?", 2000, p4_sim_reply, &result);
    if (err == ESP_ERR_TIMEOUT) return P4_SIM_TIMEOUT;
    return err == ESP_OK ? result.state : P4_SIM_ERROR;
}

static inline p4_carrier_t p4_sim_carrier(at_handle_t parser)
{
    p4_sim_result_t result = {.cimi = true};
    esp_err_t err = modem_at_send_command(parser, "AT+CIMI", 2000, p4_sim_reply, &result);
    return err == ESP_OK ? result.carrier : P4_CARRIER_UNKNOWN;
}
