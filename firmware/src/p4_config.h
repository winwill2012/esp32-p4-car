#pragma once

typedef struct {
    const char *host;
    const char *uri;
    const char *headers;
} p4_config_t;

// Called once at boot, before networking. All strings live for the full boot.
const p4_config_t *p4_config_load(void);
