#include <errno.h>
#include <stdatomic.h>
#include "esp_log.h"
#include "esp_random.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "lwip/inet.h"
#include "lwip/netdb.h"
#include "lwip/sockets.h"
#include "intercom.h"
#include "connection_voice.h"
#include "p4_modem_recovery.h"

int ec20_packet_registration(void);

static atomic_uint link_generation;
static atomic_bool link_up;

void cellular_health_link(bool up)
{
    if (up) p4_modem_note_ppp_up();
    atomic_store(&link_up, up);
    atomic_fetch_add(&link_generation, 1);
}

typedef enum { PROBE_UNKNOWN, PROBE_FAILED, PROBE_OK } probe_result_t;

// A completed handshake or a refusal both prove that the host can be reached.
static probe_result_t probe_tcp(const char *host)
{
    struct addrinfo hints = {.ai_family = AF_INET, .ai_socktype = SOCK_STREAM};
    struct addrinfo *addresses = NULL;
    if (getaddrinfo(host, "443", &hints, &addresses) != 0) return PROBE_FAILED;
    int fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    unsigned long nonblocking = 1;
    probe_result_t result = PROBE_UNKNOWN;
    if (fd >= 0 && lwip_ioctl(fd, FIONBIO, &nonblocking) == 0) {
        int error = connect(fd, addresses->ai_addr, addresses->ai_addrlen) == 0 ? 0 : errno;
        if (error == EINPROGRESS || error == EWOULDBLOCK) {
            fd_set writes;
            FD_ZERO(&writes);
            FD_SET(fd, &writes);
            struct timeval timeout = {.tv_sec = 3};
            int ready = select(fd + 1, NULL, &writes, NULL, &timeout);
            socklen_t length = sizeof(error);
            if (ready == 0) error = ETIMEDOUT;
            else if (ready < 0 || getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &length) < 0) error = errno;
        }
        if (error == 0 || error == ECONNREFUSED) result = PROBE_OK;
        else if (error == ETIMEDOUT || error == EHOSTUNREACH || error == ENETUNREACH) result = PROBE_FAILED;
    }
    if (fd >= 0) lwip_close(fd);
    freeaddrinfo(addresses);
    return result;
}

// A public resolver also tests internet access when the carrier's internal DNS still replies.
static const char public_resolver[] = "223.5.5.5";

static probe_result_t probe_public_dns(void)
{
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_port = htons(53)};
    if (inet_pton(AF_INET, public_resolver, &addr.sin_addr) != 1) return PROBE_UNKNOWN;
    int fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (fd < 0) return PROBE_UNKNOWN;
    // Standard recursive query for the root NS record. Any matching DNS response proves reachability.
    uint16_t id = esp_random();
    uint8_t query[] = {id >> 8, id & 255, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 1};
    uint8_t reply[64];
    struct timeval timeout = {.tv_sec = 3};
    probe_result_t result = PROBE_UNKNOWN;
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) == 0) {
        if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0 &&
            send(fd, query, sizeof(query), 0) == sizeof(query)) {
            int n = recv(fd, reply, sizeof(reply), 0);
            if (n >= 12 && reply[0] == query[0] && reply[1] == query[1] && (reply[2] & 0x80)) result = PROBE_OK;
            else if (n < 0 && (errno == EAGAIN || errno == ETIMEDOUT)) result = PROBE_FAILED;
        } else if (errno == EHOSTUNREACH || errno == ENETUNREACH) result = PROBE_FAILED;
    }
    lwip_close(fd);
    return result;
}

static void cellular_health_task(void *arg)
{
    const char *server_host = arg;
    unsigned generation = 0, failures = 0, cooldown = 0;
    unsigned retry_delay = 2; // Units of 15 seconds.
    int last_server_probe = -1;
    while (true) {
        // Sample USB presence during the existing 15 s wait, without probing the network more often.
        for (unsigned second = 0; second < 15; ++second) {
            connection_voice_check_usb();
            vTaskDelay(pdMS_TO_TICKS(1000));
        }
        connection_voice_check_signaling();
        unsigned current = atomic_load(&link_generation);
        if (cooldown) --cooldown;
        if (current != generation) {
            generation = current;
            failures = 0;
            last_server_probe = -1;
            continue;
        }
        if (!current) continue; // The modem daemon times out PPP even without a first link event.
        if (rtc_signaling_recent()) {
            failures = 0;
            cooldown = 0;
            retry_delay = 2;
            last_server_probe = -1;
            continue;
        }
        if (cooldown) continue;
        if (atomic_load(&link_up)) {
            probe_result_t server = probe_tcp(server_host);
            if ((int)server != last_server_probe) {
                static const char *const results[] = {
                    [PROBE_UNKNOWN] = "inconclusive", [PROBE_FAILED] = "failed", [PROBE_OK] = "reachable",
                };
                ESP_LOGI("cellular", "No recent signaling; server TCP probe: %s", results[server]);
                last_server_probe = (int)server;
            }
            if (server != PROBE_FAILED) {
                failures = 0;
                continue;
            }
            int registered = p4_modem_has_online_at() ? ec20_packet_registration() : -1;
            if (registered != 0 && (probe_tcp(public_resolver) != PROBE_FAILED ||
                                    probe_public_dns() != PROBE_FAILED)) {
                failures = 0;
                continue;
            }
        }
        if (current != atomic_load(&link_generation) || rtc_signaling_recent()) continue;
        if (++failures < 2) continue;
        failures = 0;
        if (!p4_modem_request_redial()) continue;
        ESP_LOGW("cellular", "PPP link unavailable on repeated checks; requesting redial");
        cooldown = retry_delay;
        if (retry_delay < 16) retry_delay *= 2;
    }
}

esp_err_t cellular_health_start(const char *server_host)
{
    return xTaskCreate(cellular_health_task, "cell_health", 4096, (void *)server_host, 4, NULL) == pdPASS
           ? ESP_OK : ESP_ERR_NO_MEM;
}
