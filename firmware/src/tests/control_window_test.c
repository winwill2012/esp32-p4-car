// Host test: cc -std=c11 control_window_test.c -o control_test && ./control_test
#include "../control_window.h"

#define CHECK(condition) do { if (!(condition)) return __LINE__; } while (0)

int main(void)
{
    control_window_t motor = {0}, steering = {0};
    CHECK(control_valid_ms(&motor, 1, 1000, 1450, 20000) == -1);
    CHECK(control_valid_ms(&motor, 1, 1701, 1450, 20000) == -1);
    CHECK(control_valid_ms(&motor, 1, 1001, 1450, 20000) == 1);

    // Same timestamp on the two axes is valid. Duplicates cannot refresh a timer.
    CHECK(control_valid_ms(&steering, -25, 1001, 1450, 20000) == 1);
    CHECK(control_valid_ms(&motor, -1, 1001, 1450, 20500) == -1);
    CHECK(motor.expires_us == 21000);
    CHECK(control_valid_ms(&motor, -1, 1400, 1451, 21000) == -1);
    CHECK(control_valid_ms(&motor, 1, 1451, 1481, 51000) == 420);
    CHECK(control_valid_ms(&motor, 1, 1551, 1591, 161000) == 410);

    // A stop always wins and bars older commands, even at the same timestamp.
    CHECK(control_valid_ms(&motor, 0, 1551, 1592, 162000) == 0);
    CHECK(motor.expires_us == 0);
    CHECK(control_valid_ms(&motor, 0, 999, 1600, 170000) == 0);
    CHECK(control_valid_ms(&motor, 1, 1550, 1601, 171000) == -1);
    CHECK(control_valid_ms(&motor, 1, 1551, 1602, 172000) == -1);
    CHECK(control_valid_ms(&motor, 0, INT64_MAX, 1603, 173000) == 0);
    CHECK(control_valid_ms(&motor, -1, 1600, 1650, 220000) == 400);
    CHECK(control_valid_ms(&motor, -1, INT64_MIN, 1650, 220000) == -1);

    // A wall clock adjustment cannot revive a packet from before the timeout.
    CHECK(control_valid_ms(&motor, 1, 1850, 1900, 620000) == -1);
    CHECK(control_valid_ms(&motor, 1, 2050, 2000, 720000) == 450);
    CHECK(control_valid_ms(&motor, 0, 2051, 2801, 1521000) == 0);
    CHECK(control_valid_ms(&motor, 1, 2450, 2802, 1522000) == -1);

    // Another session has independent ordering and accepts a fresh first packet.
    control_window_t next_session = {0};
    CHECK(control_valid_ms(&next_session, 1, 2450, 2802, 1522000) == 98);
    return 0;
}
