#pragma once

#include <stdbool.h>

// The USB modem sets its ESP-NETIF context after reading the model via AT+CGMM.
// NULL restores normal PPP protocol negotiation for every interface.
void p4_ppp_set_ipv4_only_netif(void *netif);
bool p4_ppp_ipv6_enabled(const void *netif);

// Set only while closing a PPP session after a physical USB detach.
void p4_ppp_set_lost_carrier_netif(void *netif);
