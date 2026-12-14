#pragma once

#include <stdbool.h>

void connection_voice_start(void);
void connection_voice_check_usb(void);
void connection_voice_network(bool up);
void connection_voice_server(bool up);
void connection_voice_check_signaling(void);
