#pragma once

#include <stdio.h>
#include "p4_sim_probe.h"
#ifdef ESP_PLATFORM
#include "at_3gpp_ts_27_007.h"
#include "esp_log.h"
#endif

// CID 1 is always the original, module-managed profile. Use only one secondary
// CID so repeated resets cannot fill the modem's persistent profile table.
enum { P4_DEFAULT_CID = 1, P4_SPARE_CID = 4 };
typedef enum { APN_ABSENT, APN_EMPTY, APN_CMNET, APN_3GNET, APN_CTNET, APN_CUSTOM } p4_apn_t;

static inline const char *p4_apn_name(p4_apn_t apn)
{
    static const char *const names[] = {"absent", "empty", "cmnet", "3gnet", "ctnet", "custom"};
    return names[apn];
}

static inline p4_apn_t p4_public_apn(p4_carrier_t carrier)
{
    switch (carrier) {
    case P4_CARRIER_CMCC: return APN_CMNET;
    case P4_CARRIER_CUCC: return APN_3GNET;
    case P4_CARRIER_CTCC: return APN_CTNET;
    default: return APN_ABSENT;
    }
}

typedef struct {
    p4_apn_t primary, spare;
    bool primary_ip, spare_ip, valid;
} p4_profiles_t;

// The modem_at parser accumulates all fragments. Do not finish on an
// unexpected line alone: its final OK could be consumed by the next query.
static inline bool p4_list_finished(const char *reply)
{
    return strstr(reply, "\r\nOK\r\n") || !strncmp(reply, "OK\r\n", 4) ||
           strstr(reply, "ERROR\r\n") || strstr(reply, "+CME ERROR:");
}

// Parse the complete listing in place. A truncated/private/malformed profile
// must never be taken as a free slot. Never copy a private APN or address to logs.
static inline bool p4_profiles_reply(at_handle_t parser, const char *reply)
{
    p4_profiles_t *out = modem_at_get_handle_line_ctx(parser);
    if (!p4_list_finished(reply)) return false;
    p4_profiles_t profiles = {0};
    unsigned seen = 0;
    const char *end;
    for (const char *s = reply; (end = strstr(s, "\r\n")) != NULL; s = end + 2) {
        if (s == end) continue;
        if (end - s == 2 && !memcmp(s, "OK", 2)) {
            profiles.valid = profiles.primary != APN_ABSENT;
            *out = profiles;
            return true;
        }
        if (strncmp(s, "+CGDCONT:", 9) || strpbrk(s + 9, "0123456789") != s + 9 + strspn(s + 9, " \t")) return true;
        unsigned cid;
        char type[12] = {0};
        int start = 0;
        if (sscanf(s, "+CGDCONT: %2u , \"%11[A-Za-z0-9]\" , \"%n", &cid, type, &start) != 2 ||
            !start || !cid || cid > 31 || s + start >= end || (seen & (1U << cid))) return true;
        seen |= 1U << cid;
        const char *apn = s + start;
        const char *quote = memchr(apn, '"', end - apn);
        if (!quote || (quote + 1 != end && quote[1] != ',')) return true;
        if (cid != P4_DEFAULT_CID && cid != P4_SPARE_CID) continue;
        p4_apn_t *field = cid == P4_DEFAULT_CID ? &profiles.primary : &profiles.spare;
        *field = quote == apn ? APN_EMPTY : APN_CUSTOM;
        for (int i = APN_CMNET; i <= APN_CTNET; ++i) {
            const char *name = p4_apn_name(i);
            if ((size_t)(quote - apn) == strlen(name) && !strncasecmp(apn, name, strlen(name))) *field = i;
        }
        if (cid == P4_SPARE_CID) profiles.spare_ip = !strcasecmp(type, "IP");
        else profiles.primary_ip = !strcasecmp(type, "IP");
    }
    return false;
}

static inline p4_profiles_t p4_profiles(at_handle_t parser)
{
    p4_profiles_t profiles = {0};
    if (modem_at_send_command(parser, "AT+CGDCONT?", 2000, p4_profiles_reply, &profiles) != ESP_OK)
        profiles.valid = false;
    return profiles;
}

static inline bool p4_activity_reply(at_handle_t parser, const char *reply)
{
    bool *idle = modem_at_get_handle_line_ctx(parser);
    if (!p4_list_finished(reply)) return false;
    unsigned seen = 0;
    const char *end;
    for (const char *s = reply; (end = strstr(s, "\r\n")) != NULL; s = end + 2) {
        if (s == end) continue;
        if (end - s == 2 && !memcmp(s, "OK", 2)) {
            *idle = (seen & (1U << P4_DEFAULT_CID)) != 0;
            return true;
        }
        unsigned cid, active;
        int n = 0;
        if (strncmp(s, "+CGACT:", 7) || strpbrk(s + 7, "0123456789") != s + 7 + strspn(s + 7, " \t") ||
            sscanf(s, "+CGACT: %2u , %1u%n", &cid, &active, &n) != 2 || s + n != end ||
            !cid || cid > 31 || (seen & (1U << cid)) || active > 1 || (cid == P4_SPARE_CID && active)) return true;
        seen |= 1U << cid;
    }
    return false;
}

static inline bool p4_spare_idle(at_handle_t parser)
{
    bool idle = false;
    return modem_at_send_command(parser, "AT+CGACT?", 2000, p4_activity_reply, &idle) == ESP_OK && idle;
}

// Owned by the modem daemon. No subscriber identifier is retained or persisted.
typedef struct {
    p4_carrier_t carrier;
    bool pending, can_retry, using_spare, created, write_attempted;
} p4_apn_session_t;

static inline void p4_dial_failed(p4_apn_session_t *session)
{
    session->pending = session->can_retry && !session->using_spare;
}

static inline unsigned p4_select_cid(at_handle_t parser, p4_apn_session_t *session,
                                     p4_carrier_t carrier, bool home, bool (*changed)(void))
{
    if (carrier != session->carrier) *session = (p4_apn_session_t){.carrier = carrier};
    const p4_apn_t target = p4_public_apn(carrier);
    const bool fallback = session->pending && home && target != APN_ABSENT;
    session->pending = session->using_spare = false;
    session->can_retry = home && target != APN_ABSENT;
    if (changed()) return P4_DEFAULT_CID;
    p4_profiles_t profiles = p4_profiles(parser);
    ESP_LOGI("modem_board", "CID1 APN: %s", profiles.valid ? p4_apn_name(profiles.primary) : "unknown");
    if (!profiles.valid || changed()) return P4_DEFAULT_CID;
    // On returning to command mode remove only our own, unchanged, idle entry.
    if (session->created && profiles.spare == target && profiles.spare_ip &&
        p4_spare_idle(parser) && !changed()) {
        if (at_send_command_response_ok(parser, "AT+CGDCONT=4") == ESP_OK) session->created = false;
        return P4_DEFAULT_CID;
    }
    if (!fallback || profiles.primary == APN_CUSTOM ||
        (profiles.primary == target && profiles.primary_ip) || changed()) return P4_DEFAULT_CID;
    if (profiles.spare == APN_ABSENT && !session->write_attempted) {
        if (!p4_spare_idle(parser) || changed()) return P4_DEFAULT_CID;
        session->write_attempted = true;
        esp_modem_at_pdp_t pdp = {.cid = P4_SPARE_CID, .type = "IP", .apn = p4_apn_name(target)};
        if (at_cmd_set_pdp_context(parser, &pdp) != ESP_OK || changed()) return P4_DEFAULT_CID;
        session->created = true;
        profiles = p4_profiles(parser);
    }
    if (!profiles.valid || profiles.spare != target || !profiles.spare_ip || changed() ||
        !p4_spare_idle(parser) || changed()) return P4_DEFAULT_CID;
    session->using_spare = true;
    return P4_SPARE_CID;
}
