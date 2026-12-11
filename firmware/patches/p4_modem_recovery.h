#pragma once

#include <stdbool.h>

// Called when the current PPP session obtains an IP address.
void p4_modem_note_ppp_up(void);

// The modem daemon handles the request asynchronously on an active PPP session.
void p4_modem_request_redial(void);

// In data mode the modem requires a separate USB interface for AT queries.
bool p4_modem_has_online_at(void);
