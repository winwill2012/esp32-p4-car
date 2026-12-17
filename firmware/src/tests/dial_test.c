// Host test: cc -std=c11 -Wall -Wextra -Werror dial_test.c -o dial_test && ./dial_test
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <string.h>

typedef int esp_err_t;
enum { ESP_OK, ESP_FAIL, ESP_ERR_INVALID_RESPONSE, ESP_ERR_TIMEOUT, ESP_ERR_INVALID_ARG };
enum { CONFIG_MODEM_COMMAND_TIMEOUT_MODE_CHANGE = 10000 };
typedef struct {
    const char *command, *reply;
    void *ctx;
    esp_err_t transport;
} modem_t;
typedef modem_t *at_handle_t;

static void *modem_at_get_handle_line_ctx(at_handle_t at) { return at->ctx; }
static esp_err_t modem_at_send_command(at_handle_t at, const char *command, uint32_t ms,
                                       bool (*callback)(at_handle_t, const char *), void *ctx)
{
    assert(!strcmp(at->command, command) && ms == CONFIG_MODEM_COMMAND_TIMEOUT_MODE_CHANGE);
    if (at->transport != ESP_OK) return at->transport;
    at->ctx = ctx;
    assert(!callback(at, "\r\nCONNE"));
    bool complete = callback(at, at->reply);
    at->ctx = NULL;
    return complete ? ESP_OK : ESP_ERR_TIMEOUT;
}

#include "../../patches/p4_dial.h"

int main(void)
{
    modem_t at = {.command = "ATD*99***1#", .reply = "\r\nCONNECT\r\n"};
    assert(p4_dial(&at, 1) == ESP_OK);
    assert(p4_dial(&at, 0) == ESP_ERR_INVALID_ARG);
    at.command = "ATD*99***4#";
    at.reply = "\r\nCONNECT 150000000\r\n";
    assert(p4_dial(&at, 4) == ESP_OK);
    at.reply = "NO CARRIER\r\n";
    assert(p4_dial(&at, 4) == ESP_ERR_INVALID_RESPONSE);
    at.reply = "\r\n+CME ERROR: 30\r\n";
    assert(p4_dial(&at, 4) == ESP_ERR_INVALID_RESPONSE);
    at.reply = "\r\nERROR\r\n";
    assert(p4_dial(&at, 4) == ESP_ERR_INVALID_RESPONSE);
    at.reply = "DISCONNECT\r\nOK\r\n";
    assert(p4_dial(&at, 4) == ESP_ERR_TIMEOUT);
    at.reply = "\r\nCONNECT\r\n";
    at.transport = ESP_FAIL;
    assert(p4_dial(&at, 4) == ESP_FAIL);
    return 0;
}
