#include "connection_voice.h"
#include "audio_prompt.h"
#include "intercom.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"

typedef enum { WAIT_FOR_IP, WAIT_FOR_SERVER, SERVER_UP, SERVER_LOST } connection_stage_t;
static connection_stage_t stage;
static StaticSemaphore_t lock_storage;
static SemaphoreHandle_t lock;

void connection_voice_start(void)
{
    lock = xSemaphoreCreateMutexStatic(&lock_storage);
    audio_prompt_play(AUDIO_PROMPT_BOOT);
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
