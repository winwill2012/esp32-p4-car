#pragma once

#include <stdbool.h>

// Called by USBH once a directly attached device is fully enumerated.
void p4_usb_set_root_air780e(void *root_port, bool is_air780e);

// Called before cycling the port of an Air780E with a silent AT channel.
void p4_usb_limit_air780e_recovery(void);

// Internal to the ESP-IDF 6.1 USB component. Called only after enum_cancel
// has released the device, before the hub would normally disable the node.
bool p4_usb_prepare_enum_retry(void *root_port);
bool p4_hub_retry_enum(unsigned int uid);
