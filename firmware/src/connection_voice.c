#include "connection_voice.h"
#include "audio_prompt.h"
#include "esp_timer.h"
#include "intercom.h"
#include "p4_modem_recovery.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

typedef enum { WAIT_FOR_IP, WAIT_FOR_SERVER, SERVER_UP, SERVER_LOST } connection_stage_t;
static connection_stage_t stage;
static StaticSemaphore_t lock_storage;
static SemaphoreHandle_t lock;

#define USB_MISSING_GRACE_US (10LL * 1000000)

void connection_voice_start(void)
{
    lock = xSemaphoreCreateMutexStatic(&lock_storage);
    audio_prompt_play(AUDIO_PROMPT_BOOT);
}

// Only called by the cellular health task. PPP and server state are independent.
void connection_voice_check_usb(void)
{
    static int64_t missing_since = -1;
    static bool announced;
    static bool pin_announced;
    if (!lock) return;
    if (!p4_modem_sim_pin_required()) {
        pin_announced = false;
    } else if (!pin_announced) {
        pin_announced = audio_prompt_play(AUDIO_PROMPT_SIM_PIN);
    }
    if (p4_modem_usb_connected()) {
        missing_since = -1;
        announced = false;
        return;
    }
    int64_t now = esp_timer_get_time();
    if (missing_since < 0) missing_since = now;
    if (!announced && now - missing_since >= USB_MISSING_GRACE_US) {
        announced = audio_prompt_play(AUDIO_PROMPT_USB_MISSING);
    }
}

void connection_voice_network(bool up)
{
    if (!lock) return;
    xSemaphoreTake(lock, portMAX_DELAY);
    if (up && stage == WAIT_FOR_IP) {
        stage = WAIT_FOR_SERVER;
        audio_prompt_play(AUDIO_PROMPT_NETWORK_UP);
    } else if (!up && stage != WAIT_FOR_IP) {
        if (stage != SERVER_LOST) audio_prompt_play(AUDIO_PROMPT_DISCONNECTED);
        stage = WAIT_FOR_IP;
    }
    xSemaphoreGive(lock);
}

static void report_server(bool up)
{
    if (up && (stage == WAIT_FOR_SERVER || stage == SERVER_LOST)) {
        stage = SERVER_UP;
        audio_prompt_play(AUDIO_PROMPT_SERVER_UP);
    } else if (!up && stage == SERVER_UP) {
        stage = SERVER_LOST;
        audio_prompt_play(AUDIO_PROMPT_DISCONNECTED);
    }
}

void connection_voice_server(bool up)
{
    if (!lock) return;
    xSemaphoreTake(lock, portMAX_DELAY);
    report_server(up);
    xSemaphoreGive(lock);
}

void connection_voice_check_signaling(void)
{
    if (!lock) return;
    xSemaphoreTake(lock, portMAX_DELAY);
    // The socket can remain open locally while the server has stopped replying.
    if (stage == SERVER_UP || stage == SERVER_LOST) report_server(rtc_signaling_recent());
    xSemaphoreGive(lock);
}
