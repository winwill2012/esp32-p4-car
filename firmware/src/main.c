#include <time.h>
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_netif_ppp.h"
#include "esp_netif_sntp.h"
#include "iot_usbh_cdc.h"
#include "iot_usbh_modem.h"
#include "lwip/ip_addr.h"
#include "nvs_flash.h"
#include "p4_config.h"
#include "intercom.h"
#include "flash_log.h"
#include "connection_voice.h"

#define CELLULAR_READY BIT0

static EventGroupHandle_t cellular_events;
static const char *TAG = "intercom";

static const usb_modem_id_t modem_ids[] = {
    {
        .match_id = {USB_DEVICE_ID_MATCH_VID_PID, 0x19d1, 0x0001},
        .modem_itf_num = 2, .at_itf_num = -1, .name = "Luat Air780E",
    },
    {
        .match_id = {USB_DEVICE_ID_MATCH_VID_PID, 0x1782, 0x4e00},
        .modem_itf_num = 3, .at_itf_num = -1, .name = "Luat Air724UG",
    },
    {
        // EC20F exposes a dedicated modem port in its composite USB layout.
        .match_id = {
            .match_flags = USB_DEVICE_ID_MATCH_VID_PID | USB_DEVICE_ID_MATCH_INT_NUMBER |
                           USB_DEVICE_ID_MATCH_INT_CLASS | USB_DEVICE_ID_MATCH_INT_SUBCLASS |
                           USB_DEVICE_ID_MATCH_INT_PROTOCOL,
            .idVendor = 0x2c7c, .idProduct = 0x0125, .bInterfaceNumber = 3,
            .bInterfaceClass = 0xff, .bInterfaceSubClass = 0x00, .bInterfaceProtocol = 0x00,
        },
        .modem_itf_num = 3, .at_itf_num = 2, .name = "Quectel EC20 R2.x",
    },
    {
        .match_id = {USB_DEVICE_ID_MATCH_VID_PID, 0x2c7c, 0x0125},
        .modem_itf_num = 2, .at_itf_num = -1, .name = "Quectel EC20 R2.x",
    },
    {
        .match_id = {USB_DEVICE_ID_MATCH_VID_PID, 0x05c6, 0x9215},
        .modem_itf_num = 3, .at_itf_num = -1, .name = "Quectel EC20",
    },
    {.match_id = {0}},
};

static void cellular_event(void *arg, esp_event_base_t base, int32_t id, void *data)
{
    if (base == NETIF_PPP_STATUS) {
        if (id == NETIF_PPP_ERRORUSER) {
            ESP_LOGI(TAG, "USB 4G PPP stopped by request");
            xEventGroupClearBits(cellular_events, CELLULAR_READY);
            cellular_health_link(false);
            connection_voice_network(false);
        } else if (id == NETIF_PPP_CONNECT_FAILED ||
            (id > NETIF_PPP_ERRORNONE && id <= NETIF_PPP_ERRORLOOPBACK &&
             id != NETIF_PPP_ERRORCONNECT)) {
            ESP_LOGW(TAG, "USB 4G PPP failed (status %ld)", (long)id);
            xEventGroupClearBits(cellular_events, CELLULAR_READY);
            cellular_health_link(false);
            connection_voice_network(false);
        }
    } else if (id == IP_EVENT_PPP_GOT_IP) {
        const ip_event_got_ip_t *event = data;
        ESP_LOGI(TAG, "USB 4G PPP connected: " IPSTR, IP2STR(&event->ip_info.ip));
        cellular_health_link(true);
        connection_voice_network(true);
        xEventGroupSetBits(cellular_events, CELLULAR_READY);
    } else if (id == IP_EVENT_PPP_LOST_IP) {
        xEventGroupClearBits(cellular_events, CELLULAR_READY);
        cellular_health_link(false);
        connection_voice_network(false);
        ESP_LOGW(TAG, "USB 4G PPP disconnected");
    }
}

static void cellular_start(const char *server_host)
{
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);
    cellular_events = xEventGroupCreate();
    assert(cellular_events);
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_PPP_GOT_IP, cellular_event, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(IP_EVENT, IP_EVENT_PPP_LOST_IP, cellular_event, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(NETIF_PPP_STATUS, ESP_EVENT_ANY_ID, cellular_event, NULL));

    const usbh_cdc_driver_config_t usb = {
        .task_stack_size = 4096,
        .task_priority = configMAX_PRIORITIES - 1,
        .task_coreid = 0,
    };
    ESP_ERROR_CHECK(usbh_cdc_driver_install(&usb));
    const usbh_modem_config_t modem = {
        .modem_id_list = modem_ids,
        .at_tx_buffer_size = 256,
        // EC20 can return several PDP contexts in one USB transfer.
        .at_rx_buffer_size = 2048,
    };
    ESP_ERROR_CHECK(usbh_modem_install(&modem));
    ESP_ERROR_CHECK(cellular_health_start(server_host));
    ESP_LOGI(TAG, "Waiting for USB 4G modem on USB-A");
}

// PPP can provide zero, one or two resolvers. Do not replace carrier DNS or
// touch a working link. lwIP will try the next slot on its own SNTP retry.
static void add_backup_dns(void)
{
    esp_netif_t *netif = esp_netif_get_default_netif();
    if (!netif || !(xEventGroupGetBits(cellular_events) & CELLULAR_READY)) return;
    esp_netif_dns_info_t backup = {.ip = ESP_IP4ADDR_INIT(223, 5, 5, 5)};
    for (int i = ESP_NETIF_DNS_MAIN; i <= ESP_NETIF_DNS_FALLBACK && i < CONFIG_LWIP_DNS_MAX_SERVERS; ++i) {
        esp_netif_dns_info_t dns = {0};
        if (esp_netif_get_dns_info(netif, i, &dns) != ESP_OK) return;
        if (dns.ip.type == ESP_IPADDR_TYPE_V4 && dns.ip.u_addr.ip4.addr == backup.ip.u_addr.ip4.addr) return;
        if (!ESP_IP_IS_ANY(dns.ip)) continue;
        if (esp_netif_set_dns_info(netif, i, &backup) == ESP_OK) {
            ESP_LOGW(TAG, "Added backup DNS in slot %d after time sync timeout", i);
        }
        return;
    }
}

void app_main(void)
{
    flash_log_start();
    bool lights_ready = lights_setup() == ESP_OK;
    bool steering_ready = steering_setup() == ESP_OK;
#ifdef WAIKEN_CB_V32
    bool motor_ready = motor_setup() == ESP_OK;
#else
    bool motor_ready = false;
#endif
    const p4_config_t *config = p4_config_load();
    if (!config) {
        ESP_LOGE(TAG, "Missing or invalid p4config; networking disabled. Provision the board and reboot.");
        return;
    }
    const i2c_master_bus_config_t i2c = {
        .i2c_port = I2C_NUM_1, .sda_io_num = GPIO_NUM_28, .scl_io_num = GPIO_NUM_29,
        .clk_source = I2C_CLK_SRC_DEFAULT, .glitch_ignore_cnt = 7,
        .flags.enable_internal_pullup = true,
    };
    i2c_master_bus_handle_t bus;
    ESP_ERROR_CHECK(i2c_new_master_bus(&i2c, &bus));
    bool audio_ready = audio_setup(bus) == ESP_OK;
    if (audio_ready) {
        audio_start();
        connection_voice_start();
    }
    cellular_start(config->host);
    bool camera_ready = camera_setup(bus) == ESP_OK;
    ESP_LOGI(TAG, "Camera %s, audio %s", camera_ready ? "ready" : "failed", audio_ready ? "ready" : "failed");
    xEventGroupWaitBits(cellular_events, CELLULAR_READY, pdFALSE, pdTRUE, portMAX_DELAY);

    esp_sntp_config_t time_config = ESP_NETIF_SNTP_DEFAULT_CONFIG_MULTIPLE(
        2, ESP_SNTP_SERVER_LIST("ntp.tencent.com", "ntp.aliyun.com")
    );
    ESP_ERROR_CHECK(esp_netif_sntp_init(&time_config));
    while (time(NULL) < 1735689600) {
        if (esp_netif_sntp_sync_wait(pdMS_TO_TICKS(12000)) != ESP_OK) {
            ESP_LOGW(TAG, "Waiting for network time");
            add_backup_dns();
        }
    }
    ESP_LOGI(TAG, "System time synchronized");

    if (camera_ready) camera_start();
    if (camera_ready || audio_ready) {
        ESP_ERROR_CHECK(rtc_start(config->uri, config->headers,
                                  camera_ready, audio_ready, steering_ready, motor_ready, lights_ready));
    }
}
