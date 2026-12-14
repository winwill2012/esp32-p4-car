#pragma once

#include <stdint.h>

#define DRIVE_WATCHDOG_MS 450
#define DRIVE_CLOCK_TOLERANCE_MS 250

// One window per axis and signaling session. The current protocol timestamps
// commands at the server, so it cannot measure time spent waiting on the phone.
typedef struct {
    int64_t reject_through_ms;
    int64_t expires_us;
} control_window_t;

// -1 rejects a command, 0 applies neutral immediately, positive values are the
// remaining lifetime. Local expiry uses the same monotonic clock as the PWM tasks.
static inline int control_valid_ms(control_window_t *window, int position, int64_t sent_ms,
                                   int64_t now_ms, int64_t now_us)
{
    if (window->expires_us && now_us >= window->expires_us) {
        // A late heartbeat sent before the watchdog stop must not restart motion.
        window->reject_through_ms += DRIVE_WATCHDOG_MS - 1;
        window->expires_us = 0;
    }
    if (!position) {
        // Stop even on a duplicate, a stale packet or clock skew. Never move the
        // ordering barrier backwards or poison it with an invalid future stamp.
        if (sent_ms > window->reject_through_ms && sent_ms <= now_ms + DRIVE_CLOCK_TOLERANCE_MS) {
            window->reject_through_ms = sent_ms;
        }
        window->expires_us = 0;
        return 0;
    }
    if (sent_ms <= window->reject_through_ms || sent_ms <= now_ms - DRIVE_WATCHDOG_MS ||
        sent_ms > now_ms + DRIVE_CLOCK_TOLERANCE_MS) return -1;
    int valid_ms = DRIVE_WATCHDOG_MS;
    if (sent_ms < now_ms) valid_ms -= (int)(now_ms - sent_ms);
    window->reject_through_ms = sent_ms;
    window->expires_us = now_us + valid_ms * 1000;
    return valid_ms;
}
