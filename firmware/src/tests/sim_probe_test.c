// Host test: cc -std=c11 -Wall -Wextra -Werror sim_probe_test.c -o sim_test && ./sim_test
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

typedef int esp_err_t;
enum { ESP_OK = 0, ESP_ERR_TIMEOUT, ESP_FAIL };
typedef struct {
    const char *command;
    const char *reply;
    void *ctx;
    esp_err_t error;
} mock_t;
typedef mock_t *at_handle_t;

static void *modem_at_get_handle_line_ctx(at_handle_t parser)
{
    return parser->ctx;
}

// Replay partial and complete transfers as accumulated buffers, like modem_at.
static esp_err_t modem_at_send_command(at_handle_t parser, const char *command, uint32_t timeout_ms,
                                       bool (*callback)(at_handle_t, const char *), void *ctx)
{
    assert(strcmp(parser->command, command) == 0 && timeout_ms > 0);
    if (parser->error) return parser->error;
    parser->ctx = ctx;
    char partial[128];
    size_t len = strlen(parser->reply);
    assert(len < sizeof(partial));
    for (size_t i = 0; i < len; ++i) {
        partial[i] = parser->reply[i];
        partial[i + 1] = '\0';
        if (callback(parser, partial)) {
            assert(i + 1 == len);
            return ESP_OK;
        }
    }
    return ESP_ERR_TIMEOUT;
}

#include "../../patches/p4_sim_probe.h"

static p4_sim_state_t sim(const char *reply)
{
    mock_t at = {.command = "AT+CPIN?", .reply = reply};
    return p4_sim_probe(&at);
}

static p4_carrier_t carrier(const char *reply)
{
    mock_t at = {.command = "AT+CIMI", .reply = reply};
    return p4_sim_carrier(&at);
}

int main(void)
{
    assert(sim("AT+CPIN?\r\r\n+CPIN: READY\r\n\r\nOK\r\n") == P4_SIM_READY);
    assert(sim("\r\n+CPIN:\tREADY  \r\n+CEREG: 1\r\nOK\r\n") == P4_SIM_READY);
    assert(sim("+CPIN: READY\r\n") == P4_SIM_TIMEOUT);
    assert(sim("+CPIN: READY\r\nERROR\r\n") == P4_SIM_ERROR);
    assert(sim("+CPIN: NOT READY\r\nOK\r\n") == P4_SIM_UNKNOWN);
    assert(sim("ALREADY\r\nOK\r\n") == P4_SIM_UNKNOWN);
    assert(sim("+CPIN: SIM REMOVED\r\nOK\r\n") == P4_SIM_MISSING);
    assert(sim("+CPIN: SIM PIN\r\nOK\r\n") == P4_SIM_PIN);
    assert(sim("+CPIN: SIM PUK\r\nOK\r\n") == P4_SIM_PUK);
    assert(sim("+CPIN: SIM PIN2\r\nOK\r\n") == P4_SIM_PIN2);
    assert(sim("+CPIN: SIM PUK2\r\nOK\r\n") == P4_SIM_PUK2);
    assert(sim("+CME ERROR:10\r\n") == P4_SIM_MISSING);
    assert(sim("+CME ERROR: 11\r\n") == P4_SIM_PIN);
    assert(sim("+CME ERROR: 12\r\n") == P4_SIM_PUK);
    assert(sim("+CME ERROR: 13\r\n") == P4_SIM_FAILURE);
    assert(sim("+CME ERROR: 14\r\n") == P4_SIM_BUSY);
    assert(sim("+CME ERROR: 15\r\n") == P4_SIM_WRONG);
    assert(sim("+CME ERROR: 100\r\n") == P4_SIM_ERROR);
    assert(sim("+CME ERROR: SIM not inserted\r\n") == P4_SIM_MISSING);
    assert(sim("+CME ERROR: SIM PIN required\r\n") == P4_SIM_PIN);
    assert(sim("+CME ERROR: SIM busy\r\n") == P4_SIM_BUSY);
    assert(sim("+CME ERROR: SIM FAILURE\r\n") == P4_SIM_FAILURE);
    assert(sim("+CME ERROR: SIM wrong\r\n") == P4_SIM_WRONG);
    assert(sim("+CME ERROR: READY\r\n") == P4_SIM_ERROR);
    assert(sim("+CME ERROR: \r\n") == P4_SIM_ERROR);
    assert(strcmp(p4_sim_state_name(P4_SIM_TIMEOUT), "timeout") == 0);
    mock_t failed = {.command = "AT+CPIN?", .error = ESP_FAIL};
    assert(p4_sim_probe(&failed) == P4_SIM_ERROR);

    // Construct synthetic subscriber numbers locally. No subscriber data in logs.
    const char *const mobile[] = {"00", "02", "04", "07", "08", "13"};
    const char *const unicom[] = {"01", "06", "09"};
    const char *const telecom[] = {"03", "05", "11"};
    char data[] = "460xx0000000000\r\n\r\nOK\r\n";
    for (size_t i = 0; i < sizeof(mobile) / sizeof(mobile[0]); ++i) {
        memcpy(data + 3, mobile[i], 2);
        assert(carrier(data) == P4_CARRIER_CMCC);
    }
    for (size_t i = 0; i < sizeof(unicom) / sizeof(unicom[0]); ++i) {
        memcpy(data + 3, unicom[i], 2);
        assert(carrier(data) == P4_CARRIER_CUCC);
    }
    for (size_t i = 0; i < sizeof(telecom) / sizeof(telecom[0]); ++i) {
        memcpy(data + 3, telecom[i], 2);
        assert(carrier(data) == P4_CARRIER_CTCC);
    }
    assert(carrier("AT+CIMI\r\r\n+CIMI: 460000000000000\r\nOK\r\n") == P4_CARRIER_CMCC);
    assert(carrier("460150000000000\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("460600000000000\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("310260000000000\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("46001000000000X\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("4600100000000000\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("46001\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("+URC: 460010000000000\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("460010000000000\r\n460000000000000\r\nOK\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("460010000000000\r\nERROR\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("460010000000000\r\n") == P4_CARRIER_UNKNOWN);
    assert(carrier("+CME ERROR: 10\r\n") == P4_CARRIER_UNKNOWN);
    assert(strcmp(p4_carrier_name(P4_CARRIER_CMCC), "CMCC") == 0);
    assert(strcmp(p4_carrier_name(P4_CARRIER_CUCC), "CUCC") == 0);
    assert(strcmp(p4_carrier_name(P4_CARRIER_CTCC), "CTCC") == 0);
    assert(strcmp(p4_carrier_name(P4_CARRIER_UNKNOWN), "unknown") == 0);
    return 0;
}
