// Host test: cc -std=c11 -Wall -Wextra -Werror apn_test.c -o apn_test && ./apn_test
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

typedef int esp_err_t;
enum { ESP_OK, ESP_ERR_TIMEOUT, ESP_FAIL };
typedef struct { size_t cid; const char *type, *apn; } esp_modem_at_pdp_t;

#define OK "\r\nOK\r\n"
#define PRIMARY(type, apn) "+CGDCONT: 1,\"" type "\",\"" apn "\",\"0.0.0.0\",0,0\r\n"
#define SPARE(type, apn) "+CGDCONT: 4,\"" type "\",\"" apn "\"\r\n"
#define EMPTY PRIMARY("IP", "")
#define CM SPARE("IP", "cmnet")
#define IDLE "+CGACT: 1,1\r\n+CGACT: 4,0\r\n" OK
#define ACTIVE "+CGACT: 1,1\r\n+CGACT: 4,1\r\n" OK

typedef struct {
    const char *profiles, *activity;
    const char *expected_apn, *readback, *after_write_activity;
    void *ctx;
    unsigned ops, disconnect_after, writes, deletes;
    esp_err_t write_error, delete_error;
} mock_t;
typedef mock_t *at_handle_t;

static bool disconnected;
static bool changed(void) { return disconnected; }

static void finish_op(mock_t *at)
{
    assert(!disconnected);
    if (++at->ops == at->disconnect_after) disconnected = true;
}

static void *modem_at_get_handle_line_ctx(at_handle_t at) { return at->ctx; }

static esp_err_t modem_at_send_command(at_handle_t at, const char *command, uint32_t timeout,
                                       bool (*callback)(at_handle_t, const char *), void *ctx)
{
    assert(timeout > 0);
    bool profiles = strcmp(command, "AT+CGDCONT?") == 0;
    assert(profiles || strcmp(command, "AT+CGACT?") == 0);
    const char *reply = profiles ? at->profiles : at->activity;
    finish_op(at);
    if (!reply) return ESP_ERR_TIMEOUT;
    at->ctx = ctx;
    // USB reads can end after any line. Even an invalid list must await its
    // terminal result, so a trailing OK cannot acknowledge the next command.
    char partial[512];
    assert(strlen(reply) < sizeof(partial));
    for (const char *s = reply; (s = strstr(s, "\r\n")) != NULL;) {
        s += 2;
        size_t len = (size_t)(s - reply);
        memcpy(partial, reply, len);
        partial[len] = '\0';
        if (callback(at, partial)) {
            assert(!*s);
            return ESP_OK;
        }
    }
    return ESP_ERR_TIMEOUT;
}

static esp_err_t at_cmd_set_pdp_context(at_handle_t at, const esp_modem_at_pdp_t *pdp)
{
    assert(at->expected_apn && !strcmp(pdp->apn, at->expected_apn));
    assert(pdp->cid == 4 && !strcmp(pdp->type, "IP"));
    finish_op(at);
    ++at->writes;
    if (at->write_error) return at->write_error;
    at->profiles = at->readback;
    if (at->after_write_activity) at->activity = at->after_write_activity;
    return ESP_OK;
}

static esp_err_t at_send_command_response_ok(at_handle_t at, const char *command)
{
    assert(!strcmp(command, "AT+CGDCONT=4"));
    finish_op(at);
    ++at->deletes;
    return at->delete_error;
}

#define ESP_LOGI(...) ((void)0)
#include "../../patches/p4_apn.h"

static mock_t modem(void)
{
    return (mock_t){.profiles = EMPTY OK, .activity = IDLE, .expected_apn = "cmnet",
                    .readback = EMPTY CM OK};
}

static p4_apn_session_t first_failure(p4_carrier_t carrier, bool home)
{
    mock_t at = modem();
    p4_apn_session_t s = {0};
    assert(p4_select_cid(&at, &s, carrier, home, changed) == 1);
    assert(!at.writes && !at.deletes);
    p4_dial_failed(&s);
    return s;
}

static void check_fallback(p4_carrier_t carrier, const char *apn, const char *readback)
{
    mock_t at = modem();
    at.expected_apn = apn;
    at.readback = readback;
    p4_apn_session_t s = first_failure(carrier, true);
    assert(p4_select_cid(&at, &s, carrier, true, changed) == 4);
    assert(at.writes == 1 && !at.deletes && s.created && s.using_spare);
    p4_dial_failed(&s);
    assert(!s.pending);
    assert(p4_select_cid(&at, &s, carrier, true, changed) == 1);
    assert(!s.created && at.deletes == 1);
    // The modem acknowledging the deletion must not start a flash write loop.
    at.profiles = EMPTY OK;
    p4_dial_failed(&s);
    assert(p4_select_cid(&at, &s, carrier, true, changed) == 1);
    assert(at.writes == 1 && at.deletes == 1);
}

static void check_preserved(const char *profiles, const char *activity)
{
    mock_t at = {.profiles = profiles, .activity = activity};
    p4_apn_session_t s = first_failure(P4_CARRIER_CMCC, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    assert(!at.writes && !at.deletes && !s.using_spare && !s.created);
}

static void check_profiles(void)
{
    const char *const keep[] = {
        NULL, "ERROR\r\n", EMPTY "+CME ERROR: 3\r\n", EMPTY, EMPTY "\r\nO",
        CM OK, EMPTY EMPTY OK, EMPTY CM CM OK, EMPTY "+CGDCONT: 4,\"IP\",\"corp\r\n" OK,
        EMPTY "+CGDCONT: 4,\"IP\",\"cmnet\"suffix\r\n" OK, EMPTY "+URC: 1\r\n" OK,
        PRIMARY("IP", "CMNET") OK, PRIMARY("IP", "cmnet.private") OK,
        PRIMARY("IPV4V6", "company") CM OK, EMPTY SPARE("IP", "custom") OK,
        EMPTY SPARE("IP", "") OK, EMPTY SPARE("IP", "3gnet") OK, EMPTY SPARE("IPV6", "cmnet") OK
    };
    for (size_t i = 0; i < sizeof(keep) / sizeof(keep[0]); ++i) check_preserved(keep[i], IDLE);
    const char *const busy[] = {
        NULL, "ERROR\r\n", ACTIVE, "+CGACT: 1,1\r\n", "+CGACT: 4,0\r\n" OK,
        "+CGACT: 1,1\r\n+CGACT: 4,2\r\n" OK, "+CGACT: 1,1\r\n+CGACT: 4,0x\r\n" OK,
        "+CGACT: 1,1\r\n+CGACT: 4,0\r\n+CGACT: 4,0\r\n" OK, "+CGACT: 1,1\r\n+CGACT: 0,0\r\n" OK
    };
    for (size_t i = 0; i < sizeof(busy) / sizeof(busy[0]); ++i) {
        check_preserved(EMPTY OK, busy[i]);
        check_preserved(EMPTY CM OK, busy[i]);
    }

    // A pre-existing match may be used, but is never ours to remove.
    mock_t at = {.profiles = PRIMARY("IPV4V6", "cmnet") "+CGDCONT: 2,\"IPV6\",\"ims\"\r\n"
                             SPARE("ip", "CmNet") OK, .activity = IDLE};
    p4_apn_session_t s = first_failure(P4_CARRIER_CMCC, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 4);
    assert(!s.created && s.using_spare);
    p4_dial_failed(&s);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    assert(!at.writes && !at.deletes);
}

static void check_registration(void)
{
    mock_t at = modem();
    p4_apn_session_t s = first_failure(P4_CARRIER_UNKNOWN, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_UNKNOWN, true, changed) == 1);
    s = first_failure(P4_CARRIER_CMCC, false);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    s = first_failure(P4_CARRIER_CMCC, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, false, changed) == 1);
    s = first_failure(P4_CARRIER_CMCC, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CUCC, true, changed) == 1);
    assert(!at.writes && !at.deletes);
}

static void check_io_errors(void)
{
    // Unplug at each query/write boundary, including post-write confirmation.
    for (unsigned i = 1; i <= 5; ++i) {
        mock_t at = modem();
        at.disconnect_after = i;
        p4_apn_session_t s = first_failure(P4_CARRIER_CMCC, true);
        assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
        assert(disconnected && !s.using_spare && !at.deletes);
        disconnected = false;
    }
    mock_t at = modem();
    at.write_error = ESP_FAIL;
    p4_apn_session_t s = first_failure(P4_CARRIER_CMCC, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    p4_dial_failed(&s);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    assert(!s.created && at.writes == 1 && !at.deletes);

    // Acknowledgement alone is insufficient. Read back type, APN and activity.
    const char *const invalid[] = {NULL, EMPTY OK, EMPTY SPARE("IP", "company") OK,
                                   EMPTY SPARE("IPV6", "cmnet") OK};
    for (size_t i = 0; i < sizeof(invalid) / sizeof(invalid[0]); ++i) {
        at = modem();
        at.readback = invalid[i];
        s = first_failure(P4_CARRIER_CMCC, true);
        assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
        assert(at.writes == 1 && !at.deletes && !s.using_spare);
    }
    at = modem();
    at.after_write_activity = ACTIVE;
    s = first_failure(P4_CARRIER_CMCC, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    assert(at.writes == 1 && !at.deletes);
}

static void check_cleanup(void)
{
    mock_t at = modem();
    at.profiles = PRIMARY("IP", "ctnet") OK;
    at.activity = "+CGACT: 1,1\r\n" OK;
    p4_apn_session_t s = first_failure(P4_CARRIER_CMCC, true);
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 4);
    at.activity = ACTIVE;
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    assert(!at.deletes);
    at.activity = IDLE;
    at.delete_error = ESP_FAIL;
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    assert(s.created && at.deletes == 1);
    at.profiles = EMPTY SPARE("IP", "company") OK;
    assert(p4_select_cid(&at, &s, P4_CARRIER_CMCC, true, changed) == 1);
    assert(at.deletes == 1);
}

int main(void)
{
    check_fallback(P4_CARRIER_CMCC, "cmnet", EMPTY CM OK);
    check_fallback(P4_CARRIER_CUCC, "3gnet", EMPTY SPARE("IP", "3gnet") OK);
    check_fallback(P4_CARRIER_CTCC, "ctnet", EMPTY SPARE("IP", "ctnet") OK);
    check_profiles();
    check_registration();
    check_io_errors();
    check_cleanup();
    return 0;
}
