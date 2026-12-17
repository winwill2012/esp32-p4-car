#pragma once

#include <stdbool.h>

typedef enum {
    AUDIO_PROMPT_BOOT,
    AUDIO_PROMPT_NETWORK_UP,
    AUDIO_PROMPT_SERVER_UP,
    AUDIO_PROMPT_DISCONNECTED,
    AUDIO_PROMPT_HELP,
    AUDIO_PROMPT_USB_MISSING,
    AUDIO_PROMPT_SIM_PIN,
} audio_prompt_t;

// Queues a local announcement for the speaker without waiting for playback.
bool audio_prompt_play(audio_prompt_t prompt);
