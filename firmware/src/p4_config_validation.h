#pragma once

#include <stdbool.h>
#include <stddef.h>

// NVS string sizes include the terminator. Accept only canonical dotted decimal
// so URL parsing and the cellular TCP health probe always select the same host.
static inline bool p4_valid_host(const char *host, size_t size)
{
    if (size < sizeof("0.0.0.0") || size > sizeof("255.255.255.255") || host[size - 1]) return false;
    size_t pos = 0;
    for (unsigned part = 0; part < 4; ++part) {
        unsigned value = 0;
        const size_t start = pos;
        while (host[pos] >= '0' && host[pos] <= '9') {
            if (pos > start && host[start] == '0') return false;
            value = value * 10 + (host[pos++] - '0');
            if (value > 255) return false;
        }
        if (pos == start || (part == 0 && (value == 0 || value == 127 || value >= 224))) return false;
        if (part < 3 && host[pos++] != '.') return false;
    }
    return pos == size - 1;
}

static inline bool p4_valid_device_key(const char *key, size_t size)
{
    if (size != 65 || key[64]) return false;
    for (size_t i = 0; i < 64; ++i) {
        if (!(key[i] >= '0' && key[i] <= '9') && !(key[i] >= 'a' && key[i] <= 'f')) return false;
    }
    return true;
}
