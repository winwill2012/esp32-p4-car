#pragma once

#include <stdbool.h>

// A supported USB modem port is open, even before SIM registration or PPP.
bool p4_modem_usb_connected(void);

// True only for a confirmed SIM PIN prompt on the attached modem.
bool p4_modem_sim_pin_required(void);

// Called when the current PPP session obtains an IP address.
void p4_modem_note_ppp_up(void);

// Queue a health-check redial only if this PPP session has acquired IPv4.
// The daemon owns the initial IPv4 negotiation timeout.
bool p4_modem_request_redial(void);

// In data mode the modem requires a separate USB interface for AT queries.
bool p4_modem_has_online_at(void);
