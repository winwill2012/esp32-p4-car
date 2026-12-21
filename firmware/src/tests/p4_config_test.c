// Host test: cc -std=c11 -Wall -Wextra -Werror p4_config_test.c -o p4_config_test && ./p4_config_test
#include <assert.h>
#include "../p4_config_validation.h"

#define HOST(value) p4_valid_host(value, sizeof(value))

int main(void)
{
    assert(HOST("203.0.113.10"));
    assert(HOST("1.1.1.1"));
    assert(HOST("223.255.255.255"));
    assert(!HOST("0.0.0.0"));
    assert(!HOST("127.0.0.1"));
    assert(!HOST("224.0.0.1"));
    assert(!HOST("1.2.3.256"));
    assert(!HOST("1.02.3.4"));
    assert(!HOST("example.org"));
    assert(!HOST("1.2.3.4:80"));
    assert(!HOST("1.2.3.4\r\n"));
    assert(!HOST("1.2.3.4\0x"));
    assert(!HOST("1.2..3.4"));
    assert(!HOST("1.2.3.4."));
    assert(!HOST("100.1.2"));
    assert(!p4_valid_host("1.2.3.4x", 8));

    char key[65] = {0};
    for (size_t i = 0; i < 64; ++i) key[i] = "0123456789abcdef"[i % 16];
    assert(p4_valid_device_key(key, sizeof(key)));
    assert(!p4_valid_device_key(key, 64));
    assert(!p4_valid_device_key(key, 66));
    key[64] = 'a';
    assert(!p4_valid_device_key(key, sizeof(key)));
    key[64] = 0;
    key[63] = 'A';
    assert(!p4_valid_device_key(key, sizeof(key)));
    key[63] = '\r';
    assert(!p4_valid_device_key(key, sizeof(key)));
    key[63] = 0;
    assert(!p4_valid_device_key(key, sizeof(key)));
    return 0;
}
